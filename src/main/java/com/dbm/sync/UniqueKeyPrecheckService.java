package com.dbm.sync;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.dbm.diff.DataRowStore;
import com.dbm.ddl.DataSelection;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.TableDataDiff;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.jdbc.DbDialect;

import lombok.extern.slf4j.Slf4j;

/**
 * 同步前「唯一键预检」：找出「待插入行的唯一键值在待升级库里已经存在」的表。
 * <p>
 * 数据比对按主键匹配，因此主键相同的行会被判为 UPDATE；但一个表上还可能有独立的唯一索引
 * （例如业务编码 + 区域组合）。当主键是新的、而唯一键组合与库里已有行重复时，INSERT 会撞
 * 唯一约束并让该表同步失败。本服务在同步前做一次只读预检，提前把这些表与样例键值列出来，
 * 避免操作人员进行到一半才失败。
 * <p>
 * 预检是尽力而为的：只覆盖部分表、部分行（有上限），结果的 {@code truncated} 表示未覆盖全部，
 * 不能作为「一定不会冲突」的保证。
 */
@Slf4j
@Service
public class UniqueKeyPrecheckService {

    /** 最多检查多少张表，避免大库预检过慢。 */
    private static final int MAX_TABLES = 120;
    /** 单张表最多读取多少目标行构建唯一键集合。 */
    private static final int MAX_TARGET_ROWS = 200_000;
    /** 单张表最多扫描多少行待插入数据。 */
    private static final int MAX_SCAN_ROWS = 20_000;
    /** 每次从行存储读取的页大小。 */
    private static final int PAGE = 500;
    /** 每个冲突索引最多回传多少个冲突键值样例，供合并引导逐行裁决。 */
    private static final int MAX_SAMPLE_KEYS = 1000;
    /** 单张表预检超时（毫秒），超时则跳过后续行扫描。 */
    private static final long TABLE_BUDGET_MS = 4_000L;
    private static final String NULL_TOKEN = "\u0000NULL";
    /** 简单筛选索引条件：([COL] IS NULL) 或 ([COL] IS NOT NULL)。 */
    private static final Pattern FILTER_PATTERN = Pattern.compile(
            "^\\(?\\s*\\[?(\\w+)]?\\s+IS\\s+(NOT\\s+)?NULL\\s*\\)?$", Pattern.CASE_INSENSITIVE);

    private final ConnectionFactory connectionFactory;
    private final DataRowStore rowStore;

    public UniqueKeyPrecheckService(ConnectionFactory connectionFactory, DataRowStore rowStore) {
        this.connectionFactory = connectionFactory;
        this.rowStore = rowStore;
    }

    /** 一处唯一键冲突。 */
    public record Conflict(String table, String indexName, List<String> columns, String sampleKey,
                           long conflictRows, List<String> sampleKeys, String filter) {

        public Conflict(String table, String indexName, List<String> columns, String sampleKey,
                        long conflictRows) {
            this(table, indexName, columns, sampleKey, conflictRows, List.of(), null);
        }

        public Conflict(String table, String indexName, List<String> columns, String sampleKey,
                        long conflictRows, List<String> sampleKeys) {
            this(table, indexName, columns, sampleKey, conflictRows, sampleKeys, null);
        }
    }

    /** 预检结果。 */
    public record Report(int candidateTables, int checkedTables, List<String> skippedTables,
                         List<Conflict> conflicts, boolean truncated) {

        public long conflictRows() {
            long total = 0;
            for (Conflict conflict : conflicts) {
                total += conflict.conflictRows();
            }
            return total;
        }

        public int conflictTables() {
            Set<String> tables = new LinkedHashSet<>();
            for (Conflict conflict : conflicts) {
                tables.add(conflict.table());
            }
            return tables.size();
        }
    }

