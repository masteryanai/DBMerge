package com.dbm.metadata;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.TableDef;

import lombok.extern.slf4j.Slf4j;

/**
 * MySQL 元数据读取器：基于 {@code information_schema}。
 * <p>
 * 约定：schema 即库名（{@code TABLE_SCHEMA}）。未显式给出 schema 时使用连接当前库
 * （{@code DATABASE()}）；所有元数据查询均为参数化 SELECT，不打开事务、不修改数据。
 */
@Slf4j
@Component
public class MySqlDialectReader implements DialectReader {

    /** information_schema 里不属于用户对象的系统库。 */
    private static final String SYSTEM_SCHEMAS = "'information_schema','mysql','performance_schema','sys'";

    @Override
    public DbType dbType() {
        return DbType.MYSQL;
    }

    @Override
    public String serverVersion(Connection conn) throws SQLException {
        String version = MetaSupport.queryString(conn, "SELECT VERSION()");
        if (version != null && !version.isBlank()) {
            return version.trim();
        }
        return conn.getMetaData().getDatabaseProductName() + " "
                + conn.getMetaData().getDatabaseProductVersion();
    }

    @Override
    public List<String> listSchemas(Connection conn) throws SQLException {
        String sql = "SELECT SCHEMA_NAME AS schema_name FROM information_schema.SCHEMATA "
                + "WHERE SCHEMA_NAME NOT IN (" + SYSTEM_SCHEMAS + ") "
                + "ORDER BY SCHEMA_NAME";
        return MetaSupport.queryStrings(conn, sql);
    }

    @Override
    public List<String> listDatabases(Connection conn) throws SQLException {
        // MySQL 里 database 与 schema 同义
        String sql = "SELECT SCHEMA_NAME AS schema_name FROM information_schema.SCHEMATA "
                + "WHERE SCHEMA_NAME NOT IN (" + SYSTEM_SCHEMAS + ") "
                + "ORDER BY SCHEMA_NAME";
        return MetaSupport.queryStrings(conn, sql);
    }

