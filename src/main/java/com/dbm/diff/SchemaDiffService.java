package com.dbm.diff;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.dbm.domain.ChangeType;
import com.dbm.domain.ColumnDef;
import com.dbm.domain.ColumnDiff;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintDiff;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DiffSummary;
import com.dbm.domain.FieldChange;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.IndexDiff;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SchemaSnapshot;
import com.dbm.domain.TableDef;
import com.dbm.domain.TableDiff;
import com.dbm.service.ProgressSink;

/**
 * 结构比对引擎：比较新旧两个快照中的表 / 视图、列、索引与约束。
 *
 * <p>本类是纯内存计算：不访问数据库，也不负责持久化（由调用方保存
 * {@link SchemaDiff}）。表、列、索引、约束的匹配键都按大小写不敏感处理，
 * 输出顺序按 {@code schema.name} 的字典序稳定排列。</p>
 *
 * <p>约定：旧库代表期望状态，新库代表当前状态，因此只在新库出现的对象是
 * {@link ChangeType#ADDED}，只在旧库出现的对象是 {@link ChangeType#REMOVED}。</p>
 */
@Service
public class SchemaDiffService implements SchemaDiffer {

    private static final String ID_PREFIX = "sd";

    // ------------------------------------------------------------------ 主流程

    @Override
    public SchemaDiff compare(SchemaSnapshot oldSnapshot, SchemaSnapshot newSnapshot, ProgressSink sink) {
        if (oldSnapshot == null || newSnapshot == null) {
            throw new IllegalArgumentException("结构比对需要新旧两个快照");
        }
        ProgressSink progress = sink == null ? ProgressSink.NOOP : sink;
        long started = System.currentTimeMillis();
        progress.checkCancelled();

        Map<String, TableDef> oldTables = indexTables(oldSnapshot.getTables());
        Map<String, TableDef> newTables = indexTables(newSnapshot.getTables());
        // 合并两侧对象名，按大小写不敏感字典序稳定输出
        Set<String> keys = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        keys.addAll(oldTables.keySet());
        keys.addAll(newTables.keySet());

        List<String> warnings = new ArrayList<>();
        mergeWarnings(warnings, "旧库", oldSnapshot.getWarnings());
        mergeWarnings(warnings, "新库", newSnapshot.getWarnings());

        DiffSummary summary = new DiffSummary();
        List<TableDiff> tables = new ArrayList<>(keys.size());
        int total = keys.size();
        int done = 0;
        for (String key : keys) {
            progress.checkCancelled();
            TableDef oldTable = oldTables.get(key);
            TableDef newTable = newTables.get(key);
            TableDiff tableDiff;
            if (oldTable == null) {
                // 只在新库存在 → 新增对象
                tableDiff = oneSideDiff(newTable, false);
                summary.setTablesAdded(summary.getTablesAdded() + 1);
            } else if (newTable == null) {
                // 只在旧库存在 → 待新增对象（旧库期望状态里有，新库缺失）
                tableDiff = oneSideDiff(oldTable, true);
                summary.setTablesRemoved(summary.getTablesRemoved() + 1);
            } else {
                tableDiff = bothSideDiff(oldTable, newTable);
                if (tableDiff.getChange() == ChangeType.MODIFIED) {
                    summary.setTablesModified(summary.getTablesModified() + 1);
                } else {
                    summary.setTablesUnchanged(summary.getTablesUnchanged() + 1);
                }
                // 列 / 索引 / 约束的计数只统计两侧都存在的对象，避免与新删表重复计数
                addItemCounts(summary, tableDiff);
            }
            summary.setBreakingChanges(summary.getBreakingChanges() + countBreaking(tableDiff));
            tables.add(tableDiff);
            done++;
            progress.progress(done, total, "结构比对：" + tableDiff.key());
        }
        summary.setTablesCompared(total);

        progress.log("结构比对完成：对象 " + total + " 个，变更对象 "
                + (summary.getTablesAdded() + summary.getTablesRemoved() + summary.getTablesModified()) + " 个");

        return SchemaDiff.builder()
                .id(newId())
                .createdAt(Instant.now())
                .durationMs(System.currentTimeMillis() - started)
                .oldProfileId(oldSnapshot.getProfileId())
                .oldProfileName(oldSnapshot.getProfileName())
                .newProfileId(newSnapshot.getProfileId())
                .newProfileName(newSnapshot.getProfileName())
                .summary(summary)
                .tables(tables)
                .warnings(warnings)
                .build();
    }

    // ------------------------------------------------------------ 两侧都存在的对象

    private TableDiff bothSideDiff(TableDef oldTable, TableDef newTable) {
        // 只要任意一侧是视图，列比较就采用视图的宽松规则（只比较列名与 rawType）
        boolean view = oldTable.isView() || newTable.isView();

        List<FieldChange> tableChanges = new ArrayList<>();
        // 表类型变化：TABLE <-> VIEW 属于破坏性变化
        String oldType = trimToNull(oldTable.getTableType());
        String newType = trimToNull(newTable.getTableType());
        if (oldType != null && newType != null && !oldType.equalsIgnoreCase(newType)) {
            tableChanges.add(FieldChange.of("tableType", "表类型", oldType, newType, true));
        }
        // 表注释变化
        if (!eqText(oldTable.getComment(), newTable.getComment())) {
            tableChanges.add(FieldChange.of("comment", "表注释",
                    trimToNull(oldTable.getComment()), trimToNull(newTable.getComment()), false));
        }
        // 视图定义变化
        if (oldTable.isView() && newTable.isView()) {
            String oldDefinition = definitionOf(oldTable);
            String newDefinition = definitionOf(newTable);
            if (oldDefinition != null && newDefinition != null
                    && !normalizeDefinition(oldDefinition).equals(normalizeDefinition(newDefinition))) {
                tableChanges.add(FieldChange.of("definition", "视图定义", oldDefinition, newDefinition, false));
            }
        }

        List<ColumnDiff> columns = compareColumns(oldTable, newTable, view);
        List<IndexDiff> indexes = compareIndexes(oldTable, newTable);
        List<ConstraintDiff> constraints = compareConstraints(oldTable, newTable);

        boolean changed = !tableChanges.isEmpty() || hasItemChange(columns) || hasItemChange(indexes)
                || hasItemChange(constraints);

        return TableDiff.builder()
                .schema(schemaOf(oldTable, newTable))
                .name(nameOf(oldTable, newTable))
                .tableType(prefer(newTable.getTableType(), oldTable.getTableType()))
                .change(changed ? ChangeType.MODIFIED : ChangeType.UNCHANGED)
                .oldRowCount(oldTable.getRowCount())
                .newRowCount(newTable.getRowCount())
                .commentOld(trimToNull(oldTable.getComment()))
                .commentNew(trimToNull(newTable.getComment()))
                .columns(columns)
                .indexes(indexes)
                .constraints(constraints)
                .tableChanges(tableChanges)
                .selected(changed)
                .build();
    }