    /**
     * 对选中且有待插入行的表做唯一键预检。只读目标库，不写任何数据。
     */
    public Report precheck(Profile target, DataDiff diff, DataSelection selection) {
        if (target == null) {
            throw new IllegalArgumentException("目标数据库连接不能为空");
        }
        if (diff == null) {
            throw new IllegalArgumentException("数据差异不能为空");
        }
        DataSelection effective = selection == null ? new DataSelection() : selection;
        List<TableDataDiff> candidates = new ArrayList<>();
        for (TableDataDiff table : diff.getTables() == null ? List.<TableDataDiff>of() : diff.getTables()) {
            if (table == null || !table.isSelected() || table.isIgnored() || !table.hasDiff()
                    || table.getInserted() <= 0 || table.getError() != null
                    || !effective.tableSelected(table.key())) {
                continue;
            }
            candidates.add(table);
        }

        List<String> skipped = new ArrayList<>();
        List<TableDataDiff> limited = new ArrayList<>();
        for (TableDataDiff table : candidates) {
            if (limited.size() < MAX_TABLES) {
                limited.add(table);
            } else {
                skipped.add(table.key());
            }
        }
        List<Conflict> conflicts = new ArrayList<>();
        boolean truncated = !skipped.isEmpty();
        int checked = 0;
        long deadline = System.currentTimeMillis() + Math.min(120_000L, Math.max(8_000L, limited.size() * TABLE_BUDGET_MS));

        try (Connection connection = connectionFactory.openReadOnly(target)) {
            DatabaseMetaData meta = connection.getMetaData();
            for (TableDataDiff table : limited) {
                if (System.currentTimeMillis() > deadline) {
                    skipped.add(table.key());
                    truncated = true;
                    continue;
                }
                checked++;
                List<UniqueIndex> indexes = uniqueIndexes(connection, meta, target.getDbType(), table);
                for (UniqueIndex index : indexes) {
                    // 所选匹配键（业务唯一键）在配对后不会变，无需再做冲突预检
                    if (table.getMatchIndexName() != null && index.name() != null
                            && index.name().equalsIgnoreCase(table.getMatchIndexName())) {
                        continue;
                    }
                    if (System.currentTimeMillis() > deadline) {
                        truncated = true;
                        break;
                    }
                    try {
                        Conflict conflict = checkIndex(connection, diff, table, index);
                        if (conflict != null) {
                            conflicts.add(conflict);
                        }
                    } catch (SQLException ex) {
                        log.warn("唯一键预检失败：表 {} 索引 {}：{}", table.key(), index.name(), ex.getMessage());
                        skipped.add(table.key() + "（索引 " + index.name() + " 读取失败）");
                        truncated = true;
                    }
                }
            }
        } catch (SQLException ex) {
            log.warn("唯一键预检无法连接目标库 {}：{}", target.displayName(), ex.getMessage());
            return new Report(candidates.size(), 0, List.of("（目标库连接失败：" + ex.getMessage() + "）"),
                    List.of(), true);
        }
        log.info("唯一键预检完成：候选 {} 张，已检查 {} 张，冲突 {} 处", candidates.size(), checked, conflicts.size());
        return new Report(candidates.size(), checked, skipped, conflicts, truncated);
    }

    private record UniqueIndex(String name, List<String> columns, String filter) {
    }

