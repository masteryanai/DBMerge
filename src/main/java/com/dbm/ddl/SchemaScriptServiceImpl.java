package com.dbm.ddl;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.dbm.config.DbMergeProperties;
import com.dbm.ddl.SchemaSelection.TableSelection;
import com.dbm.domain.ChangeType;
import com.dbm.domain.ColumnDef;
import com.dbm.domain.ColumnDiff;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintDiff;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.FieldChange;
import com.dbm.domain.IndexDef;
import com.dbm.domain.IndexDiff;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDef;
import com.dbm.domain.TableDiff;

/**
 * 结构同步脚本生成服务。
 *
 * <p><b>方向约定</b>：旧库代表期望状态（source of truth），新库是实际同步目标，
 * 因此脚本应作用于<b>新库</b>：</p>
 * <ul>
 *   <li>{@link ChangeType#REMOVED}（只在旧库存在，新库缺失）→ 需要 CREATE TABLE /
 *       ADD COLUMN / CREATE INDEX / ADD CONSTRAINT / CREATE VIEW；</li>
 *   <li>{@link ChangeType#ADDED}（只在新库存在，旧库没有）→ 需要 DROP，
 *       受 {@link SchemaSelection#isAllowDrops()} 控制；</li>
 *   <li>{@link ChangeType#MODIFIED}（两侧都有但定义不同）→ 目标采用旧库定义
 *       （{@code oldColumn/oldIndex/oldConstraint/commentOld/旧视图定义}）。
 *       其中“索引/约束定义不同”需要「先删后建」，但净效果是<b>修改而不是删除对象</b>，
 *       因此只受 {@link SchemaSelection#isAllowBreaking()} 控制（默认开启），不要求允许删除对象；
 *       仅“目标库多出的对象”才受 allowDrops 控制。</li>
 * </ul>
 *
 * <p>语句顺序遵循 CONTRACTS.md §5.3：① 删除约束/索引（先外键）② 列修改/新增/删除
 * ③ 新增索引/约束 ④ 新建表（含列、主键、默认值，索引/外键单独语句）⑤ 删除表
 * ⑥ 视图变更；{@code allowDrops=false} 时不生成任何“净删除对象”的 DROP 语句。</p>
 */
@Service
public class SchemaScriptServiceImpl implements SchemaScriptService {

    private static final String SECTION_DROP_FK = "删除新库多余外键";
    private static final String SECTION_DROP_CONSTRAINT = "删除新库多余约束";
    private static final String SECTION_DROP_INDEX = "删除新库多余索引";
    private static final String SECTION_MODIFY_COLUMN = "修改列定义";
    private static final String SECTION_DROP_COLUMN = "删除新库多余列";
    private static final String SECTION_ADD_COLUMN = "补充缺失列";
    private static final String SECTION_ADD_INDEX = "补充缺失索引";
    private static final String SECTION_ADD_CONSTRAINT = "补充缺失约束";
    private static final String SECTION_CREATE_TABLE = "新增表";
    private static final String SECTION_CREATE_TABLE_INDEX = "新增表索引";
    private static final String SECTION_CREATE_TABLE_FK = "新增表外键";
    private static final String SECTION_DROP_TABLE = "删除新库多余表";
    private static final String SECTION_CREATE_VIEW = "新增视图";
    private static final String SECTION_ALTER_VIEW = "更新视图定义";
    private static final String SECTION_DROP_VIEW = "删除新库多余视图";
    private static final String SECTION_COMMENT = "注释";

    private final DdlGeneratorRegistry registry;
    private final DbMergeProperties properties;

    public SchemaScriptServiceImpl(DdlGeneratorRegistry registry, DbMergeProperties properties) {
        this.registry = registry;
        this.properties = properties;
    }

    // ------------------------------------------------------------------ 接口实现

    @Override
    public List<SqlStatement> planStatements(SchemaDiff diff, SchemaSelection selection, DbType targetDialect) {
        return plan(diff, selection, targetDialect).statements;
    }

    @Override
    public SqlScript buildScript(SchemaDiff diff, SchemaSelection selection, DbType targetDialect,
                                 String targetDatabase, String sourceDatabase) {
        Plan plan = plan(diff, selection, targetDialect);
        return SqlScript.builder()
                .id("sc" + UUID.randomUUID().toString().replace("-", "").substring(0, 16))
                .kind(SqlScript.Kind.SCHEMA)
                .dialect(toDialect(targetDialect))
                .title("结构同步脚本" + (targetDatabase == null || targetDatabase.isBlank()
                        ? "" : "（目标库 " + targetDatabase + "）"))
                .createdAt(Instant.now())
                .targetDatabase(targetDatabase)
                .sourceDatabase(sourceDatabase)
                .generatedBy("DBMerge 1.0.0")
                .statements(plan.statements)
                .warnings(plan.warnings)
                .build();
    }