    // ------------------------------------------------------------------ 单侧对象

    /** 只在一侧存在的对象：整表（含全部列、索引、约束）标记为 ADDED / REMOVED。 */
    private TableDiff oneSideDiff(TableDef table, boolean removed) {
        ChangeType change = removed ? ChangeType.REMOVED : ChangeType.ADDED;
        List<ColumnDiff> columns = new ArrayList<>();
        for (ColumnDef column : safe(table.getColumns())) {
            columns.add(oneSideColumn(column, removed));
        }
        List<IndexDiff> indexes = new ArrayList<>();
        for (IndexDef index : safe(table.getIndexes())) {
            indexes.add(IndexDiff.builder()
                    .name(indexName(index, ""))
                    .change(change)
                    .oldIndex(removed ? index : null)
                    .newIndex(removed ? null : index)
                    .fieldChanges(new ArrayList<>())
                    .selected(true)
                    .build());
        }
        List<ConstraintDiff> constraints = new ArrayList<>();
        for (ConstraintDef constraint : safe(table.getConstraints())) {
            constraints.add(ConstraintDiff.builder()
                    .name(constraintName(constraint, ""))
                    .type(constraint.getType())
                    .change(change)
                    .oldConstraint(removed ? constraint : null)
                    .newConstraint(removed ? null : constraint)
                    .fieldChanges(new ArrayList<>())
                    .selected(true)
                    .build());
        }
        // 单侧视图没有列/索引可携带，新增/删除视图所需的 definition 放进 tableChanges，
        // 供 DDL 生成器还原 CREATE VIEW / DROP VIEW。
        List<FieldChange> tableChanges = new ArrayList<>();
        if (table.isView()) {
            String definition = definitionOf(table);
            if (definition != null) {
                tableChanges.add(FieldChange.of("definition", "视图定义",
                        removed ? definition : null, removed ? null : definition, false));
            }
        }
        return TableDiff.builder()
                .schema(schemaOf(table, table))
                .name(nameOf(table, table))
                .tableType(trimToNull(table.getTableType()))
                .change(change)
                .oldRowCount(removed ? table.getRowCount() : 0L)
                .newRowCount(removed ? 0L : table.getRowCount())
                .commentOld(removed ? trimToNull(table.getComment()) : null)
                .commentNew(removed ? null : trimToNull(table.getComment()))
                .columns(columns)
                .indexes(indexes)
                .constraints(constraints)
                .tableChanges(tableChanges)
                .selected(true)
                .build();
    }

    private ColumnDiff oneSideColumn(ColumnDef column, boolean removed) {
        List<FieldChange> fieldChanges = new ArrayList<>();
        if (removed) {
            // 删除列会丢数据，按契约标记为破坏性变化
            fieldChanges.add(FieldChange.of("drop", "删除列", column.signature(), null, true));
        }
        return ColumnDiff.builder()
                .name(column.getName())
                .change(removed ? ChangeType.REMOVED : ChangeType.ADDED)
                .oldColumn(removed ? column : null)
                .newColumn(removed ? null : column)
                .fieldChanges(fieldChanges)
                .selected(true)
                .build();
    }

    // -------------------------------------------------------------------- 列比对

    private List<ColumnDiff> compareColumns(TableDef oldTable, TableDef newTable, boolean view) {
        List<ColumnDiff> result = new ArrayList<>();
        Map<String, ColumnDef> newColumns = new HashMap<>();
        for (ColumnDef column : safe(newTable.getColumns())) {
            if (column != null && column.getName() != null) {
                newColumns.putIfAbsent(columnKey(column.getName()), column);
            }
        }
        Set<String> matched = new HashSet<>();
        for (ColumnDef oldColumn : safe(oldTable.getColumns())) {
            ColumnDef newColumn = newColumns.get(columnKey(oldColumn.getName()));
            if (newColumn == null) {
                result.add(oneSideColumn(oldColumn, true));
                continue;
            }
            matched.add(columnKey(newColumn.getName()));
            List<FieldChange> fieldChanges = view
                    ? compareViewColumn(oldColumn, newColumn)
                    : compareColumnFields(oldColumn, newColumn);
            ChangeType change = fieldChanges.isEmpty() ? ChangeType.UNCHANGED : ChangeType.MODIFIED;
            result.add(ColumnDiff.builder()
                    .name(prefer(newColumn.getName(), oldColumn.getName()))
                    .change(change)
                    .oldColumn(oldColumn)
                    .newColumn(newColumn)
                    .fieldChanges(fieldChanges)
                    .selected(change.isChange())
                    .build());
        }
        // 新库多出的列
        for (ColumnDef newColumn : safe(newTable.getColumns())) {
            if (!matched.contains(columnKey(newColumn.getName()))) {
                result.add(oneSideColumn(newColumn, false));
            }
        }
        return result;
    }