    private Conflict checkIndex(Connection connection, DataDiff diff, TableDataDiff table, UniqueIndex index)
            throws SQLException {
        Set<String> targetKeys = new HashSet<>();
        DbType dialect = dialectOf(connection);
        String filter = blankToNull(index.filter());
        if (filter != null && filterPattern(filter) == null) {
            log.info("唯一键预检跳过筛选索引 {}（过滤条件无法安全解析：{}）", index.name(), filter);
            return null;
        }
        String sql = "SELECT " + columnsSql(index.columns()) + " FROM "
                + DbDialect.qualify(dialect, table.getSchema(), table.getName());
        if (filter != null) {
            sql += " WHERE " + filter;
        }
        sql = DbDialect.applyLimit(dialect, sql, MAX_TARGET_ROWS + 1L);
        boolean overflow = false;
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            int count = 0;
            while (rs.next()) {
                if (++count > MAX_TARGET_ROWS) {
                    overflow = true;
                    break;
                }
                targetKeys.add(keyOf(rs, index.columns().size()));
            }
        }
        if (overflow) {
            // 行数超过上限：无法给出可靠结论，跳过该索引（避免误报）。
            return null;
        }
        if (targetKeys.isEmpty()) {
            return null;
        }
        long conflictRows = 0;
        String sample = null;
        List<String> samples = new ArrayList<>();
        int scanned = 0;
        int offset = 0;
        while (scanned < MAX_SCAN_ROWS) {
            List<RowDiff> rows = rowStore.read(diff.getId(), table.key(), RowChangeType.INSERT, offset, PAGE);
            if (rows == null || rows.isEmpty()) {
                break;
            }
            for (RowDiff row : rows) {
                scanned++;
                if (!matchesFilter(row.getOldRow(), filter)) {
                    continue;
                }
                String key = keyOf(row.getOldRow(), index.columns());
                if (key == null) {
                    continue;
                }
                if (targetKeys.contains(key)) {
                    conflictRows++;
                    String display = displayKey(row.getOldRow(), index.columns());
                    if (sample == null) {
                        sample = display;
                    }
                    if (samples.size() < MAX_SAMPLE_KEYS && !samples.contains(display)) {
                        samples.add(display);
                    }
                }
                if (scanned >= MAX_SCAN_ROWS) {
                    break;
                }
            }
            if (rows.size() < PAGE) {
                break;
            }
            offset += rows.size();
        }
        if (conflictRows == 0) {
            return null;
        }
        return new Conflict(table.key(), index.name(), index.columns(), sample, conflictRows, samples, filter);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** SQL Server 筛选索引目前只支持解析简单的 {@code ([COL] IS NULL)} / {@code ([COL] IS NOT NULL)}。 */
    private static Matcher filterPattern(String filter) {
        if (filter == null) {
            return null;
        }
        Matcher matcher = FILTER_PATTERN.matcher(filter.trim());
        return matcher.matches() ? matcher : null;
    }

    private static boolean matchesFilter(Map<String, String> values, String filter) {
        if (filter == null) {
            return true;
        }
        Matcher matcher = filterPattern(filter);
        if (matcher == null) {
            return false;
        }
        String column = matcher.group(1);
        boolean notNull = matcher.group(2) != null;
        String value = valueIgnoreCase(values, column);
        return notNull ? value != null : value == null;
    }