    @Override
    public ScriptSummary summarize(SchemaDiff diff, SchemaSelection selection, DbType targetDialect) {
        Plan plan = plan(diff, selection, targetDialect);
        int highRisk = 0;
        Set<String> tables = new LinkedHashSet<>();
        for (SqlStatement statement : plan.statements) {
            if (statement.getRisk() == SqlStatement.Risk.HIGH) {
                highRisk++;
            }
            if (statement.getSchema() != null || statement.getTable() != null) {
                tables.add((statement.getSchema() == null ? "" : statement.getSchema()) + "."
                        + (statement.getTable() == null ? "" : statement.getTable()));
            }
        }
        return new ScriptSummary(plan.statements.size(), highRisk, tables.size(), List.copyOf(plan.warnings));
    }

    // -------------------------------------------------------------------- 主流程

    private Plan plan(SchemaDiff diff, SchemaSelection selection, DbType targetDialect) {
        if (diff == null) {
            throw new IllegalArgumentException("结构差异不能为空，请先执行结构比对");
        }
        if (targetDialect == null) {
            throw new IllegalArgumentException("目标数据库类型不能为空");
        }
        DdlGenerator generator = registry.forType(targetDialect);
        SchemaSelection effective = selection == null ? new SchemaSelection() : selection;

        Plan plan = new Plan();
        plan.allowDrops = effective.isAllowDrops();
        plan.allowBreaking = effective.isAllowBreaking();
        // ① 删除约束/索引（先外键，后其它约束，最后索引）
        List<SqlStatement> dropForeignKeys = new ArrayList<>();
        List<SqlStatement> dropConstraints = new ArrayList<>();
        List<SqlStatement> dropIndexes = new ArrayList<>();
        // ② 列修改/新增/删除
        List<SqlStatement> modifyColumns = new ArrayList<>();
        List<SqlStatement> dropColumns = new ArrayList<>();
        List<SqlStatement> addColumns = new ArrayList<>();
        // ③ 新增索引/约束
        List<SqlStatement> addIndexes = new ArrayList<>();
        List<SqlStatement> addConstraints = new ArrayList<>();
        List<SqlStatement> comments = new ArrayList<>();
        // ④ 新建表
        List<SqlStatement> createTables = new ArrayList<>();
        List<SqlStatement> createTableIndexes = new ArrayList<>();
        List<SqlStatement> createTableForeignKeys = new ArrayList<>();
        // ⑤ 删除表
        List<SqlStatement> dropTables = new ArrayList<>();
        // ⑥ 视图变更
        List<SqlStatement> createViews = new ArrayList<>();
        List<SqlStatement> alterViews = new ArrayList<>();
        List<SqlStatement> dropViews = new ArrayList<>();

        for (TableDiff tableDiff : safe(diff.getTables())) {
            if (tableDiff == null || tableDiff.getChange() == null
                    || !tableDiff.getChange().isChange() || !tableDiff.isSelected()) {
                continue;
            }
            if (!tableIncluded(effective, tableDiff)) {
                continue;
            }
            TableSelection tableSelection = tableSelectionOf(effective, tableDiff);
            boolean createOrAlter = tableSelection == null || tableSelection.isCreateOrAlter();
            ChangeType change = tableDiff.getChange();
            FieldChange typeChange = findFieldChange(tableDiff.getTableChanges(), "tableType");

            if (typeChange != null) {
                handleTableTypeChange(generator, tableDiff, typeChange, createOrAlter,
                        plan, dropTables, createTables, createTableIndexes, createTableForeignKeys,
                        dropViews, createViews);
                continue;
            }
            if (isView(tableDiff)) {
                handleView(generator, tableDiff, change, createOrAlter, effective,
                        createViews, alterViews, dropViews, plan);
                continue;
            }
            switch (change) {
                case ADDED -> handleExtraTable(generator, tableDiff, createOrAlter,
                        dropTables, plan);
                case REMOVED -> handleMissingTable(generator, tableDiff, tableSelection,
                        createTables, createTableIndexes, createTableForeignKeys, plan);
                case MODIFIED -> handleModifiedTable(generator, tableDiff, tableSelection,
                        createOrAlter, dropForeignKeys, dropConstraints, dropIndexes,
                        modifyColumns, dropColumns, addColumns, addIndexes, addConstraints,
                        comments, plan);
                default -> {
                    // UNCHANGED 已被上面的过滤排除
                }
            }
        }

        // 组装语句（顺序即执行顺序）
        List<SqlStatement> statements = new ArrayList<>();
        addAll(statements, dropForeignKeys, SECTION_DROP_FK, plan);
        addAll(statements, dropConstraints, SECTION_DROP_CONSTRAINT, plan);
        addAll(statements, dropIndexes, SECTION_DROP_INDEX, plan);
        addAll(statements, modifyColumns, SECTION_MODIFY_COLUMN, plan);
        addAll(statements, dropColumns, SECTION_DROP_COLUMN, plan);
        addAll(statements, addColumns, SECTION_ADD_COLUMN, plan);
        addAll(statements, addIndexes, SECTION_ADD_INDEX, plan);
        addAll(statements, addConstraints, SECTION_ADD_CONSTRAINT, plan);
        addAll(statements, comments, SECTION_COMMENT, plan);
        addAll(statements, createTables, SECTION_CREATE_TABLE, plan);
        addAll(statements, createTableIndexes, SECTION_CREATE_TABLE_INDEX, plan);
        addAll(statements, createTableForeignKeys, SECTION_CREATE_TABLE_FK, plan);
        addAll(statements, dropViews, SECTION_DROP_VIEW, plan);
        addAll(statements, dropTables, SECTION_DROP_TABLE, plan);
        addAll(statements, alterViews, SECTION_ALTER_VIEW, plan);
        addAll(statements, createViews, SECTION_CREATE_VIEW, plan);

        // 限制脚本语句数量，避免一次性导出过大脚本拖垮界面/执行端
        int limit = properties.getMaxStatementsPerScript();
        if (limit > 0 && statements.size() > limit) {
            plan.warnings.add("脚本语句数 " + statements.size() + " 超过上限 " + limit + "，已截断");
            statements = new ArrayList<>(statements.subList(0, limit));
        }
        plan.statements = statements;
        return plan;
    }