    @Override
    public List<TableName> listTables(Connection conn) throws SQLException {
        // schema 语义：当前库名；连接未选库时退回所有用户库
        String current = currentDatabase(conn);
        String where;
        Object[] params;
        if (current != null) {
            where = " AND TABLE_SCHEMA = ?";
            params = new Object[] { current };
        } else {
            where = " AND TABLE_SCHEMA NOT IN (" + SYSTEM_SCHEMAS + ")";
            params = new Object[0];
        }
        String sql = "SELECT TABLE_SCHEMA AS table_schema, TABLE_NAME AS table_name, "
                + "TABLE_TYPE AS table_type FROM information_schema.TABLES "
                + "WHERE TABLE_TYPE IN ('BASE TABLE','SYSTEM VERSIONED','VIEW')"
                + where + " ORDER BY TABLE_SCHEMA, TABLE_NAME";
        List<TableName> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, params);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new TableName(MetaSupport.trimToNull(rs.getString("table_schema")),
                        rs.getString("table_name"), tableType(rs.getString("table_type"))));
            }
        }
        return out;
    }

    @Override
    public TableDef readTable(Connection conn, String schema, String name) throws SQLException {
        String schemaName = resolveSchema(conn, schema);
        String tableName = MetaSupport.trimToNull(name);
        if (schemaName == null || tableName == null) {
            return null;
        }
        TableInfo info = findTable(conn, schemaName, tableName);
        if (info == null) {
            log.debug("表/视图不存在: {}.{}", schemaName, tableName);
            return null;
        }
        TableDef def = new TableDef();
        def.setSchema(info.schemaName());
        def.setName(info.tableName());
        def.setTableType(info.view() ? "VIEW" : "TABLE");
        def.setComment(info.view() ? null : info.comment());
        def.setColumns(readColumns(conn, schemaName, tableName));
        if (info.view()) {
            def.setIndexes(new ArrayList<>());
            def.setConstraints(new ArrayList<>());
            def.setDefinition(MetaSupport.splitLines(readViewDefinition(conn, schemaName, tableName)));
        } else {
            def.setIndexes(readIndexes(conn, schemaName, tableName));
            def.setConstraints(readConstraints(conn, schemaName, tableName, def.getColumns()));
            def.setDefinition(new ArrayList<>());
        }
        return def;
    }

    @Override
    public long estimateRowCount(Connection conn, String schema, String table) throws SQLException {
        String schemaName = resolveSchema(conn, schema);
        String tableName = MetaSupport.trimToNull(table);
        if (schemaName == null || tableName == null) {
            return -1L;
        }
        // information_schema.TABLES.TABLE_ROWS 是引擎估算值，绝不执行 COUNT(*)
        String sql = "SELECT TABLE_ROWS AS table_rows FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try {
            return MetaSupport.queryLong(conn, sql, -1L, schemaName, tableName);
        } catch (SQLException e) {
            log.debug("读取 TABLE_ROWS 失败: {}", e.getMessage());
            return -1L;
        }
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 表/视图的基本信息。 */
    private record TableInfo(String schemaName, String tableName, boolean view, String comment) {
    }

    /** 解析 schema：显式值优先，否则取连接当前库。 */
    private static String resolveSchema(Connection conn, String schema) throws SQLException {
        String explicit = MetaSupport.trimToNull(schema);
        return explicit != null ? explicit : currentDatabase(conn);
    }

    private static String currentDatabase(Connection conn) throws SQLException {
        String current = MetaSupport.trimToNull(MetaSupport.queryString(conn, "SELECT DATABASE()"));
        if (current == null) {
            current = MetaSupport.trimToNull(conn.getCatalog());
        }
        return current;
    }

    private static String tableType(String rawType) {
        String upper = MetaSupport.upper(rawType);
        if (upper == null) {
            return "TABLE";
        }
        return upper.contains("VIEW") ? "VIEW" : "TABLE";
    }

    private TableInfo findTable(Connection conn, String schema, String table) throws SQLException {
        String sql = "SELECT TABLE_SCHEMA AS table_schema, TABLE_NAME AS table_name, "
                + "TABLE_TYPE AS table_type, TABLE_COMMENT AS table_comment "
                + "FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            String type = rs.getString("table_type");
            return new TableInfo(MetaSupport.trimToNull(rs.getString("table_schema")),
                    rs.getString("table_name"), "VIEW".equals(tableType(type)),
                    MetaSupport.trimToNull(rs.getString("table_comment")));
        }
    }

    /**
     * 读取列定义。{@code GENERATION_EXPRESSION} 是 5.7+ 才有的列，缺失时降级重试，
     * 保证 5.5/5.6 也能读出基本列信息。
     */
    private List<ColumnDef> readColumns(Connection conn, String schema, String table) throws SQLException {
        try {
            return queryColumns(conn, schema, table, true);
        } catch (SQLException e) {
            log.debug("information_schema.COLUMNS 带 GENERATION_EXPRESSION 查询失败，降级重试: {}",
                    e.getMessage());
        }
        return queryColumns(conn, schema, table, false);
    }

    private List<ColumnDef> queryColumns(Connection conn, String schema, String table,
                                         boolean withGeneration) throws SQLException {
        String sql = "SELECT COLUMN_NAME AS column_name, ORDINAL_POSITION AS ordinal_position, "
                + "IS_NULLABLE AS is_nullable, DATA_TYPE AS data_type, COLUMN_TYPE AS column_type, "
                + "COLUMN_DEFAULT AS column_default, EXTRA AS extra, COLUMN_COMMENT AS column_comment, "
                + "CHARACTER_MAXIMUM_LENGTH AS character_maximum_length, "
                + "NUMERIC_PRECISION AS numeric_precision, NUMERIC_SCALE AS numeric_scale, "
                + (withGeneration ? "GENERATION_EXPRESSION AS generation_expression, " : "")
                + "COLLATION_NAME AS collation_name "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "ORDER BY ORDINAL_POSITION";
        List<ColumnDef> columns = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                columns.add(toColumn(rs, withGeneration));
            }
        }
        return columns;
    }

    private ColumnDef toColumn(ResultSet rs, boolean withGeneration) throws SQLException {
        String name = rs.getString("column_name");
        String dataType = MetaSupport.upper(rs.getString("data_type"));
        String rawType = MetaSupport.trimToNull(rs.getString("column_type"));
        String extraRaw = MetaSupport.trimToNull(rs.getString("extra"));
        String generation = withGeneration
                ? MetaSupport.trimToNull(rs.getString("generation_expression")) : null;
        boolean computed = generation != null;
        boolean identity = MetaSupport.containsIgnoreCase(extraRaw, "auto_increment");
        Integer length = integerLength(rs, dataType);
        Integer precision = null;
        Integer scale = null;
        if ("DECIMAL".equals(dataType) || "NUMERIC".equals(dataType)) {
            precision = MetaSupport.intOrNull(rs, "numeric_precision");
            scale = MetaSupport.intOrNull(rs, "numeric_scale");
        }
        return ColumnDef.builder()
                .name(name)
                .dataType(dataType)
                .rawType(rawType == null ? dataType : rawType)
                .ordinal(rs.getInt("ordinal_position"))
                .nullable("YES".equalsIgnoreCase(rs.getString("is_nullable")))
                .defaultValue(MetaSupport.normalizeDefault(rs.getString("column_default")))
                .identity(identity)
                .computed(computed)
                .generatedExpression(computed ? MetaSupport.normalizeExpression(generation) : null)
                .comment(MetaSupport.trimToNull(rs.getString("column_comment")))
                .length(length)
                .precision(precision)
                .scale(scale)
                .collation(MetaSupport.trimToNull(rs.getString("collation_name")))
                .extra(columnExtra(extraRaw, identity, rawType))
                .build();
    }

    /**
     * 字符/二进制定长类型的长度；TEXT/BLOB 等大字段没有可用的“声明长度”，返回 null。
     * 长度超出 int 范围（如 longtext 的 4GB 理论上限）同样返回 null。
     */
    private static Integer integerLength(ResultSet rs, String dataType) throws SQLException {
        if (dataType == null) {
            return null;
        }
        boolean fixedOrVariable = switch (dataType) {
            case "CHAR", "VARCHAR", "BINARY", "VARBINARY" -> true;
            default -> false;
        };
        if (!fixedOrVariable) {
            return null;
        }
        Object value = rs.getObject("character_maximum_length");
        if (!(value instanceof Number n)) {
            return null;
        }
        long len = n.longValue();
        return len < 0 || len > Integer.MAX_VALUE ? null : (int) len;
    }

    /**
     * 列 EXTRA：去掉 auto_increment 标记（已经用 identity 表达），其余标记原样保留；
     * COLUMN_TYPE 里的 {@code UNSIGNED} 语义不属于基类型名，按契约放入 extra。
     */
    static String columnExtra(String extraRaw, boolean identity, String columnType) {
        List<String> parts = new ArrayList<>();
        String extra = MetaSupport.trimToNull(extraRaw);
        if (extra != null) {
            if (identity) {
                extra = extra.replaceAll("(?i)\\bauto_increment\\b", "").replaceAll("\\s{2,}", " ").trim();
            }
            String cleaned = MetaSupport.trimToNull(extra);
            if (cleaned != null) {
                parts.add(cleaned);
            }
        }
        if (MetaSupport.containsIgnoreCase(columnType, " unsigned")) {
            parts.add("UNSIGNED");
        }
        return MetaSupport.joinExtras(parts);
    }

    /**
     * 读取索引。{@code EXPRESSION}（8.0.13+ 函数索引）与 {@code IS_VISIBLE}（8.0+）是可选列，
     * 缺失时逐级降级重试。
     */
    private List<IndexDef> readIndexes(Connection conn, String schema, String table) throws SQLException {
        try {
            return queryIndexes(conn, schema, table, true, true);
        } catch (SQLException e) {
            log.debug("information_schema.STATISTICS 带 EXPRESSION/IS_VISIBLE 查询失败，降级重试: {}",
                    e.getMessage());
        }
        try {
            return queryIndexes(conn, schema, table, false, true);
        } catch (SQLException e) {
            log.debug("information_schema.STATISTICS 带 IS_VISIBLE 查询失败，降级重试: {}", e.getMessage());
        }
        return queryIndexes(conn, schema, table, false, false);
    }

    private List<IndexDef> queryIndexes(Connection conn, String schema, String table,
                                        boolean withExpression, boolean withVisible) throws SQLException {
        String sql = "SELECT INDEX_NAME AS index_name, NON_UNIQUE AS non_unique, "
                + "SEQ_IN_INDEX AS seq_in_index, COLUMN_NAME AS column_name, "
                + "COLLATION AS collation, SUB_PART AS sub_part, INDEX_TYPE AS index_type, "
                + "INDEX_COMMENT AS index_comment "
                + (withExpression ? ", EXPRESSION AS expression " : "")
                + (withVisible ? ", IS_VISIBLE AS is_visible " : "")
                + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "ORDER BY INDEX_NAME, SEQ_IN_INDEX";
        Map<String, IndexDef> indexes = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String indexName = rs.getString("index_name");
                IndexDef def = indexes.get(indexName);
                if (def == null) {
                    boolean primary = "PRIMARY".equalsIgnoreCase(indexName);
                    List<String> extras = new ArrayList<>();
                    if (withVisible && "NO".equalsIgnoreCase(rs.getString("is_visible"))) {
                        extras.add("INVISIBLE");
                    }
                    def = IndexDef.builder()
                            .name(indexName)
                            .unique(rs.getInt("non_unique") == 0)
                            .primary(primary)
                            .clustered(false)
                            .method(MetaSupport.upper(rs.getString("index_type")))
                            .columns(new ArrayList<>())
                            .filter(null)
                            .comment(MetaSupport.trimToNull(rs.getString("index_comment")))
                            .extra(MetaSupport.joinExtras(extras))
                            .build();
                    indexes.put(indexName, def);
                }
                String column = MetaSupport.trimToNull(rs.getString("column_name"));
                if (column == null && withExpression) {
                    // MySQL 8 函数索引：STATISTICS 里 COLUMN_NAME 为空，表达式另存
                    column = MetaSupport.trimToNull(rs.getString("expression"));
                }
                if (column != null) {
                    def.getColumns().add(IndexColumn.builder()
                            .name(column)
                            .descending("D".equalsIgnoreCase(rs.getString("collation")))
                            .prefixLength(prefixLength(rs.getObject("sub_part")))
                            .included(false)
                            .build());
                }
            }
        }
        return new ArrayList<>(indexes.values());
    }

    private static Integer prefixLength(Object subPart) {
        if (subPart instanceof Number n) {
            return n.intValue();
        }
        return null;
    }

    private List<ConstraintDef> readConstraints(Connection conn, String schema, String table,
                                               List<ColumnDef> columns) throws SQLException {
        List<ConstraintDef> constraints = new ArrayList<>();
        constraints.addAll(readKeyConstraints(conn, schema, table));
        constraints.addAll(readForeignKeys(conn, schema, table));
        constraints.addAll(readCheckConstraints(conn, schema, table));
        constraints.addAll(readDefaultConstraints(columns));
        return constraints;
    }

    /** 主键与唯一约束（KEY_COLUMN_USAGE 按序号聚合列）。 */
    private List<ConstraintDef> readKeyConstraints(Connection conn, String schema, String table)
            throws SQLException {
        String sql = "SELECT tc.CONSTRAINT_NAME AS constraint_name, "
                + "tc.CONSTRAINT_TYPE AS constraint_type, kcu.COLUMN_NAME AS column_name, "
                + "kcu.ORDINAL_POSITION AS ordinal_position "
                + "FROM information_schema.TABLE_CONSTRAINTS tc "
                + "JOIN information_schema.KEY_COLUMN_USAGE kcu "
                + "  ON kcu.CONSTRAINT_SCHEMA = tc.CONSTRAINT_SCHEMA "
                + " AND kcu.CONSTRAINT_NAME = tc.CONSTRAINT_NAME "
                + " AND kcu.TABLE_SCHEMA = tc.TABLE_SCHEMA AND kcu.TABLE_NAME = tc.TABLE_NAME "
                + "WHERE tc.TABLE_SCHEMA = ? AND tc.TABLE_NAME = ? "
                + "  AND tc.CONSTRAINT_TYPE IN ('PRIMARY KEY','UNIQUE') "
                + "ORDER BY tc.CONSTRAINT_NAME, kcu.ORDINAL_POSITION";
        Map<String, ConstraintDef> out = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String name = rs.getString("constraint_name");
                ConstraintDef def = out.get(name);
                if (def == null) {
                    ConstraintType type = "PRIMARY KEY".equalsIgnoreCase(rs.getString("constraint_type"))
                            ? ConstraintType.PRIMARY_KEY : ConstraintType.UNIQUE;
                    def = ConstraintDef.builder()
                            .name(name)
                            .type(type)
                            .columns(new ArrayList<>())
                            .refColumns(new ArrayList<>())
                            .build();
                    out.put(name, def);
                }
                def.getColumns().add(rs.getString("column_name"));
            }
        }
        return new ArrayList<>(out.values());
    }

    /** 外键：KEY_COLUMN_USAGE 提供列映射，REFERENTIAL_CONSTRAINTS 提供级联动作。 */
    private List<ConstraintDef> readForeignKeys(Connection conn, String schema, String table)
            throws SQLException {
        String sql = "SELECT kcu.CONSTRAINT_NAME AS constraint_name, kcu.COLUMN_NAME AS column_name, "
                + "kcu.ORDINAL_POSITION AS ordinal_position, "
                + "kcu.REFERENCED_TABLE_SCHEMA AS ref_schema, kcu.REFERENCED_TABLE_NAME AS ref_table, "
                + "kcu.REFERENCED_COLUMN_NAME AS ref_column, "
                + "rc.UPDATE_RULE AS update_rule, rc.DELETE_RULE AS delete_rule, "
                + "rc.MATCH_OPTION AS match_option "
                + "FROM information_schema.KEY_COLUMN_USAGE kcu "
                + "LEFT JOIN information_schema.REFERENTIAL_CONSTRAINTS rc "
                + "  ON rc.CONSTRAINT_SCHEMA = kcu.CONSTRAINT_SCHEMA "
                + " AND rc.CONSTRAINT_NAME = kcu.CONSTRAINT_NAME "
                + " AND rc.TABLE_NAME = kcu.TABLE_NAME "
                + "WHERE kcu.TABLE_SCHEMA = ? AND kcu.TABLE_NAME = ? "
                + "  AND kcu.REFERENCED_TABLE_NAME IS NOT NULL "
                + "ORDER BY kcu.CONSTRAINT_NAME, kcu.ORDINAL_POSITION";
        Map<String, ConstraintDef> out = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String name = rs.getString("constraint_name");
                ConstraintDef def = out.get(name);
                if (def == null) {
                    String match = MetaSupport.upper(rs.getString("match_option"));
                    List<String> extras = new ArrayList<>();
                    if (match != null && !"NONE".equals(match)) {
                        extras.add("MATCH " + match);
                    }
                    def = ConstraintDef.builder()
                            .name(name)
                            .type(ConstraintType.FOREIGN_KEY)
                            .columns(new ArrayList<>())
                            .refSchema(MetaSupport.trimToNull(rs.getString("ref_schema")))
                            .refTable(MetaSupport.trimToNull(rs.getString("ref_table")))
                            .refColumns(new ArrayList<>())
                            .onDelete(MetaSupport.referenceAction(rs.getString("delete_rule")))
                            .onUpdate(MetaSupport.referenceAction(rs.getString("update_rule")))
                            .comment(MetaSupport.joinExtras(extras))
                            .build();
                    out.put(name, def);
                }
                def.getColumns().add(rs.getString("column_name"));
                def.getRefColumns().add(rs.getString("ref_column"));
            }
        }
        return new ArrayList<>(out.values());
    }

    /** CHECK 约束（MySQL 8.0.16+ 才有 CHECK_CONSTRAINTS，旧版本按无 CHECK 处理）。 */
    private List<ConstraintDef> readCheckConstraints(Connection conn, String schema, String table)
            throws SQLException {
        String sql = "SELECT cc.CONSTRAINT_NAME AS constraint_name, cc.CHECK_CLAUSE AS check_clause "
                + "FROM information_schema.CHECK_CONSTRAINTS cc "
                + "JOIN information_schema.TABLE_CONSTRAINTS tc "
                + "  ON tc.CONSTRAINT_SCHEMA = cc.CONSTRAINT_SCHEMA "
                + " AND tc.CONSTRAINT_NAME = cc.CONSTRAINT_NAME "
                + " AND tc.CONSTRAINT_TYPE = 'CHECK' "
                + "WHERE tc.TABLE_SCHEMA = ? AND tc.TABLE_NAME = ? "
                + "ORDER BY cc.CONSTRAINT_NAME";
        List<ConstraintDef> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(ConstraintDef.builder()
                        .name(rs.getString("constraint_name"))
                        .type(ConstraintType.CHECK)
                        .columns(new ArrayList<>())
                        .refColumns(new ArrayList<>())
                        .expression(MetaSupport.normalizeExpression(rs.getString("check_clause")))
                        .build());
            }
        } catch (SQLException e) {
            // MySQL 5.7 及更早版本没有 information_schema.CHECK_CONSTRAINTS
            log.debug("CHECK_CONSTRAINTS 不可用，跳过 CHECK 约束: {}", e.getMessage());
        }
        return out;
    }

    /** MySQL 没有独立的 DEFAULT 约束对象，由列默认值合成一条 DEFAULT 约束。 */
    private static List<ConstraintDef> readDefaultConstraints(List<ColumnDef> columns) {
        List<ConstraintDef> out = new ArrayList<>();
        for (ColumnDef column : columns) {
            if (column.getDefaultValue() == null || column.getDefaultValue().isBlank()) {
                continue;
            }
            out.add(ConstraintDef.builder()
                    .name(null)
                    .type(ConstraintType.DEFAULT)
                    .columns(new ArrayList<>(List.of(column.getName())))
                    .refColumns(new ArrayList<>())
                    .expression(column.getDefaultValue())
                    .build());
        }
        return out;
    }

    /** 视图定义；对象不是视图时返回 null。 */
    private String readViewDefinition(Connection conn, String schema, String table) throws SQLException {
        String sql = "SELECT VIEW_DEFINITION AS view_definition FROM information_schema.VIEWS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? MetaSupport.readLongText(rs, "view_definition") : null;
        }
    }
}