    private static String valueIgnoreCase(Map<String, String> values, String column) {
        if (values == null || column == null) {
            return null;
        }
        if (values.containsKey(column)) {
            return values.get(column);
        }
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(column)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 读取表上的唯一索引（排除主键）。 */
    private List<UniqueIndex> uniqueIndexes(Connection connection, DatabaseMetaData meta, DbType dbType,
                                            TableDataDiff table) throws SQLException {
        if (dbType == DbType.SQLSERVER) {
            return sqlServerUniqueIndexes(connection, table);
        }
        return jdbcUniqueIndexes(connection, meta, table);
    }

    private List<UniqueIndex> sqlServerUniqueIndexes(Connection connection, TableDataDiff table) throws SQLException {
        String sql = "SELECT i.name AS index_name, c.name AS column_name, ic.key_ordinal, "
                + "i.filter_definition AS filter_definition "
                + "FROM sys.indexes i "
                + "JOIN sys.index_columns ic ON ic.object_id = i.object_id AND ic.index_id = i.index_id "
                + "JOIN sys.columns c ON c.object_id = ic.object_id AND c.column_id = ic.column_id "
                + "WHERE i.object_id = OBJECT_ID(?) AND i.is_unique = 1 AND i.is_primary_key = 0 "
                + "AND ic.key_ordinal > 0 ORDER BY i.name, ic.key_ordinal";
        Map<String, List<String>> collected = new LinkedHashMap<>();
        Map<String, String> filters = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, table.getSchema() + "." + table.getName());
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String indexName = rs.getString("index_name");
                    collected.computeIfAbsent(indexName, key -> new ArrayList<>())
                            .add(rs.getString("column_name"));
                    filters.putIfAbsent(indexName, rs.getString("filter_definition"));
                }
            }
        }
        List<UniqueIndex> result = new ArrayList<>();
        collected.forEach((name, columns) -> result.add(new UniqueIndex(name, columns, blankToNull(filters.get(name)))));
        return result;
    }

    private List<UniqueIndex> jdbcUniqueIndexes(Connection connection, DatabaseMetaData meta, TableDataDiff table)
            throws SQLException {
        List<String> primary = new ArrayList<>();
        try (ResultSet pk = meta.getPrimaryKeys(null, table.getSchema(), table.getName())) {
            while (pk.next()) {
                primary.add(pk.getString("COLUMN_NAME"));
            }
        }
        Map<String, List<String[]>> collected = new LinkedHashMap<>();
        try (ResultSet rs = meta.getIndexInfo(null, table.getSchema(), table.getName(), true, false)) {
            while (rs.next()) {
                String indexName = rs.getString("INDEX_NAME");
                String column = rs.getString("COLUMN_NAME");
                short type = rs.getShort("TYPE");
                if (indexName == null || column == null || type == DatabaseMetaData.tableIndexStatistic) {
                    continue;
                }
                int ordinal = rs.getInt("ORDINAL_POSITION");
                collected.computeIfAbsent(indexName, key -> new ArrayList<>())
                        .add(new String[] {String.valueOf(ordinal), column});
            }
        }
        List<UniqueIndex> result = new ArrayList<>();
        collected.forEach((name, entries) -> {
            entries.sort((a, b) -> Integer.compare(Integer.parseInt(a[0]), Integer.parseInt(b[0])));
            List<String> columns = new ArrayList<>();
            for (String[] entry : entries) {
                columns.add(entry[1]);
            }
            if (!columns.isEmpty() && !sameColumns(columns, primary)) {
                result.add(new UniqueIndex(name, columns, null));
            }
        });
        return result;
    }

    private static boolean sameColumns(List<String> left, List<String> right) {
        if (left.size() != right.size()) {
            return false;
        }
        Set<String> upper = new HashSet<>();
        for (String value : right) {
            upper.add(value.toUpperCase(Locale.ROOT));
        }
        for (String value : left) {
            if (!upper.contains(value.toUpperCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static String columnsSql(List<String> columns) {
        List<String> quoted = new ArrayList<>();
        for (String column : columns) {
            quoted.add("[" + column + "]");
        }
        return String.join(", ", quoted);
    }

    private static DbType dialectOf(Connection connection) {
        try {
            String product = connection.getMetaData().getDatabaseProductName();
            if (product == null) {
                return DbType.SQLSERVER;
            }
            String lower = product.toLowerCase(Locale.ROOT);
            if (lower.contains("microsoft") || lower.contains("sql server")) {
                return DbType.SQLSERVER;
            }
            if (lower.contains("mysql") || lower.contains("mariadb")) {
                return DbType.MYSQL;
            }
            if (lower.contains("postgres")) {
                return DbType.POSTGRESQL;
            }
            if (lower.contains("oracle")) {
                return DbType.ORACLE;
            }
        } catch (SQLException ignored) {
            // 忽略：退回默认方言
        }
        return DbType.SQLSERVER;
    }

    private static String keyOf(ResultSet rs, int size) throws SQLException {
        StringBuilder builder = new StringBuilder();
        for (int i = 1; i <= size; i++) {
            if (i > 1) {
                builder.append('\u0001');
            }
            String value = rs.getString(i);
            builder.append(value == null ? NULL_TOKEN : value);
        }
        return builder.toString();
    }

    private static String keyOf(Map<String, String> row, List<String> columns) {
        if (row == null || row.isEmpty()) {
            return null;
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            String value = valueOf(row, columns.get(i));
            if (value == null) {
                return null; // 含 NULL 的唯一键不参与冲突判定（SQL Server 唯一索引允许多个 NULL）
            }
            if (i > 0) {
                builder.append('\u0001');
            }
            builder.append(value);
        }
        return builder.toString();
    }

    private static String displayKey(Map<String, String> row, List<String> columns) {
        List<String> values = new ArrayList<>();
        for (String column : columns) {
            values.add(valueOf(row, column));
        }
        return String.join(" | ", values);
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
}