    /**
     * 视图列只比较列名与 rawType（契约要求放宽），列类型变化仅需重建视图，不算破坏性变化。
     */
    private List<FieldChange> compareViewColumn(ColumnDef oldColumn, ColumnDef newColumn) {
        List<FieldChange> changes = new ArrayList<>();
        if (!eqRawType(oldColumn.getRawType(), newColumn.getRawType())) {
            changes.add(FieldChange.of("rawType", "原始类型",
                    trimToNull(oldColumn.getRawType()), trimToNull(newColumn.getRawType()), false));
        }
        return changes;
    }

    /** 普通表逐字段比较列定义，并给出 breaking 标记。 */
    private List<FieldChange> compareColumnFields(ColumnDef oldColumn, ColumnDef newColumn) {
        List<FieldChange> changes = new ArrayList<>();

        String oldDataType = trimToNull(oldColumn.getDataType());
        String newDataType = trimToNull(newColumn.getDataType());
        if (!eqTypeName(oldDataType, newDataType)) {
            changes.add(FieldChange.of("dataType", "数据类型", oldDataType, newDataType,
                    !sameTypeFamily(oldDataType, newDataType)));
        }
        String oldRawType = trimToNull(oldColumn.getRawType());
        String newRawType = trimToNull(newColumn.getRawType());
        if (!eqRawType(oldRawType, newRawType)) {
            changes.add(FieldChange.of("rawType", "原始类型", oldRawType, newRawType, true));
        }
        if (oldColumn.isNullable() != newColumn.isNullable()) {
            // NOT NULL -> NULL 是放宽，NULL -> NOT NULL 需要先补齐数据，属于破坏性变化
            changes.add(FieldChange.of("nullable", "可空",
                    boolText(oldColumn.isNullable()), boolText(newColumn.isNullable()),
                    oldColumn.isNullable() && !newColumn.isNullable()));
        }
        if (!eqDefaultValue(oldColumn.getDefaultValue(), newColumn.getDefaultValue())) {
            changes.add(FieldChange.of("defaultValue", "默认值",
                    trimToNull(oldColumn.getDefaultValue()), trimToNull(newColumn.getDefaultValue()), false));
        }
        if (oldColumn.isIdentity() != newColumn.isIdentity()) {
            changes.add(FieldChange.of("identity", "自增",
                    boolText(oldColumn.isIdentity()), boolText(newColumn.isIdentity()), true));
        }
        if (oldColumn.isComputed() != newColumn.isComputed()) {
            changes.add(FieldChange.of("computed", "计算列",
                    boolText(oldColumn.isComputed()), boolText(newColumn.isComputed()), true));
        }
        if (!eqText(oldColumn.getGeneratedExpression(), newColumn.getGeneratedExpression())) {
            changes.add(FieldChange.of("generatedExpression", "生成表达式",
                    trimToNull(oldColumn.getGeneratedExpression()),
                    trimToNull(newColumn.getGeneratedExpression()), true));
        }
        if (!Objects.equals(oldColumn.getLength(), newColumn.getLength())) {
            changes.add(FieldChange.of("length", "长度",
                    text(oldColumn.getLength()), text(newColumn.getLength()),
                    lengthShrinks(oldColumn.getLength(), newColumn.getLength())));
        }
        if (!Objects.equals(oldColumn.getPrecision(), newColumn.getPrecision())) {
            changes.add(FieldChange.of("precision", "精度",
                    text(oldColumn.getPrecision()), text(newColumn.getPrecision()),
                    numberShrinks(oldColumn.getPrecision(), newColumn.getPrecision())));
        }
        if (!Objects.equals(oldColumn.getScale(), newColumn.getScale())) {
            changes.add(FieldChange.of("scale", "小数位",
                    text(oldColumn.getScale()), text(newColumn.getScale()),
                    numberShrinks(oldColumn.getScale(), newColumn.getScale())));
        }
        if (!eqCI(oldColumn.getCollation(), newColumn.getCollation())) {
            changes.add(FieldChange.of("collation", "排序规则",
                    trimToNull(oldColumn.getCollation()), trimToNull(newColumn.getCollation()), false));
        }
        if (!eqText(oldColumn.getComment(), newColumn.getComment())) {
            changes.add(FieldChange.of("comment", "列注释",
                    trimToNull(oldColumn.getComment()), trimToNull(newColumn.getComment()), false));
        }
        if (!eqText(oldColumn.getExtra(), newColumn.getExtra())) {
            changes.add(FieldChange.of("extra", "扩展属性",
                    trimToNull(oldColumn.getExtra()), trimToNull(newColumn.getExtra()), false));
        }
        return changes;
    }

    // ------------------------------------------------------------------ 索引比对