    // ------------------------------------------------------------------ 删除对象

    private void handleExtraTable(DdlGenerator generator, TableDiff tableDiff, boolean createOrAlter,
                                  List<SqlStatement> dropTables, Plan plan) {
        // 只在新库存在，旧库没有：为实现“新库与旧库一致”需要删除该表
        if (!createOrAlter) {
            plan.warnings.add("表 " + tableDiff.displayName() + " 在旧库中不存在，但当前选择未允许删除，已跳过");
            return;
        }
        SqlStatement statement = generator.dropTable(shell(tableDiff));
        if (statement == null) {
            plan.warnings.add("表 " + tableDiff.displayName() + " 在旧库中不存在，但当前方言无法生成删除语句");
            return;
        }
        dropTables.add(statement);
    }

    private void handleMissingTable(DdlGenerator generator, TableDiff tableDiff, TableSelection tableSelection,
                                    List<SqlStatement> createTables, List<SqlStatement> createIndexes,
                                    List<SqlStatement> createForeignKeys, Plan plan) {
        // 只在旧库存在，新库缺失：按旧库定义重建
        TableDef table = reconstructTable(generator.dbType(), tableDiff, tableSelection);
        if (table.getColumns().isEmpty()) {
            plan.warnings.add("表 " + tableDiff.displayName() + " 需要新建，但缺少列定义，已跳过");
            return;
        }
        createTables.addAll(generator.createTable(table));
        createIndexes.addAll(generator.createIndexes(table));
        List<ConstraintDef> foreignKeys = selectedConstraints(tableDiff, tableSelection, ConstraintType.FOREIGN_KEY);
        createForeignKeys.addAll(generator.addConstraints(table, foreignKeys));
        plan.tablesTouched.add(tableDiff.key());
    }

    // ------------------------------------------------------------------ 修改对象

