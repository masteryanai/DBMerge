package com.dbm.ddl;

import com.dbm.config.DbMergeProperties;
import com.dbm.diff.DataRowStore;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDataDiff;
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

            // INSERT：新库缺失的行，取旧库期望值
            if (effective.isIncludeInserts() && table.getInserted() != 0) {
                List<RowDiff> rows = readRows(diff, table, store, RowChangeType.INSERT, warnings);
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
                    SqlStatement statement = insertStatement(targetDialect, table, row, warnings);
                    if (statement != null) {
                        statement.setSection(section);
                        statements.add(statement);
                        tableRows++;
                    }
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
        Map<String, String> values = row.getOldRow();
        if (values == null || values.isEmpty()) {
            warnings.add("表 " + table.displayName() + " 存在缺少行值的插入差异，已跳过");
            return null;
        }
        List<String> columns = new ArrayList<>();
        List<String> literals = new ArrayList<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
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

    /** 用主键/唯一键构造 WHERE；DELETE 优先使用新库行值，UPDATE 使用键值（两边一致）。 */
    private String whereClause(DbType dialect, TableDataDiff table, RowDiff row, List<String> warnings) {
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
            if (value == null) {
                // 键值为 NULL 时无法用等值匹配，退化为 IS NULL
                conditions.add(DbDialect.quote(dialect, keyColumn) + " IS NULL");
                continue;
            }
            try {
                conditions.add(DbDialect.quote(dialect, keyColumn) + " = " + SqlValueRenderer.render(dialect, value));
            } catch (RuntimeException ex) {
                warnings.add("表 " + table.displayName() + " 键列 " + keyColumn
                        + " 无法安全转义，已跳过该行：" + ex.getMessage());
                return null;
            }
        }
        return String.join(" AND ", conditions);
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
        return "数据表：" + table.displayName();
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