    private List<IndexDiff> compareIndexes(TableDef oldTable, TableDef newTable) {
        List<IndexDef> oldIndexes = safe(oldTable.getIndexes());
        List<IndexDef> newIndexes = safe(newTable.getIndexes());
        IndexDef[] matchedNew = new IndexDef[oldIndexes.size()];
        boolean[] matchedBySemantic = new boolean[oldIndexes.size()];
        boolean[] usedNew = new boolean[newIndexes.size()];

        // 第一阶段：名称与语义签名都相同 → UNCHANGED。
        // 必须先做「名称 + 语义」匹配：SQL Server 的系统自动命名（PK__表__哈希）存在
        // 「同一个名字在两个库里被不同列复用」的情况，若先盲目按名称配对，会把语义
        // 正确的对象错配给别的列，导致语义匹配阶段无对象可配、凭空产生 ADDED/REMOVED。
        Map<String, Integer> newPositionByNameAndSemantic = new HashMap<>();
        for (int i = 0; i < newIndexes.size(); i++) {
            if (trimToNull(newIndexes.get(i).getName()) != null) {
                newPositionByNameAndSemantic.putIfAbsent(
                        indexKey(newIndexes.get(i)) + '\u0000' + indexSemanticKey(newIndexes.get(i)), i);
            }
        }
        for (int i = 0; i < oldIndexes.size(); i++) {
            if (trimToNull(oldIndexes.get(i).getName()) == null) {
                continue;
            }
            Integer position = newPositionByNameAndSemantic.get(
                    indexKey(oldIndexes.get(i)) + '\u0000' + indexSemanticKey(oldIndexes.get(i)));
            if (position == null || usedNew[position]) {
                continue;
            }
            usedNew[position] = true;
            matchedNew[i] = newIndexes.get(position);
            matchedBySemantic[i] = true;
        }

        // 第二阶段：只按语义签名匹配（名字不同、定义一致）。
        // 两个库由数据库系统自动命名的索引（如 PK__表__哈希）名字通常不同，但定义完全一致；
        // 这一类应视为 UNCHANGED，而不是一对 ADDED/REMOVED。
        Map<String, List<Integer>> newPositionsBySemantic = new HashMap<>();
        for (int i = 0; i < newIndexes.size(); i++) {
            if (!usedNew[i]) {
                newPositionsBySemantic
                        .computeIfAbsent(indexSemanticKey(newIndexes.get(i)), key -> new ArrayList<>())
                        .add(i);
            }
        }
        Map<String, Integer> semanticCursor = new HashMap<>();
        for (int i = 0; i < oldIndexes.size(); i++) {
            if (matchedNew[i] != null) {
                continue;
            }
            String semanticKey = indexSemanticKey(oldIndexes.get(i));
            List<Integer> positions = newPositionsBySemantic.get(semanticKey);
            if (positions == null) {
                continue;
            }
            int cursor = semanticCursor.getOrDefault(semanticKey, 0);
            if (cursor >= positions.size()) {
                continue;
            }
            int position = positions.get(cursor);
            semanticCursor.put(semanticKey, cursor + 1);
            usedNew[position] = true;
            matchedNew[i] = newIndexes.get(position);
            matchedBySemantic[i] = true;
        }

        // 第三阶段：剩余对象按名称配对（同名但定义不同 → MODIFIED），保证真实修改不丢失。
        Map<String, Integer> newPositionByName = new HashMap<>();
        for (int i = 0; i < newIndexes.size(); i++) {
            if (!usedNew[i] && trimToNull(newIndexes.get(i).getName()) != null) {
                newPositionByName.putIfAbsent(indexKey(newIndexes.get(i)), i);
            }
        }
        for (int i = 0; i < oldIndexes.size(); i++) {
            if (matchedNew[i] != null || trimToNull(oldIndexes.get(i).getName()) == null) {
                continue;
            }
            Integer position = newPositionByName.get(indexKey(oldIndexes.get(i)));
            if (position == null || usedNew[position]) {
                continue;
            }
            usedNew[position] = true;
            matchedNew[i] = newIndexes.get(position);
        }

        // 输出：先按旧库顺序（UNCHANGED / MODIFIED / REMOVED），再补新增
        List<IndexDiff> result = new ArrayList<>();
        for (int i = 0; i < oldIndexes.size(); i++) {
            IndexDef oldIndex = oldIndexes.get(i);
            IndexDef newIndex = matchedNew[i];
            if (newIndex == null) {
                result.add(IndexDiff.builder()
                        .name(indexName(oldIndex, ""))
                        .change(ChangeType.REMOVED)
                        .oldIndex(oldIndex)
                        .newIndex(null)
                        .fieldChanges(new ArrayList<>())
                        .selected(true)
                        .build());
                continue;
            }
            // 语义匹配（仅名称不同）不产生字段变化，避免脚本里出现无意义的 DROP/ADD
            List<FieldChange> fieldChanges = matchedBySemantic[i]
                    ? new ArrayList<>()
                    : compareIndexFields(oldIndex, newIndex);
            ChangeType change = fieldChanges.isEmpty() ? ChangeType.UNCHANGED : ChangeType.MODIFIED;
            result.add(IndexDiff.builder()
                    .name(indexName(newIndex, indexName(oldIndex, "")))
                    .change(change)
                    .oldIndex(oldIndex)
                    .newIndex(newIndex)
                    .fieldChanges(fieldChanges)
                    .selected(change.isChange())
                    .build());
        }
        for (int i = 0; i < newIndexes.size(); i++) {
            if (!usedNew[i]) {
                result.add(IndexDiff.builder()
                        .name(indexName(newIndexes.get(i), ""))
                        .change(ChangeType.ADDED)
                        .oldIndex(null)
                        .newIndex(newIndexes.get(i))
                        .fieldChanges(new ArrayList<>())
                        .selected(true)
                        .build());
            }
        }
        return result;
    }

    private List<FieldChange> compareIndexFields(IndexDef oldIndex, IndexDef newIndex) {
        List<FieldChange> changes = new ArrayList<>();
        if (oldIndex.isUnique() != newIndex.isUnique()) {
            changes.add(FieldChange.of("unique", "唯一",
                    boolText(oldIndex.isUnique()), boolText(newIndex.isUnique()), false));
        }
        if (oldIndex.isPrimary() != newIndex.isPrimary()) {
            // 主键被降级等价于删除主键
            changes.add(FieldChange.of("primary", "主键",
                    boolText(oldIndex.isPrimary()), boolText(newIndex.isPrimary()),
                    oldIndex.isPrimary() && !newIndex.isPrimary()));
        }
        if (oldIndex.isClustered() != newIndex.isClustered()) {
            changes.add(FieldChange.of("clustered", "聚集",
                    boolText(oldIndex.isClustered()), boolText(newIndex.isClustered()), false));
        }
        if (!eqCI(oldIndex.getMethod(), newIndex.getMethod())) {
            changes.add(FieldChange.of("method", "索引方法",
                    trimToNull(oldIndex.getMethod()), trimToNull(newIndex.getMethod()), false));
        }
        String oldColumns = indexColumnsText(oldIndex);
        String newColumns = indexColumnsText(newIndex);
        if (!eqCI(oldColumns, newColumns)) {
            changes.add(FieldChange.of("columns", "索引列", oldColumns, newColumns,
                    oldIndex.isPrimary()));
        }
        if (!eqText(oldIndex.getFilter(), newIndex.getFilter())) {
            changes.add(FieldChange.of("filter", "过滤条件",
                    trimToNull(oldIndex.getFilter()), trimToNull(newIndex.getFilter()), false));
        }
        return changes;
    }