    private void handleModifiedTable(DdlGenerator generator, TableDiff tableDiff, TableSelection tableSelection,
                                     boolean createOrAlter,
                                     List<SqlStatement> dropForeignKeys,
                                     List<SqlStatement> dropConstraints,
                                     List<SqlStatement> dropIndexes,
                                     List<SqlStatement> modifyColumns,
                                     List<SqlStatement> dropColumns,
                                     List<SqlStatement> addColumns,
                                     List<SqlStatement> addIndexes,
                                     List<SqlStatement> addConstraints,
                                     List<SqlStatement> comments,
                                     Plan plan) {
        TableDef shell = shell(tableDiff);
        plan.tablesTouched.add(tableDiff.key());
        boolean allowDrops = plan.allowDrops;
        boolean allowBreaking = plan.allowBreaking;
        // 被跳过重建的约束/索引名称：后续不再补建，避免生成“只删不建/只建不删”的半截脚本
        Set<String> skippedConstraints = new LinkedHashSet<>();
        Set<String> skippedIndexes = new LinkedHashSet<>();

        // ① 删除新库多出的约束：旧库缺失（ADDED）或定义不同（MODIFIED，先删新库定义）
        for (ConstraintDiff constraintDiff : safe(tableDiff.getConstraints())) {
            if (!constraintSelected(tableSelection, constraintDiff) || constraintDiff.getChange() == null) {
                continue;
            }
            ChangeType change = constraintDiff.getChange();
            if (change == ChangeType.REMOVED || change == ChangeType.UNCHANGED) {
                continue; // 只在旧库存在（REMOVED）→ 放 ③ 补建；UNCHANGED 无需任何操作
            }
            if (constraintDiff.getType() == ConstraintType.DEFAULT) {
                // 默认值约束与列默认值同源：由列定义变更（modifyColumn/addColumn）统一处理，避免重复增删
                continue;
            }
            ConstraintDef toDrop = constraintDiff.getNewConstraint();
            if (toDrop == null) {
                continue;
            }
            // ADDED：目标库多出的约束，属于“净删除”，必须允许删除对象；
            // MODIFIED：定义不同需要先删后建，净效果是修改（约束会立即重建），只要求允许破坏性变更。
            boolean extraConstraint = change == ChangeType.ADDED;
            boolean rebuildConstraint = change == ChangeType.MODIFIED;
            if (extraConstraint && !allowDrops) {
                skippedConstraints.add(constraintDiff.getName());
                plan.warnings.add("约束 " + tableDiff.displayName() + "." + constraintDiff.getName()
                        + " 在待升级库多出，需要删除，但未启用“允许删除对象”，已跳过");
                continue;
            }
            if (rebuildConstraint && !allowBreaking) {
                skippedConstraints.add(constraintDiff.getName());
                plan.warnings.add("约束 " + tableDiff.displayName() + "." + constraintDiff.getName()
                        + " 定义不同需要先删后建，但未允许破坏性变更，已跳过");
                continue;
            }
            SqlStatement statement = generator.dropConstraint(shell, toDrop);
            if (statement != null) {
                if (rebuildConstraint) {
                    // 先删后建：该 DROP 净效果是修改，登记后不受 allowDrops 限制
                    plan.rebuildDrops.add(statement);
                }
                if (toDrop.getType() == ConstraintType.FOREIGN_KEY) {
                    dropForeignKeys.add(statement);
                } else {
                    if (toDrop.getType() == ConstraintType.PRIMARY_KEY
                            || toDrop.getType() == ConstraintType.UNIQUE) {
                        plan.warnings.add("约束 " + tableDiff.displayName() + "." + constraintDiff.getName()
                                + " 需要删除重建；若被其它表的外键引用，请先删除那些引用外键再执行");
                    }
                    dropConstraints.add(statement);
                }
            }
        }
        // ① 删除新库多出的索引：旧库缺失（ADDED）或定义不同（MODIFIED）
        for (IndexDiff indexDiff : safe(tableDiff.getIndexes())) {
            if (!indexSelected(tableSelection, indexDiff) || indexDiff.getChange() == null) {
                continue;
            }
            ChangeType change = indexDiff.getChange();
            if (change == ChangeType.REMOVED || change == ChangeType.UNCHANGED) {
                continue; // 只在旧库存在（REMOVED）→ 放 ③ 补建；UNCHANGED 无需任何操作
            }
            IndexDef toDrop = indexDiff.getNewIndex();
            if (toDrop == null || toDrop.isPrimary()) {
                // 主键索引随主键约束处理，避免重复删除
                continue;
            }
            // ADDED：目标库多出的索引，属于“净删除”，必须允许删除对象；
            // MODIFIED：定义不同需要先删后建，净效果是修改（索引会立即重建），只要求允许破坏性变更。
            boolean extraIndex = change == ChangeType.ADDED;
            boolean rebuildIndex = change == ChangeType.MODIFIED;
            if (extraIndex && !allowDrops) {
                skippedIndexes.add(indexDiff.getName());
                plan.warnings.add("索引 " + tableDiff.displayName() + "." + indexDiff.getName()
                        + " 在待升级库多出，需要删除，但未启用“允许删除对象”，已跳过");
                continue;
            }
            if (rebuildIndex && !allowBreaking) {
                skippedIndexes.add(indexDiff.getName());
                plan.warnings.add("索引 " + tableDiff.displayName() + "." + indexDiff.getName()
                        + " 定义不同需要先删后建，但未允许破坏性变更，已跳过");
                continue;
            }
            SqlStatement indexStatement = generator.dropIndex(shell, toDrop);
            if (indexStatement != null) {
                if (rebuildIndex) {
                    // 先删后建：该 DROP 净效果是修改，登记后不受 allowDrops 限制
                    plan.rebuildDrops.add(indexStatement);
                }
                dropIndexes.add(indexStatement);
            }
        }

        // ② 列：修改 / 删除新库多出的列 / 新增旧库有而新库缺的列
        for (ColumnDiff columnDiff : safe(tableDiff.getColumns())) {
            if (!columnSelected(tableSelection, columnDiff) || columnDiff.getChange() == null) {
                continue;
            }
            switch (columnDiff.getChange()) {
                case MODIFIED -> {
                    if (columnDiff.getOldColumn() == null || columnDiff.getNewColumn() == null) {
                        continue;
                    }
                    if (!allowBreaking && columnDiff.hasBreakingChange()) {
                        plan.warnings.add("列 " + tableDiff.displayName() + "." + columnDiff.getName()
                                + " 的定义变化包含破坏性变更，但未允许破坏性变更，已跳过");
                        continue;
                    }
                    // 注意方向：ColumnDiff.oldColumn 是基准库（期望状态），newColumn 是待升级库（当前状态）；
                    // 生成器约定 (oldColumn=当前, newColumn=目标)，因此这里交换参数，让 DDL 朝期望状态修改。
                    List<SqlStatement> statements = generator.modifyColumn(shell,
                            columnDiff.getNewColumn(), columnDiff.getOldColumn());
                    if (statements.isEmpty()) {
                        plan.warnings.add("列 " + tableDiff.displayName() + "." + columnDiff.getName()
                                + " 的定义发生变化，但当前方言无法自动修改，请人工处理");
                    }
                    modifyColumns.addAll(statements);
                    if (!Objects.equals(trimToNull(columnDiff.getOldColumn().getComment()),
                            trimToNull(columnDiff.getNewColumn().getComment()))) {
                        comments.addAll(generator.columnComments(shell, columnDiff.getOldColumn(), true));
                    }
                }
                case ADDED -> {
                    // 只在新库存在：旧库期望状态里没有该列，需要删除
                    if (columnDiff.getNewColumn() == null) {
                        continue;
                    }
                    if (!allowDrops) {
                        plan.warnings.add("列 " + tableDiff.displayName() + "." + columnDiff.getName()
                                + " 在旧库中不存在，但未启用“允许删除对象”，已跳过删除");
                        continue;
                    }
                    dropColumns.add(generator.dropColumn(shell, columnDiff.getNewColumn()));
                }
                case REMOVED -> {
                    // 只在旧库存在：需要新增到新库
                    if (columnDiff.getOldColumn() == null) {
                        continue;
                    }
                    addColumns.addAll(generator.addColumn(shell, columnDiff.getOldColumn()));
                }
                default -> {
                    // UNCHANGED 不处理
                }
            }
        }

        // ③ 补建旧库有、新库缺的索引/约束（跳过上方已放弃重建的项）
        for (IndexDiff indexDiff : safe(tableDiff.getIndexes())) {
            if (!indexSelected(tableSelection, indexDiff) || indexDiff.getChange() == null) {
                continue;
            }
            if (indexDiff.getChange() == ChangeType.ADDED
                    || indexDiff.getChange() == ChangeType.UNCHANGED
                    || skippedIndexes.contains(indexDiff.getName())) {
                continue;
            }
            IndexDef toCreate = indexDiff.getOldIndex();
            if (toCreate == null || toCreate.isPrimary()) {
                continue;
            }
            addIndexes.add(generator.createIndex(shell, toCreate));
        }
        for (ConstraintDiff constraintDiff : safe(tableDiff.getConstraints())) {
            if (!constraintSelected(tableSelection, constraintDiff) || constraintDiff.getChange() == null) {
                continue;
            }
            if (constraintDiff.getChange() == ChangeType.ADDED
                    || constraintDiff.getChange() == ChangeType.UNCHANGED
                    || skippedConstraints.contains(constraintDiff.getName())) {
                continue;
            }
            ConstraintDef toCreate = constraintDiff.getOldConstraint();
            if (toCreate == null) {
                continue;
            }
            if (toCreate.getType() == ConstraintType.DEFAULT) {
                // 默认值约束由列定义（addColumn/modifyColumn）统一处理，这里不重复创建
                continue;
            }
            // 不允许破坏性变更时，主键/外键补建也可能影响既有数据，跳过并提示
            if (!allowBreaking && (toCreate.getType() == ConstraintType.PRIMARY_KEY
                    || toCreate.getType() == ConstraintType.FOREIGN_KEY)) {
                plan.warnings.add("约束 " + tableDiff.displayName() + "." + constraintDiff.getName()
                        + " 需要补建，但未允许破坏性变更，已跳过");
                continue;
            }
            SqlStatement statement = generator.addConstraint(shell, toCreate);
            if (statement == null) {
                plan.warnings.add("约束 " + tableDiff.displayName() + "." + constraintDiff.getName()
                        + " 需要新增，但当前方言无法生成对应语句");
            } else {
                addConstraints.add(statement);
            }
        }

        // 表注释：目标是旧库注释
        if (createOrAlter && !Objects.equals(trimToNull(tableDiff.getCommentOld()),
                trimToNull(tableDiff.getCommentNew()))) {
            TableDef commentTable = withComment(tableDiff, tableDiff.getCommentOld());
            comments.addAll(generator.tableComments(commentTable, true));
        }
    }

