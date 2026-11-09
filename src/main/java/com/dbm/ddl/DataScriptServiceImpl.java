package com.dbm.ddl;

import com.dbm.config.DbMergeProperties;
import com.dbm.diff.DataRowStore;
import com.dbm.diff.MatchKeyResolver;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.ConflictDecision;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.UniqueKeyConflict;
import com.dbm.jdbc.DbDialect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 数据同步脚本生成服务实现。
 *
 * <p>数据方向约定（重要）：旧库代表期望状态，新库代表当前状态，脚本在新库执行。
 * <ul>
 *     <li>INSERT：行只在新库缺失，取 {@link RowDiff#getOldRow()}（旧库期望值）；</li>
 *     <li>UPDATE：SET 子句取 {@link ColumnValueChange#getNewValue()}（旧库期望值），
 *         WHERE 用主键/唯一键；</li>
 *     <li>DELETE：仅在 includeDeletes=true 时生成，WHERE 用键（新库多出的行）。</li>
 * </ul>
 *
 * <p>脚本按“一行一条语句”生成，避免多行 VALUES 在不同方言/超长行上的兼容性问题；
 * 所有值经 {@link SqlValueRenderer} 转义，二进制、日期时间、NULL、中文均做安全处理。</p>
 */
@Service
public class DataScriptServiceImpl implements DataScriptService {

    /** 从数据行存储分页读取一次的行数。 */
    private static final int READ_PAGE_SIZE = 500;

    private final DbMergeProperties properties;
    private final ObjectProvider<DataRowStore> dataRowStoreProvider;

    public DataScriptServiceImpl(DbMergeProperties properties,
                                 ObjectProvider<DataRowStore> dataRowStoreProvider) {
        this.properties = properties;
        this.dataRowStoreProvider = dataRowStoreProvider;
    }

    @Override
    public SqlScript buildScript(DataDiff diff, DataSelection selection, DbType targetDialect,
                                 String targetDatabase, String sourceDatabase) {
        return buildScript(diff, selection, targetDialect, targetDatabase, sourceDatabase, List.of());
    }

    @Override
    public SqlScript buildScript(DataDiff diff, DataSelection selection, DbType targetDialect,
                                 String targetDatabase, String sourceDatabase,
                                 List<ConflictDecision> conflictDecisions) {
        if (diff == null) {
            throw new IllegalArgumentException("数据差异不能为空，请先执行数据比对");
        }
        if (targetDialect == null) {
            throw new IllegalArgumentException("目标数据库类型不能为空");
        }
        DataSelection effective = selection == null ? new DataSelection() : selection;

        List<SqlStatement> statements = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int maxStatements = properties.getMaxStatementsPerScript();
        List<ConflictDecision> decisions = conflictDecisions == null ? List.of() : conflictDecisions;

        DataRowStore store = dataRowStoreProvider == null ? null : dataRowStoreProvider.getIfAvailable();
        if (store == null && diff.hasChanges()) {
            warnings.add("当前未启用数据行存储，脚本仅使用预览行生成，可能不完整");
        }

        for (TableDataDiff table : safe(diff.getTables())) {
            if (!table.isSelected() || !table.hasDiff() || table.isIgnored()
                    || !effective.tableSelected(table.key())) {
                continue;
            }
            String section = sectionOf(table);
            if (table.getError() != null && !table.getError().isBlank()) {
                warnings.add("表 " + table.displayName() + " 数据比对失败，已跳过：" + table.getError());
                continue;
            }
            int tableRows = 0;
            int tableLimit = effective.getMaxRowsPerTable();

            // INSERT：新库缺失的行，取旧库期望值；已裁决的唯一键冲突行改写为 UPDATE / 重映射
            if (effective.isIncludeInserts() && table.getInserted() != 0) {
                List<RowDiff> rows = readRows(diff, table, store, RowChangeType.INSERT, warnings);
                int undecided = 0;
                for (RowDiff row : rows) {
                    if (tableLimit > 0 && tableRows >= tableLimit) {
                        warnings.add("表 " + table.displayName() + " 差异行超过 maxRowsPerTable="
                                + tableLimit + "，已截断");
                        break;
                    }
                    if (maxStatements > 0 && statements.size() >= maxStatements) {
                        warnings.add("数据脚本语句数达到上限 " + maxStatements + "，后续差异已截断");
                        break;
                    }
                    ConflictRoute route = conflictRoute(table, row, decisions);
                    if (route != null && route.decision() == null) {
                        undecided++;
                        continue;
                    }
                    if (route != null) {
                        List<SqlStatement> rewritten = conflictStatements(targetDialect, table, row, route, warnings);
                        if (rewritten.isEmpty()) {
                            continue;
                        }
                        for (SqlStatement statement : rewritten) {
                            statement.setSection(section);
                            statements.add(statement);
                        }
                        tableRows++;
                        continue;
                    }
                    SqlStatement statement = insertStatement(targetDialect, table, row, warnings);
                    if (statement != null) {
                        statement.setSection(section);
                        statements.add(statement);
                        tableRows++;
                    }
                }
                if (undecided > 0) {
                    warnings.add("表 " + table.displayName() + " 有 " + undecided
                            + " 行唯一键冲突尚未裁决，已跳过对应 INSERT；请先在「冲突裁决」里处理");
                }
            }
            // UPDATE：值不同的行，SET 用新值（旧库期望值）
            if (effective.isIncludeUpdates() && table.getUpdated() != 0) {
                if (!table.isHasKey()) {
                    warnings.add("表 " + table.displayName() + " 没有主键/唯一键，无法安全生成 UPDATE，已跳过");
                } else {
                    List<RowDiff> rows = readRows(diff, table, store, RowChangeType.UPDATE, warnings);
                    for (RowDiff row : rows) {
                        if (tableLimit > 0 && tableRows >= tableLimit) {
                            warnings.add("表 " + table.displayName() + " 差异行超过 maxRowsPerTable="
                                    + tableLimit + "，已截断");
                            break;
                        }
                        if (maxStatements > 0 && statements.size() >= maxStatements) {
                            warnings.add("数据脚本语句数达到上限 " + maxStatements + "，后续差异已截断");
                            break;
                        }
                        SqlStatement statement = updateStatement(targetDialect, table, row, warnings);
                        if (statement != null) {
                            statement.setSection(section);
                            statements.add(statement);
                            tableRows++;
                        }
                    }
                }
            }
            // DELETE：仅当允许删除时生成，WHERE 用键
            if (effective.isIncludeDeletes() && table.getDeleted() != 0) {
                if (!table.isHasKey()) {
                    warnings.add("表 " + table.displayName() + " 没有主键/唯一键，无法安全生成 DELETE，已跳过");
                } else {
                    List<RowDiff> rows = readRows(diff, table, store, RowChangeType.DELETE, warnings);
                    for (RowDiff row : rows) {
                        if (tableLimit > 0 && tableRows >= tableLimit) {
                            warnings.add("表 " + table.displayName() + " 差异行超过 maxRowsPerTable="
                                    + tableLimit + "，已截断");
                            break;
                        }
                        if (maxStatements > 0 && statements.size() >= maxStatements) {
                            warnings.add("数据脚本语句数达到上限 " + maxStatements + "，后续差异已截断");
                            break;
                        }
                        SqlStatement statement = deleteStatement(targetDialect, table, row, warnings);
                        if (statement != null) {
                            statement.setSection(section);
                            statements.add(statement);
                            tableRows++;
                        }
                    }
                }
            }
        }
        if (!effective.isIncludeDeletes() && diff.getTotalDeleted() > 0) {
            warnings.add("新库存在 " + diff.getTotalDeleted() + " 行旧库没有的数据，当前未启用“允许删除”，未生成 DELETE 语句");
        }
        if (effective.isSingleTransaction() && !statements.isEmpty()) {
            statements.add(0, transactionStatement(targetDialect, true));
            statements.add(transactionStatement(targetDialect, false));
            warnings.add("已按「整库单事务」模式生成：全部数据语句包在 " + beginTransactionText(targetDialect)
                    + " … COMMIT 之间，任一句失败请整体 ROLLBACK 后再排查");
        }

        return SqlScript.builder()
                .id("dt" + UUID.randomUUID().toString().replace("-", "").substring(0, 16))
                .kind(SqlScript.Kind.DATA)
                .dialect(toDialect(targetDialect))
                .title("数据同步脚本 - " + safeName(sourceDatabase) + " → " + safeName(targetDatabase))
                .createdAt(Instant.now())
                .targetDatabase(targetDatabase)
                .sourceDatabase(sourceDatabase)
                .generatedBy("DBMerge 1.0.0")
                .statements(statements)
                .warnings(warnings)
                .build();
    }

    // ---------------------------------------------------------------- 语句生成

    private SqlStatement insertStatement(DbType dialect, TableDataDiff table, RowDiff row, List<String> warnings) {
        return insertStatement(dialect, table, row, warnings, false);
    }

    /**
     * @param includeIdentityPrimaryKey 主键重映射（REMAP_PK）在 IDENTITY_INSERT ON 下必须显式写回基准库主键，
     *                                  此时不能排除主键列；普通 INSERT 由目标库生成主键，应排除。
     */
    private SqlStatement insertStatement(DbType dialect, TableDataDiff table, RowDiff row, List<String> warnings,
                                         boolean includeIdentityPrimaryKey) {
        Map<String, String> values = row.getOldRow();
        if (values == null || values.isEmpty()) {
            warnings.add("表 " + table.displayName() + " 存在缺少行值的插入差异，已跳过");
            return null;
        }
        // IDENTITY 主键由目标库生成：INSERT 列清单必须排除主键列
        List<String> generatedColumns = table.isIdentityPk() && !includeIdentityPrimaryKey
                ? safe(table.getPrimaryKeyColumns()) : List.of();
        List<String> columns = new ArrayList<>();
        List<String> literals = new ArrayList<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (containsIgnoreCase(generatedColumns, entry.getKey())) {
                continue;
            }
            String literal;
            try {
                literal = SqlValueRenderer.render(dialect, entry.getValue());
            } catch (RuntimeException ex) {
                warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay()
                        + " 的列 " + entry.getKey() + " 无法安全转义，已跳过该行：" + ex.getMessage());
                return null;
            }
            columns.add(entry.getKey());
            literals.add(literal);
        }
        if (columns.isEmpty()) {
            warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay()
                    + " 只有 IDENTITY 主键列，没有可写入的列，已跳过");
            return null;
        }
        String sql = "INSERT INTO " + DbDialect.qualify(dialect, table.getSchema(), table.getName())
                + " (" + DdlSupport.quotedColumns(dialect, columns, true) + ")"
                + " VALUES (" + String.join(", ", literals) + ")";
        return SqlStatement.builder()
                .schema(table.getSchema())
                .table(table.getName())
                .kind(SqlStatement.Kind.INSERT)
                .risk(SqlStatement.Risk.LOW)
                .description("插入行：" + row.keyDisplay())
                .sql(sql)
                .enabled(true)
                .build();
    }

    // ------------------------------------------------- 唯一键冲突裁决改写（#9）

    /** 一行 INSERT 命中唯一键冲突：携带命中的索引与（可能为空的）裁决。 */
    private record ConflictRoute(UniqueKeyConflict conflict, ConflictDecision decision) {
    }

    /**
     * 判断该插入行是否落在某个唯一键冲突分组内；命中后按「单键裁决 → 整组裁决」顺序找裁决，
     * 都没有则返回 decision=null（表示冲突未裁决）。
     */
    private ConflictRoute conflictRoute(TableDataDiff table, RowDiff row,
                                        List<ConflictDecision> decisions) {
        List<UniqueKeyConflict> conflicts = table.getConflicts();
        if (conflicts == null || conflicts.isEmpty() || decisions.isEmpty()) {
            return null;
        }
        Map<String, String> values = row.getOldRow();
        if (values == null || values.isEmpty()) {
            return null;
        }
        Map<String, List<ConflictDecision>> byTableIndex = new LinkedHashMap<>();
        for (ConflictDecision decision : decisions) {
            if (decision == null || decision.getTable() == null || decision.getIndexName() == null) {
                continue;
            }
            String key = decision.getTable().toLowerCase(Locale.ROOT) + "|"
                    + decision.getIndexName().toLowerCase(Locale.ROOT);
            byTableIndex.computeIfAbsent(key, ignored -> new ArrayList<>()).add(decision);
        }
        for (UniqueKeyConflict conflict : conflicts) {
            if (conflict == null || conflict.getColumns() == null || conflict.getColumns().isEmpty()) {
                continue;
            }
            String display = displayKey(values, conflict.getColumns());
            List<ConflictDecision> candidates = byTableIndex.get(
                    table.key().toLowerCase(Locale.ROOT) + "|" + conflict.getIndexName().toLowerCase(Locale.ROOT));
            ConflictDecision exact = null;
            ConflictDecision batch = null;
            if (candidates != null) {
                for (ConflictDecision candidate : candidates) {
                    if (ConflictDecision.KEY_ANY.equals(candidate.getKeyValue())) {
                        batch = candidate;
                    } else if (display.equals(candidate.getKeyValue())) {
                        exact = candidate;
                    }
                }
            }
            if (exact != null) {
                return new ConflictRoute(conflict, exact);
            }
            if (batch != null) {
                return new ConflictRoute(conflict, batch);
            }
            // 没有裁决时：只有检测到的冲突键值才跳过，其余行按普通 INSERT 生成
            if (conflict.getKeys() != null && conflict.getKeys().contains(display)) {
                return new ConflictRoute(conflict, null);
            }
        }
        return null;
    }

    private List<SqlStatement> conflictStatements(DbType dialect, TableDataDiff table, RowDiff row,
                                                  ConflictRoute route, List<String> warnings) {
        ConflictDecision decision = route.decision();
        if (ConflictDecision.MODE_UPDATE_BY_UK.equals(decision.getMode())) {
            SqlStatement statement = updateByUniqueKeyStatement(dialect, table, row, route.conflict(), warnings);
            return statement == null ? List.of() : List.of(statement);
        }
        if (ConflictDecision.MODE_REMAP_PK.equals(decision.getMode())) {
            return remapPrimaryKeyStatements(dialect, table, row, route.conflict(), warnings);
        }
        warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay()
                + " 的裁决模式 " + decision.getMode() + " 不受支持，已跳过");
        return List.of();
    }

    /** 按唯一索引把「本该插入」的行改成 UPDATE 目标库已有行（保留目标库主键）。 */
    private SqlStatement updateByUniqueKeyStatement(DbType dialect, TableDataDiff table, RowDiff row,
                                                    UniqueKeyConflict conflict, List<String> warnings) {
        Map<String, String> values = row.getOldRow();
        if (values == null || values.isEmpty()) {
            return null;
        }
        List<String> keyColumns = table.getKeyColumns() == null ? List.of() : table.getKeyColumns();
        // 业务键模式下主键只用于定位：IDENTITY 主键不能被 UPDATE 改写
        List<String> fixedColumns = new ArrayList<>(keyColumns);
        if (table.isIdentityPk()) {
            fixedColumns.addAll(safe(table.getPrimaryKeyColumns()));
        }
        List<String> sets = new ArrayList<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String column = entry.getKey();
            if (containsIgnoreCase(fixedColumns, column) || containsIgnoreCase(conflict.getColumns(), column)) {
                continue;
            }
            String literal;
            try {
                literal = SqlValueRenderer.render(dialect, entry.getValue());
            } catch (RuntimeException ex) {
                warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay() + " 的列 " + column
                        + " 无法安全转义，已跳过该行：" + ex.getMessage());
                return null;
            }
            sets.add(DbDialect.quote(dialect, column) + " = " + literal);
        }
        if (sets.isEmpty()) {
            warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay()
                    + " 除主键/唯一键外没有可更新列，唯一键裁决跳过该行");
            return null;
        }
        String where = uniqueKeyWhere(dialect, conflict.getColumns(), values, table, row, warnings,
                conflict.getFilter());
        if (where == null) {
            return null;
        }
        String sql = "UPDATE " + DbDialect.qualify(dialect, table.getSchema(), table.getName())
                + " SET " + String.join(", ", sets) + " WHERE " + where;
        return SqlStatement.builder()
                .schema(table.getSchema())
                .table(table.getName())
                .kind(SqlStatement.Kind.UPDATE)
                .risk(SqlStatement.Risk.MEDIUM)
                .description("唯一键裁决 · 按唯一索引更新已有行：" + displayKey(values, conflict.getColumns()))
                .sql(sql)
                .enabled(true)
                .build();
    }

    /**
     * REMAP_PK：先按唯一索引删除目标库旧行，再用基准库主键插入（SQL Server 需要 IDENTITY_INSERT）。
     * 目标表若没有子表外键才允许该模式（裁决服务已校验），脚本保持同样顺序执行。
     */
    private List<SqlStatement> remapPrimaryKeyStatements(DbType dialect, TableDataDiff table, RowDiff row,
                                                         UniqueKeyConflict conflict, List<String> warnings) {
        if (dialect != DbType.SQLSERVER) {
            warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay()
                    + " 的主键重映射目前仅支持 SQL Server，已跳过");
            return List.of();
        }
        Map<String, String> values = row.getOldRow();
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        String where = uniqueKeyWhere(dialect, conflict.getColumns(), values, table, row, warnings,
                conflict.getFilter());
        if (where == null) {
            return List.of();
        }
        String qualified = DbDialect.qualify(dialect, table.getSchema(), table.getName());
        List<SqlStatement> result = new ArrayList<>();
        result.add(SqlStatement.builder()
                .schema(table.getSchema())
                .table(table.getName())
                .kind(SqlStatement.Kind.DELETE)
                .risk(SqlStatement.Risk.HIGH)
                .description("唯一键裁决 · 主键重映射：删除目标库冲突旧行：" + displayKey(values, conflict.getColumns()))
                .sql("DELETE FROM " + qualified + " WHERE " + where)
                .enabled(true)
                .build());
        result.add(SqlStatement.builder()
                .schema(table.getSchema())
                .table(table.getName())
                .kind(SqlStatement.Kind.OTHER)
                .risk(SqlStatement.Risk.MEDIUM)
                .description("唯一键裁决 · 允许显式插入 IDENTITY 主键")
                .sql("SET IDENTITY_INSERT " + qualified + " ON")
                .enabled(true)
                .build());
        SqlStatement insert = insertStatement(dialect, table, row, warnings, true);
        if (insert != null) {
            insert.setDescription("唯一键裁决 · 主键重映射：按基准库主键插入：" + row.keyDisplay());
            result.add(insert);
        }
        result.add(SqlStatement.builder()
                .schema(table.getSchema())
                .table(table.getName())
                .kind(SqlStatement.Kind.OTHER)
                .risk(SqlStatement.Risk.LOW)
                .description("唯一键裁决 · 恢复 IDENTITY 插入开关")
                .sql("SET IDENTITY_INSERT " + qualified + " OFF")
                .enabled(true)
                .build());
        return result;
    }

    private String uniqueKeyWhere(DbType dialect, List<String> columns, Map<String, String> values,
                                  TableDataDiff table, RowDiff row, List<String> warnings, String filter) {
        List<String> conditions = new ArrayList<>();
        for (String column : columns) {
            String value = valueOf(values, column);
            try {
                conditions.add(DbDialect.quote(dialect, column) + " = "
                        + (value == null ? "NULL" : SqlValueRenderer.render(dialect, value)));
            } catch (RuntimeException ex) {
                warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay() + " 的唯一键列 " + column
                        + " 无法安全转义，已跳过该行：" + ex.getMessage());
                return null;
            }
        }
        String where = String.join(" AND ", conditions);
        if (filter == null || filter.isBlank()) {
            return where;
        }
        return where + " AND " + filter.trim();
    }

    private static String displayKey(Map<String, String> values, List<String> columns) {
        List<String> parts = new ArrayList<>();
        for (String column : columns) {
            String value = valueOf(values, column);
            parts.add(value == null ? "" : value);
        }
        return String.join(" | ", parts);
    }

    private static boolean containsIgnoreCase(List<String> values, String target) {
        if (values == null || target == null) {
            return false;
        }
        for (String value : values) {
            if (value != null && value.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private SqlStatement updateStatement(DbType dialect, TableDataDiff table, RowDiff row, List<String> warnings) {
        List<ColumnValueChange> changes = row.getChanges();
        if (changes == null || changes.isEmpty()) {
            return null;
        }
        List<String> sets = new ArrayList<>();
        for (ColumnValueChange change : changes) {
            if (change == null || change.getColumn() == null) {
                continue;
            }
            if (change.isTruncated()) {
                warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay() + " 的列 "
                        + change.getColumn() + " 值被截断，无法安全生成 UPDATE，已跳过该行");
                return null;
            }
            String literal;
            try {
                literal = SqlValueRenderer.render(dialect, change.getNewValue());
            } catch (RuntimeException ex) {
                warnings.add("表 " + table.displayName() + " 行 " + row.keyDisplay() + " 的列 "
                        + change.getColumn() + " 无法安全转义，已跳过该行：" + ex.getMessage());
                return null;
            }
            sets.add(DbDialect.quote(dialect, change.getColumn()) + " = " + literal);
        }
        if (sets.isEmpty()) {
            return null;
        }
        String where = whereClause(dialect, table, row, warnings);
        if (where == null) {
            return null;
        }
        String sql = "UPDATE " + DbDialect.qualify(dialect, table.getSchema(), table.getName())
                + " SET " + String.join(", ", sets) + " WHERE " + where;
        return SqlStatement.builder()
                .schema(table.getSchema())
                .table(table.getName())
                .kind(SqlStatement.Kind.UPDATE)
                .risk(SqlStatement.Risk.MEDIUM)
                .description("更新行：" + row.keyDisplay())
                .sql(sql)
                .enabled(true)
                .build();
    }

    private SqlStatement deleteStatement(DbType dialect, TableDataDiff table, RowDiff row, List<String> warnings) {
        String where = whereClause(dialect, table, row, warnings);
        if (where == null) {
            return null;
        }
        String sql = "DELETE FROM " + DbDialect.qualify(dialect, table.getSchema(), table.getName())
                + " WHERE " + where;
        return SqlStatement.builder()
                .schema(table.getSchema())
                .table(table.getName())
                .kind(SqlStatement.Kind.DELETE)
                .risk(SqlStatement.Risk.HIGH)
                .description("删除行：" + row.keyDisplay())
                .sql(sql)
                .enabled(true)
                .build();
    }

    /** 用目标库定位键（targetKey）构造 WHERE；没有 targetKey 的手工行回退到匹配键。 */
    private String whereClause(DbType dialect, TableDataDiff table, RowDiff row, List<String> warnings) {
        List<String> targetColumns = row.getTargetKeyColumns();
        List<String> targetValues = row.getTargetKeyValues();
        if (targetColumns != null && !targetColumns.isEmpty()
                && targetValues != null && targetValues.size() == targetColumns.size()) {
            return whereClauseFromAlignedValues(dialect, table, targetColumns, targetValues, warnings);
        }
        List<String> keyColumns = row.getKeyColumns();
        if (keyColumns == null || keyColumns.isEmpty()) {
            keyColumns = table.getKeyColumns();
        }
        if (keyColumns == null || keyColumns.isEmpty()) {
            warnings.add("表 " + table.displayName() + " 缺少键列，已跳过该行");
            return null;
        }
        Map<String, String> rowValues = null;
        if (row.getChange() == RowChangeType.DELETE) {
            rowValues = row.getNewRow();
        }
        if (rowValues == null || rowValues.isEmpty()) {
            rowValues = row.getOldRow();
        }
        List<String> conditions = new ArrayList<>();
        for (String keyColumn : keyColumns) {
            String value = valueOf(rowValues, keyColumn);
            if (value == null && row.getKeyValues() != null && row.getKeyColumns() != null
                    && row.getKeyColumns().size() == keyColumns.size()) {
                int index = indexOfIgnoreCase(row.getKeyColumns(), keyColumn);
                if (index >= 0 && index < row.getKeyValues().size()) {
                    value = row.getKeyValues().get(index);
                }
            }
            String condition = conditionOf(dialect, table, keyColumn, value, warnings);
            if (condition == null) {
                return null;
            }
            conditions.add(condition);
        }
        return String.join(" AND ", conditions);
    }

    /** 直接用与列对齐的定位键值拼 WHERE（值来自 DataDiffService 记录的 targetKeyValues）。 */
    private String whereClauseFromAlignedValues(DbType dialect, TableDataDiff table,
                                                List<String> keyColumns, List<String> keyValues,
                                                List<String> warnings) {
        List<String> conditions = new ArrayList<>(keyColumns.size());
        for (int i = 0; i < keyColumns.size(); i++) {
            String condition = conditionOf(dialect, table, keyColumns.get(i), keyValues.get(i), warnings);
            if (condition == null) {
                return null;
            }
            conditions.add(condition);
        }
        return String.join(" AND ", conditions);
    }

    private String conditionOf(DbType dialect, TableDataDiff table, String column, String value,
                               List<String> warnings) {
        if (value == null) {
            // 键值为 NULL 时无法用等值匹配，退化为 IS NULL
            return DbDialect.quote(dialect, column) + " IS NULL";
        }
        try {
            return DbDialect.quote(dialect, column) + " = " + SqlValueRenderer.render(dialect, value);
        } catch (RuntimeException ex) {
            warnings.add("表 " + table.displayName() + " 键列 " + column
                    + " 无法安全转义，已跳过该行：" + ex.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------- 行读取

    /** 分页读取某类差异行；存储不可用时回退到预览行。 */
    private List<RowDiff> readRows(DataDiff diff, TableDataDiff table, DataRowStore store,
                                   RowChangeType type, List<String> warnings) {
        if (store != null && diff.getId() != null) {
            List<RowDiff> rows = new ArrayList<>();
            int offset = 0;
            try {
                while (true) {
                    List<RowDiff> page = store.read(diff.getId(), table.key(), type, offset, READ_PAGE_SIZE);
                    if (page == null || page.isEmpty()) {
                        break;
                    }
                    for (RowDiff row : page) {
                        if (row != null && row.isSelected() && row.getChange() == type) {
                            rows.add(row);
                        }
                    }
                    if (page.size() < READ_PAGE_SIZE) {
                        break;
                    }
                    offset += page.size();
                }
                return rows;
            } catch (RuntimeException ex) {
                warnings.add("表 " + table.displayName() + " 读取差异行失败，已回退预览行：" + ex.getMessage());
            }
        }
        List<RowDiff> preview = new ArrayList<>();
        for (RowDiff row : safe(table.getPreviewRows())) {
            if (row.isSelected() && row.getChange() == type) {
                preview.add(row);
            }
        }
        return preview;
    }

    // ---------------------------------------------------------------- 工具

    /** 生成事务开始/提交语句（整库单事务模式用）。 */
    private static SqlStatement transactionStatement(DbType dbType, boolean begin) {
        String sql;
        String text;
        if (begin) {
            sql = beginTransactionText(dbType);
            text = "整库单事务：开始事务（任一句失败请执行 ROLLBACK）";
        } else {
            sql = dbType == DbType.SQLSERVER ? "COMMIT TRANSACTION;" : "COMMIT;";
            text = "整库单事务：提交全部数据变更";
        }
        return SqlStatement.builder()
                .kind(SqlStatement.Kind.OTHER)
                .risk(SqlStatement.Risk.LOW)
                .description(text)
                .sql(sql)
                .enabled(true)
                .build();
    }

    private static String beginTransactionText(DbType dbType) {
        if (dbType == DbType.SQLSERVER) {
            return "BEGIN TRANSACTION;";
        }
        if (dbType == DbType.MYSQL) {
            return "START TRANSACTION;";
        }
        return "BEGIN;";
    }

    private static String valueOf(Map<String, String> row, String column) {
        if (row == null || column == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(column)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static int indexOfIgnoreCase(List<String> values, String target) {
        for (int i = 0; i < values.size(); i++) {
            String value = values.get(i);
            if (value != null && value.equalsIgnoreCase(target)) {
                return i;
            }
        }
        return -1;
    }

    private static String sectionOf(TableDataDiff table) {
        StringBuilder text = new StringBuilder("数据表：").append(table.displayName());
        List<String> matchColumns = safe(table.getMatchColumns());
        if (!matchColumns.isEmpty()) {
            if (MatchKeyResolver.MODE_BUSINESS_KEY.equals(table.getMatchMode())) {
                text.append("（匹配依据：唯一键 ")
                        .append(table.getMatchIndexName() == null ? "?" : table.getMatchIndexName())
                        .append("(").append(String.join(", ", matchColumns)).append(")）");
            } else {
                text.append("（匹配依据：主键(").append(String.join(", ", matchColumns)).append(")）");
            }
        }
        return text.toString();
    }

    private static String safeName(String value) {
        return value == null || value.isBlank() ? "?" : value;
    }

    private static SqlScript.Dialect toDialect(DbType dbType) {
        return SqlScript.Dialect.valueOf(dbType.name().toUpperCase(Locale.ROOT));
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

    /** 保留：预览行 Map 的拷贝（避免调用方直接修改原始对象）。 */
    private static Map<String, String> copyOf(Map<String, String> source) {
        return source == null ? null : new LinkedHashMap<>(source);
    }
}