    // ------------------------------------------------------------------ 约束比对

    private List<ConstraintDiff> compareConstraints(TableDef oldTable, TableDef newTable) {
        List<ConstraintDef> oldConstraints = safe(oldTable.getConstraints());
        List<ConstraintDef> newConstraints = safe(newTable.getConstraints());
        ConstraintDef[] matchedNew = new ConstraintDef[oldConstraints.size()];
        boolean[] matchedBySemantic = new boolean[oldConstraints.size()];
        boolean[] usedNew = new boolean[newConstraints.size()];

        // 第一阶段：名称与语义签名都相同 → UNCHANGED。先做这一步可避免系统自动命名的
        // 约束名在两库间「被不同列复用」时错配（详见 compareIndexes 的说明）。
        Map<String, Integer> newPositionByNameAndSemantic = new HashMap<>();
        for (int i = 0; i < newConstraints.size(); i++) {
            if (trimToNull(newConstraints.get(i).getName()) != null) {
                newPositionByNameAndSemantic.putIfAbsent(
                        constraintKey(newConstraints.get(i)) + '\u0000' + constraintSemanticKey(newConstraints.get(i)), i);
            }
        }
        for (int i = 0; i < oldConstraints.size(); i++) {
            if (trimToNull(oldConstraints.get(i).getName()) == null) {
                continue;
            }
            Integer position = newPositionByNameAndSemantic.get(
                    constraintKey(oldConstraints.get(i)) + '\u0000' + constraintSemanticKey(oldConstraints.get(i)));
            if (position == null || usedNew[position]) {
                continue;
            }
            usedNew[position] = true;
            matchedNew[i] = newConstraints.get(position);
            matchedBySemantic[i] = true;
        }

        // 第二阶段：只按语义签名匹配。SQL Server 的 PK / DEFAULT 约束常常是系统自动命名
        // （如 PK__TABLE__HASH、DF__TABLE__COL__HASH），两库名字不同但定义一致，
        // 应视为 UNCHANGED，避免产生大量虚假的 ADDED/REMOVED 与 breaking。
        Map<String, List<Integer>> newPositionsBySemantic = new HashMap<>();
        for (int i = 0; i < newConstraints.size(); i++) {
            if (!usedNew[i]) {
                newPositionsBySemantic
                        .computeIfAbsent(constraintSemanticKey(newConstraints.get(i)), key -> new ArrayList<>())
                        .add(i);
            }
        }
        Map<String, Integer> semanticCursor = new HashMap<>();
        for (int i = 0; i < oldConstraints.size(); i++) {
            if (matchedNew[i] != null) {
                continue;
            }
            String semanticKey = constraintSemanticKey(oldConstraints.get(i));
            List<Integer> positions = newPositionsBySemantic.get(semanticKey);
            if (positions == null) {
                continue;
            }
            int cursor = semanticCursor.getOrDefault(semanticKey, 0);
            if (cursor >= positions.size()) {
                continue;
            }
            int position = positions.get(cursor);
            semanticCursor.put(semanticKey, cursor + 1);
            usedNew[position] = true;
            matchedNew[i] = newConstraints.get(position);
            matchedBySemantic[i] = true;
        }

        // 第三阶段：剩余对象按名称配对（同名但定义不同 → MODIFIED），保证真实修改不丢失。
        Map<String, Integer> newPositionByName = new HashMap<>();
        for (int i = 0; i < newConstraints.size(); i++) {
            if (!usedNew[i] && trimToNull(newConstraints.get(i).getName()) != null) {
                newPositionByName.putIfAbsent(constraintKey(newConstraints.get(i)), i);
            }
        }
        for (int i = 0; i < oldConstraints.size(); i++) {
            if (matchedNew[i] != null || trimToNull(oldConstraints.get(i).getName()) == null) {
                continue;
            }
            Integer position = newPositionByName.get(constraintKey(oldConstraints.get(i)));
            if (position == null || usedNew[position]) {
                continue;
            }
            usedNew[position] = true;
            matchedNew[i] = newConstraints.get(position);
        }

        // 输出：先按旧库顺序（UNCHANGED / MODIFIED / REMOVED），再补新增
        List<ConstraintDiff> result = new ArrayList<>();
        for (int i = 0; i < oldConstraints.size(); i++) {
            ConstraintDef oldConstraint = oldConstraints.get(i);
            ConstraintDef newConstraint = matchedNew[i];
            if (newConstraint == null) {
                result.add(ConstraintDiff.builder()
                        .name(constraintName(oldConstraint, ""))
                        .type(oldConstraint.getType())
                        .change(ChangeType.REMOVED)
                        .oldConstraint(oldConstraint)
                        .newConstraint(null)
                        .fieldChanges(new ArrayList<>())
                        .selected(true)
                        .build());
                continue;
            }
            // 语义匹配（仅名称不同）不产生字段变化
            List<FieldChange> fieldChanges = matchedBySemantic[i]
                    ? new ArrayList<>()
                    : compareConstraintFields(oldConstraint, newConstraint);
            ChangeType change = fieldChanges.isEmpty() ? ChangeType.UNCHANGED : ChangeType.MODIFIED;
            result.add(ConstraintDiff.builder()
                    .name(constraintName(newConstraint, constraintName(oldConstraint, "")))
                    .type(preferType(newConstraint.getType(), oldConstraint.getType()))
                    .change(change)
                    .oldConstraint(oldConstraint)
                    .newConstraint(newConstraint)
                    .fieldChanges(fieldChanges)
                    .selected(change.isChange())
                    .build());
        }
        for (int i = 0; i < newConstraints.size(); i++) {
            if (!usedNew[i]) {
                ConstraintDef newConstraint = newConstraints.get(i);
                result.add(ConstraintDiff.builder()
                        .name(constraintName(newConstraint, ""))
                        .type(newConstraint.getType())
                        .change(ChangeType.ADDED)
                        .oldConstraint(null)
                        .newConstraint(newConstraint)
                        .fieldChanges(new ArrayList<>())
                        .selected(true)
                        .build());
            }
        }
        return result;
    }