    // ------------------------------------------------------------------ 表类型变化

    private void handleTableTypeChange(DdlGenerator generator, TableDiff tableDiff, FieldChange typeChange,
                                       boolean createOrAlter, Plan plan,
                                       List<SqlStatement> dropTables, List<SqlStatement> createTables,
                                       List<SqlStatement> createTableIndexes,
                                       List<SqlStatement> createTableForeignKeys,
                                       List<SqlStatement> dropViews, List<SqlStatement> createViews) {
        if (!plan.allowBreaking) {
            plan.warnings.add("表 " + tableDiff.displayName()
                    + " 的表类型（TABLE/VIEW）发生变化，属于破坏性变更，但未允许破坏性变更，已跳过");
            return;
        }
        if (!createOrAlter) {
            plan.warnings.add("表 " + tableDiff.displayName() + " 的表类型（TABLE/VIEW）发生变化，但当前选择不允许重建，已跳过");
            return;
        }
        String desiredType = typeChange.getOldValue();
        TableDef shell = shell(tableDiff);
        boolean desiredView = desiredType != null && desiredType.toUpperCase(Locale.ROOT).contains("VIEW");
        plan.tablesTouched.add(tableDiff.key());
        if (desiredView) {
            // 旧库是视图、新库是表：删表后建视图
            dropTables.add(generator.dropTable(shell));
            TableDef view = reconstructView(tableDiff, "VIEW");
            if (view != null) {
                createViews.add(generator.createView(view));
            }
        } else {
            // 旧库是表、新库是视图：删视图后按旧库定义建表
            dropViews.add(generator.dropView(shell));
            TableDef table = reconstructTable(generator.dbType(), tableDiff, null);
            if (!table.getColumns().isEmpty()) {
                createTables.addAll(generator.createTable(table));
                createTableIndexes.addAll(generator.createIndexes(table));
                createTableForeignKeys.addAll(generator.addConstraints(table,
                        constraintsOfType(table, ConstraintType.FOREIGN_KEY)));
            }
        }
        plan.warnings.add("表 " + tableDiff.displayName() + " 的表类型发生变化，已按“删除+重建”生成语句，请人工确认");
    }