    private List<FieldChange> compareConstraintFields(ConstraintDef oldConstraint, ConstraintDef newConstraint) {
        List<FieldChange> changes = new ArrayList<>();
        if (oldConstraint.getType() != newConstraint.getType()) {
            changes.add(FieldChange.of("type", "约束类型",
                    enumText(oldConstraint.getType()), enumText(newConstraint.getType()), false));
        }
        String oldColumns = joinColumns(oldConstraint.getColumns());
        String newColumns = joinColumns(newConstraint.getColumns());
        if (!eqCI(oldColumns, newColumns)) {
            changes.add(FieldChange.of("columns", "约束列", oldColumns, newColumns, false));
        }
        if (!eqCI(oldConstraint.getRefSchema(), newConstraint.getRefSchema())) {
            changes.add(FieldChange.of("refSchema", "引用模式",
                    trimToNull(oldConstraint.getRefSchema()), trimToNull(newConstraint.getRefSchema()), false));
        }
        if (!eqCI(oldConstraint.getRefTable(), newConstraint.getRefTable())) {
            changes.add(FieldChange.of("refTable", "引用表",
                    trimToNull(oldConstraint.getRefTable()), trimToNull(newConstraint.getRefTable()), false));
        }
        if (!eqCI(joinColumns(oldConstraint.getRefColumns()), joinColumns(newConstraint.getRefColumns()))) {
            changes.add(FieldChange.of("refColumns", "引用列",
                    joinColumns(oldConstraint.getRefColumns()), joinColumns(newConstraint.getRefColumns()), false));
        }
        if (!eqText(oldConstraint.getOnDelete(), newConstraint.getOnDelete())) {
            changes.add(FieldChange.of("onDelete", "删除规则",
                    trimToNull(oldConstraint.getOnDelete()), trimToNull(newConstraint.getOnDelete()), false));
        }
        if (!eqText(oldConstraint.getOnUpdate(), newConstraint.getOnUpdate())) {
            changes.add(FieldChange.of("onUpdate", "更新规则",
                    trimToNull(oldConstraint.getOnUpdate()), trimToNull(newConstraint.getOnUpdate()), false));
        }
        if (!eqText(oldConstraint.getExpression(), newConstraint.getExpression())) {
            changes.add(FieldChange.of("expression", "约束表达式",
                    trimToNull(oldConstraint.getExpression()), trimToNull(newConstraint.getExpression()), false));
        }
        return changes;
    }

    // ------------------------------------------------------------- 汇总与 breaking

    private void addItemCounts(DiffSummary summary, TableDiff tableDiff) {
        for (ColumnDiff column : tableDiff.getColumns()) {
            switch (column.getChange()) {
                case ADDED -> summary.setColumnsAdded(summary.getColumnsAdded() + 1);
                case REMOVED -> summary.setColumnsRemoved(summary.getColumnsRemoved() + 1);
                case MODIFIED -> summary.setColumnsModified(summary.getColumnsModified() + 1);
                default -> {
                    // UNCHANGED 不计数
                }
            }
        }
        for (IndexDiff index : tableDiff.getIndexes()) {
            switch (index.getChange()) {
                case ADDED -> summary.setIndexesAdded(summary.getIndexesAdded() + 1);
                case REMOVED -> summary.setIndexesRemoved(summary.getIndexesRemoved() + 1);
                case MODIFIED -> summary.setIndexesModified(summary.getIndexesModified() + 1);
                default -> {
                    // UNCHANGED 不计数
                }
            }
        }
        for (ConstraintDiff constraint : tableDiff.getConstraints()) {
            switch (constraint.getChange()) {
                case ADDED -> summary.setConstraintsAdded(summary.getConstraintsAdded() + 1);
                case REMOVED -> summary.setConstraintsRemoved(summary.getConstraintsRemoved() + 1);
                case MODIFIED -> summary.setConstraintsModified(summary.getConstraintsModified() + 1);
                default -> {
                    // UNCHANGED 不计数
                }
            }
        }
    }

    /**
     * 统计一个对象的破坏性变更数量：字段级 breaking 标记，加上删除主键索引 / 删除主键外键约束，
     * 以及整表删除（会丢数据）。
     */
    private int countBreaking(TableDiff tableDiff) {
        if (tableDiff.getChange() == ChangeType.REMOVED) {
            return 1;
        }
        if (tableDiff.getChange() != ChangeType.MODIFIED) {
            return 0;
        }
        int count = 0;
        for (FieldChange change : tableDiff.getTableChanges()) {
            if (change.isBreaking()) {
                count++;
            }
        }
        for (ColumnDiff column : tableDiff.getColumns()) {
            for (FieldChange change : column.getFieldChanges()) {
                if (change.isBreaking()) {
                    count++;
                }
            }
        }
        for (IndexDiff index : tableDiff.getIndexes()) {
            if (index.getChange() == ChangeType.REMOVED && index.getOldIndex() != null
                    && index.getOldIndex().isPrimary()) {
                count++;
            }
        }
        for (ConstraintDiff constraint : tableDiff.getConstraints()) {
            if (constraint.getChange() == ChangeType.REMOVED && isKeyConstraint(constraint.getType())) {
                count++;
            }
        }
        return count;
    }

    private static boolean isKeyConstraint(ConstraintType type) {
        return type == ConstraintType.PRIMARY_KEY || type == ConstraintType.FOREIGN_KEY;
    }

    // -------------------------------------------------------------------- 小工具

    private static Map<String, TableDef> indexTables(List<TableDef> tables) {
        Map<String, TableDef> map = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (TableDef table : safe(tables)) {
            if (table == null || table.getName() == null) {
                continue;
            }
            map.putIfAbsent(tableKey(table), table);
        }
        return map;
    }