    // ---------------------------------------------------------------------- 视图

    private void handleView(DdlGenerator generator, TableDiff tableDiff, ChangeType change, boolean createOrAlter,
                            SchemaSelection selection, List<SqlStatement> createViews,
                            List<SqlStatement> alterViews, List<SqlStatement> dropViews, Plan plan) {
        if (!createOrAlter) {
            return;
        }
        plan.tablesTouched.add(tableDiff.key());
        switch (change) {
            case REMOVED -> {
                // 只在旧库存在 → 在新库创建
                TableDef view = reconstructView(tableDiff, "VIEW");
                if (view == null) {
                    plan.warnings.add("视图 " + tableDiff.displayName() + " 需要创建，但缺少视图定义，已跳过");
                    return;
                }
                createViews.add(generator.createView(view));
            }
            case ADDED -> {
                // 只在新库存在 → 旧库没有，需要删除
                TableDef shell = shell(tableDiff);
                dropViews.add(generator.dropView(shell));
            }
            case MODIFIED -> {
                TableDef view = reconstructView(tableDiff, "VIEW");
                if (view == null) {
                    plan.warnings.add("视图 " + tableDiff.displayName() + " 定义变化，但无法还原旧库视图定义，已跳过");
                    return;
                }
                alterViews.add(generator.alterView(view));
                if (!Objects.equals(trimToNull(tableDiff.getCommentOld()),
                        trimToNull(tableDiff.getCommentNew()))) {
                    TableDef commentView = withComment(tableDiff, tableDiff.getCommentOld());
                    alterViews.addAll(generator.tableComments(commentView, true));
                }
            }
            default -> {
                // UNCHANGED
            }
        }
    }

    // ---------------------------------------------------------------- 定义还原

    /** 按旧库定义构造表（REMOVED 表/列重建用）。 */
    private TableDef reconstructTable(DbType dbType, TableDiff tableDiff, TableSelection tableSelection) {
        List<ColumnDef> columns = new ArrayList<>();
        for (ColumnDiff columnDiff : safe(tableDiff.getColumns())) {
            ColumnDef column = columnDiff.getOldColumn();
            if (column == null) {
                continue;
            }
            if (tableSelection != null && !columnSelected(tableSelection, columnDiff)) {
                continue;
            }
            columns.add(column);
        }
        columns.sort((a, b) -> Integer.compare(ordinalOf(a), ordinalOf(b)));
        List<IndexDef> indexes = new ArrayList<>();
        for (IndexDiff indexDiff : safe(tableDiff.getIndexes())) {
            if (indexDiff.getOldIndex() != null
                    && (tableSelection == null || indexSelected(tableSelection, indexDiff))) {
                indexes.add(indexDiff.getOldIndex());
            }
        }
        List<ConstraintDef> constraints = new ArrayList<>();
        for (ConstraintDiff constraintDiff : safe(tableDiff.getConstraints())) {
            if (constraintDiff.getOldConstraint() != null
                    && (tableSelection == null || constraintSelected(tableSelection, constraintDiff))) {
                constraints.add(constraintDiff.getOldConstraint());
            }
        }
        String tableType = tableDiff.getTableType() == null ? "TABLE" : tableDiff.getTableType();
        return TableDef.builder()
                .schema(tableDiff.getSchema())
                .name(tableDiff.getName())
                .tableType(tableType)
                .comment(tableDiff.getCommentOld())
                .rowCount(tableDiff.getOldRowCount())
                .columns(columns)
                .indexes(indexes)
                .constraints(constraints)
                .build();
    }

    /** 从 tableChanges 的 definition 字段还原视图定义；旧库定义在 oldValue。 */
    private TableDef reconstructView(TableDiff tableDiff, String tableType) {
        String definition = null;
        for (FieldChange change : safe(tableDiff.getTableChanges())) {
            if (change != null && "definition".equalsIgnoreCase(change.getField())) {
                definition = change.getOldValue();
                break;
            }
        }
        if (definition == null || definition.isBlank()) {
            return null;
        }
        List<String> lines = new ArrayList<>();
        for (String line : definition.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            lines.add(line);
        }
        return TableDef.builder()
                .schema(tableDiff.getSchema())
                .name(tableDiff.getName())
                .tableType(tableType)
                .comment(tableDiff.getCommentOld())
                .columns(new ArrayList<>())
                .indexes(new ArrayList<>())
                .constraints(new ArrayList<>())
                .definition(lines)
                .build();
    }

    // ---------------------------------------------------------------- 选择过滤

    private boolean tableIncluded(SchemaSelection selection, TableDiff tableDiff) {
        if (selection.getTables() == null || selection.getTables().isEmpty()) {
            return true;
        }
        return selection.forTable(tableDiff.key()) != null;
    }

    private TableSelection tableSelectionOf(SchemaSelection selection, TableDiff tableDiff) {
        if (selection.getTables() == null || selection.getTables().isEmpty()) {
            return null;
        }
        return selection.forTable(tableDiff.key());
    }

    private boolean columnSelected(TableSelection tableSelection, ColumnDiff columnDiff) {
        if (tableSelection == null) {
            return true;
        }
        return selectedByName(tableSelection.getColumns(), columnDiff.getName());
    }

    private boolean indexSelected(TableSelection tableSelection, IndexDiff indexDiff) {
        if (tableSelection == null) {
            return true;
        }
        return selectedByName(tableSelection.getIndexes(), indexDiff.getName());
    }

    private boolean constraintSelected(TableSelection tableSelection, ConstraintDiff constraintDiff) {
        if (tableSelection == null) {
            return true;
        }
        return selectedByName(tableSelection.getConstraints(), constraintDiff.getName());
    }