    private static String tableKey(TableDef table) {
        String schema = table.getSchema() == null ? "" : table.getSchema();
        return schema.isBlank() ? table.getName() : schema + "." + table.getName();
    }

    private static String schemaOf(TableDef first, TableDef second) {
        String schema = first != null ? trimToNull(first.getSchema()) : null;
        if (schema == null && second != null) {
            schema = trimToNull(second.getSchema());
        }
        return schema == null ? "" : schema;
    }

    private static String nameOf(TableDef first, TableDef second) {
        String name = first != null ? trimToNull(first.getName()) : null;
        if (name == null && second != null) {
            name = trimToNull(second.getName());
        }
        return name == null ? "" : name;
    }

    private static String columnKey(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }

    private static String indexKey(IndexDef index) {
        String name = index.getName();
        return name == null || name.isBlank() ? "#" + index.signature() : name.toLowerCase(Locale.ROOT);
    }

    private static String constraintKey(ConstraintDef constraint) {
        String name = constraint.getName();
        return name == null || name.isBlank()
                ? "#" + constraint.signature()
                : name.toLowerCase(Locale.ROOT);
    }

    private static String indexName(IndexDef index, String fallback) {
        String name = trimToNull(index.getName());
        if (name != null) {
            return name;
        }
        return fallback == null || fallback.isBlank() ? index.signature() : fallback;
    }

    /**
     * 索引语义签名：忽略索引名称，只保留会影响语义的定义字段。
     *
     * <p>用于跨库匹配由数据库系统自动命名的索引：SQL Server 的主键索引名称形如
     * {@code PK__表名__哈希}，两库哈希不同但语义相同。</p>
     */
    private static String indexSemanticKey(IndexDef index) {
        StringBuilder builder = new StringBuilder(128);
        builder.append(index.isUnique() ? '1' : '0').append('|')
                .append(index.isPrimary() ? '1' : '0').append('|')
                .append(index.isClustered() ? '1' : '0').append('|')
                .append(normalizeSemanticText(index.getMethod())).append('|')
                .append(indexColumnsSemanticKey(index)).append('|')
                .append(normalizeSemanticText(index.getFilter()));
        return builder.toString();
    }

    private static String indexColumnsSemanticKey(IndexDef index) {
        if (index.getColumns() == null || index.getColumns().isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (IndexColumn column : index.getColumns()) {
            if (column == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(normalizeSemanticText(column.getName())).append(':')
                    .append(column.isDescending() ? '1' : '0').append(':')
                    .append(column.getPrefixLength() == null ? "-" : column.getPrefixLength()).append(':')
                    .append(column.isIncluded() ? '1' : '0');
        }
        return builder.toString();
    }

    /**
     * 约束语义签名：忽略约束名称，只保留子句定义。
     *
     * <p>用于跨库匹配系统自动命名的 PK / DEFAULT 约束（{@code PK__表名__哈希}、
     * {@code DF__表名__列名__哈希}），避免仅因名字不同产生 ADDED/REMOVED 噪音。</p>
     */
    private static String constraintSemanticKey(ConstraintDef constraint) {
        StringBuilder builder = new StringBuilder(160);
        builder.append(enumText(constraint.getType())).append('|')
                .append(normalizeSemanticText(joinColumns(constraint.getColumns()))).append('|')
                .append(normalizeSemanticText(constraint.getRefSchema())).append('|')
                .append(normalizeSemanticText(constraint.getRefTable())).append('|')
                .append(normalizeSemanticText(joinColumns(constraint.getRefColumns()))).append('|')
                .append(normalizeSemanticText(constraint.getOnDelete())).append('|')
                .append(normalizeSemanticText(constraint.getOnUpdate())).append('|')
                .append(normalizeSemanticText(constraint.getExpression()));
        return builder.toString();
    }

    /** 语义签名比较用的文本归一化：去首尾空白、转小写、压缩连续空白。 */
    private static String normalizeSemanticText(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return normalized;
    }

    private static String constraintName(ConstraintDef constraint, String fallback) {
        String name = trimToNull(constraint.getName());
        if (name != null) {
            return name;
        }
        return fallback == null || fallback.isBlank() ? constraint.signature() : fallback;
    }

    private static String indexColumnsText(IndexDef index) {
        if (index.getColumns() == null || index.getColumns().isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (IndexColumn column : index.getColumns()) {
            if (column == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(column.signature());
        }
        return builder.toString();
    }

    private static String joinColumns(List<String> columns) {
        if (columns == null || columns.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (String column : columns) {
            if (column == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(",");
            }
            builder.append(column.trim());
        }
        return builder.toString();
    }

    private static String definitionOf(TableDef table) {
        List<String> lines = table.getDefinition();
        if (lines == null || lines.isEmpty()) {
            return null;
        }
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append('\n');
            }
            builder.append(line);
        }
        return builder.length() == 0 ? null : builder.toString();
    }

    /**
     * 视图定义归一化：换行、缩进、空白与大小写通常只是两个库建视图时的格式差异，
     * 不构成语义变化；这里统一压缩为单空格并转小写后再比较，避免格式差异误报为变更。
     * 另外忽略 CREATE VIEW 头部「视图名」的写法差异（是否带架构前缀、是否用方括号/双引号），
     * 因为生成器重写视图时会把名字规范化，真正语义在列名列表与 AS 之后的查询体。
     */
    private static String normalizeDefinition(String definition) {
        String normalized = definition.replace("\r\n", "\n").replace('\r', '\n')
                .trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        // SQL Server 保存的视图定义有时带结尾分号，有时不带；仅这一点差异不构成语义变化。
        while (normalized.endsWith(";")) {
            normalized = normalized.substring(0, normalized.length() - 1).trim();
        }
        normalized = normalized.replaceFirst(
                "^(?:create|alter|create or alter|create or replace)\\s+view\\s+"
                        + "(?:\\[[^\\]]+\\]|\"[^\"]+\"|[\\w$#@]+)"
                        + "(?:\\s*\\.\\s*(?:\\[[^\\]]+\\]|\"[^\"]+\"|[\\w$#@]+))?\\s*",
                "create view ");
        return normalized;
    }

    /** 归一化后比较类型名（忽略大小写与空白差异）。 */
    private static boolean eqTypeName(String oldValue, String newValue) {
        return normalizeTypeName(oldValue).equals(normalizeTypeName(newValue));
    }

    /** rawType 比较：忽略大小写、空白以及括号两侧的空格。 */
    private static boolean eqRawType(String oldValue, String newValue) {
        return normalizeRawType(oldValue).equals(normalizeRawType(newValue));
    }

    private static String normalizeTypeName(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String normalizeRawType(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        normalized = normalized.replaceAll("\\s*\\(\\s*", "(").replaceAll("\\s*\\)", ")");
        normalized = normalized.replaceAll("\\s*,\\s*", ",");
        return normalized;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean eqText(String first, String second) {
        String a = trimToNull(first);
        String b = trimToNull(second);
        return Objects.equals(a, b);
    }

    private static boolean eqCI(String first, String second) {
        String a = trimToNull(first);
        String b = trimToNull(second);
        if (a == null || b == null) {
            return a == b;
        }
        return a.equalsIgnoreCase(b);
    }

    private static boolean eqDefaultValue(String first, String second) {
        return eqText(first, second);
    }

    private static boolean lengthShrinks(Integer oldLength, Integer newLength) {
        return oldLength != null && newLength != null && newLength < oldLength;
    }

    private static boolean numberShrinks(Integer oldValue, Integer newValue) {
        return oldValue != null && newValue != null && newValue < oldValue;
    }

    private static String boolText(boolean value) {
        return value ? "是" : "否";
    }

    private static String text(Integer value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String enumText(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static ConstraintType preferType(ConstraintType first, ConstraintType second) {
        return first != null ? first : second;
    }

    private static String prefer(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private static boolean hasItemChange(List<? extends Object> items) {
        for (Object item : items) {
            ChangeType change;
            if (item instanceof ColumnDiff columnDiff) {
                change = columnDiff.getChange();
            } else if (item instanceof IndexDiff indexDiff) {
                change = indexDiff.getChange();
            } else if (item instanceof ConstraintDiff constraintDiff) {
                change = constraintDiff.getChange();
            } else {
                continue;
            }
            if (change != null && change.isChange()) {
                return true;
            }
        }
        return false;
    }

    private static void mergeWarnings(List<String> target, String side, List<String> warnings) {
        if (warnings == null) {
            return;
        }
        for (String warning : warnings) {
            if (warning != null && !warning.isBlank()) {
                target.add(side + "：" + warning.trim());
            }
        }
    }

    private static <T> List<T> safe(List<T> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<T> filtered = new ArrayList<>(values.size());
        for (T value : values) {
            if (value != null) {
                filtered.add(value);
            }
        }
        return filtered;
    }

    private static String newId() {
        return ID_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    // ------------------------------------------------------------------ 类型族

    private static final Map<String, String> TYPE_FAMILY = new HashMap<>();

    static {
        family("INTEGER", "TINYINT", "SMALLINT", "MEDIUMINT", "INT", "INTEGER", "BIGINT",
                "INT2", "INT4", "INT8", "SERIAL", "BIGSERIAL", "SMALLSERIAL", "NUMBER");
        family("DECIMAL", "DECIMAL", "NUMERIC", "DEC", "MONEY", "SMALLMONEY", "NUMBER");
        family("FLOAT", "FLOAT", "REAL", "DOUBLE", "DOUBLE PRECISION", "BINARY_FLOAT", "BINARY_DOUBLE");
        family("STRING", "CHAR", "CHARACTER", "CHARACTER VARYING", "VARCHAR", "VARCHAR2", "NVARCHAR",
                "NVARCHAR2", "NCHAR", "NATIONAL CHAR", "NATIONAL CHARACTER", "NATIONAL CHARACTER VARYING",
                "TEXT", "NTEXT", "TINYTEXT", "MEDIUMTEXT", "LONGTEXT", "CLOB", "NCLOB", "LONG",
                "BPCHAR", "ENUM", "SET", "CHARACTER LARGE OBJECT", "NATIONAL CHARACTER LARGE OBJECT");
        family("BINARY", "BINARY", "VARBINARY", "BINARY VARYING", "IMAGE", "BLOB", "TINYBLOB",
                "MEDIUMBLOB", "LONGBLOB", "BYTEA", "RAW", "LONG RAW", "BINARY LARGE OBJECT");
        family("DATETIME", "DATETIME", "DATETIME2", "SMALLDATETIME", "DATE", "TIME", "TIMESTAMP",
                "TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITHOUT TIME ZONE",
                "DATETIMEOFFSET", "YEAR", "INTERVAL");
        family("BOOLEAN", "BOOLEAN", "BOOL", "BIT");
        family("JSON", "JSON", "JSONB");
        family("XML", "XML");
        family("UUID", "UUID", "UNIQUEIDENTIFIER");
    }

    private static void family(String family, String... types) {
        for (String type : types) {
            TYPE_FAMILY.put(type, family);
        }
    }

    /** 判断两个类型是否属于同一类型族；类型未知时按自身比较（即视为同一族）。 */
    private static boolean sameTypeFamily(String oldType, String newType) {
        String oldNormalized = normalizeTypeName(oldType);
        String newNormalized = normalizeTypeName(newType);
        if (oldNormalized.isEmpty() || newNormalized.isEmpty()) {
            return true;
        }
        String oldFamily = TYPE_FAMILY.getOrDefault(oldNormalized, oldNormalized);
        String newFamily = TYPE_FAMILY.getOrDefault(newNormalized, newNormalized);
        return oldFamily.equals(newFamily);
    }
}