    /** null=全部改动，空集=不处理该类别，否则按名称（大小写不敏感）匹配。 */
    private static boolean selectedByName(Set<String> names, String name) {
        if (names == null) {
            return true;
        }
        if (names.isEmpty()) {
            return false;
        }
        if (name == null) {
            return false;
        }
        for (String candidate : names) {
            if (candidate != null && candidate.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private List<ConstraintDef> selectedConstraints(TableDiff tableDiff, TableSelection tableSelection,
                                                    ConstraintType type) {
        List<ConstraintDef> result = new ArrayList<>();
        for (ConstraintDiff constraintDiff : safe(tableDiff.getConstraints())) {
            if (constraintDiff.getOldConstraint() == null || constraintDiff.getOldConstraint().getType() != type) {
                continue;
            }
            if (tableSelection != null && !constraintSelected(tableSelection, constraintDiff)) {
                continue;
            }
            result.add(constraintDiff.getOldConstraint());
        }
        return result;
    }

    private static List<ConstraintDef> constraintsOfType(TableDef table, ConstraintType type) {
        List<ConstraintDef> result = new ArrayList<>();
        for (ConstraintDef constraint : safe(table.getConstraints())) {
            if (constraint.getType() == type) {
                result.add(constraint);
            }
        }
        return result;
    }

    // ---------------------------------------------------------------- 工具

    private void addAll(List<SqlStatement> target, List<SqlStatement> statements, String section, Plan plan) {
        for (SqlStatement statement : statements) {
            if (statement == null) {
                continue;
            }
            statement.setSection(section);
            if (statement.getKind() == SqlStatement.Kind.DROP) {
                boolean rebuild = plan.rebuildDrops.contains(statement);
                if (!plan.allowBreaking) {
                    // 破坏性变更总开关关闭：所有 DROP 都不生成，保留 warning 供界面展示
                    plan.warnings.add("未允许破坏性变更，已跳过：" + statement.getDescription());
                    continue;
                }
                if (!plan.allowDrops && !rebuild) {
                    // 「先删后建」的 DROP 净效果是修改对象，不要求 allowDrops；其余 DROP 属于净删除
                    plan.warnings.add("未启用“允许删除对象”，已跳过：" + statement.getDescription());
                    continue;
                }
            }
            target.add(statement);
        }
    }

    private TableDef shell(TableDiff tableDiff) {
        return TableDef.builder()
                .schema(tableDiff.getSchema())
                .name(tableDiff.getName())
                .tableType(tableDiff.getTableType() == null ? "TABLE" : tableDiff.getTableType())
                .build();
    }

    private static boolean isView(TableDiff tableDiff) {
        return tableDiff.getTableType() != null
                && tableDiff.getTableType().toUpperCase(Locale.ROOT).contains("VIEW");
    }

    private static FieldChange findFieldChange(List<FieldChange> changes, String field) {
        for (FieldChange change : safe(changes)) {
            if (change != null && field.equalsIgnoreCase(change.getField())) {
                return change;
            }
        }
        return null;
    }

    private static int ordinalOf(ColumnDef column) {
        return column.getOrdinal() <= 0 ? Integer.MAX_VALUE : column.getOrdinal();
    }

    /** 构造一个只带表名与目标注释的轻量表定义（用于生成注释语句）。 */
    private static TableDef withComment(TableDiff tableDiff, String comment) {
        return TableDef.builder()
                .schema(tableDiff.getSchema())
                .name(tableDiff.getName())
                .tableType(tableDiff.getTableType() == null ? "TABLE" : tableDiff.getTableType())
                .comment(comment)
                .build();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static SqlScript.Dialect toDialect(DbType dbType) {
        if (dbType == null) {
            throw new IllegalArgumentException("目标数据库类型不能为空");
        }
        return SqlScript.Dialect.valueOf(dbType.name());
    }

    private static <T> List<T> safe(List<T> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<T> result = new ArrayList<>(values.size());
        for (T value : values) {
            if (value != null) {
                result.add(value);
            }
        }
        return result;
    }

    /** planStatements 的中间结果。 */
    private static final class Plan {
        private List<SqlStatement> statements = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();
        private final Set<String> tablesTouched = new LinkedHashSet<>();
        /** 是否允许生成 DROP 类语句（来自 SchemaSelection.allowDrops）。 */
        private boolean allowDrops;
        /** 是否允许生成破坏性变更（类型收窄 / NULL→NOT NULL / 约束重建等）。 */
        private boolean allowBreaking = true;
        /**
         * 「先删后建」语句中的 DROP：它们净效果是修改对象（对象会立即被重建），
         * 因此只受 allowBreaking 控制，不受 allowDrops 限制。
         */
        private final Set<SqlStatement> rebuildDrops = Collections.newSetFromMap(new IdentityHashMap<>());
    }
}

