package com.dbm.metadata;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 * PostgreSQL 元数据读取器：information_schema + pg_catalog。
 * <p>
 * 列类型用 {@code format_type()} 还原引擎声明（rawType），identity / generated /
 * 注释 / 索引表达式等使用 pg_catalog 系统目录；视图定义用 {@code pg_get_viewdef}。
 * 所有查询均为参数化 SELECT，不修改数据、不开启事务。
 */
@Slf4j
@Component
public class PostgreSqlDialectReader implements DialectReader {

    /** 从 format_type 结果里提取类型修饰符，如 {@code numeric(12,2)}、{@code character varying(50)}。 */
    private static final Pattern TYPE_MODIFIER =
            Pattern.compile("\\((\\d+)(?:\\s*,\\s*(\\d+))?\\)");

    private static final String SYSTEM_SCHEMA_FILTER =
            "n.nspname NOT IN ('pg_catalog','information_schema') "
                    + "AND n.nspname NOT LIKE 'pg\\_toast%' ESCAPE '\\' "
                    + "AND n.nspname NOT LIKE 'pg\\_temp%' ESCAPE '\\'";

    @Override
    public DbType dbType() {
        return DbType.POSTGRESQL;
    }

    @Override
    public String serverVersion(Connection conn) throws SQLException {
        String version = MetaSupport.queryString(conn, "SELECT version()");
        if (version != null && !version.isBlank()) {
            return MetaSupport.firstLine(version);
        }
        return conn.getMetaData().getDatabaseProductName() + " "
                + conn.getMetaData().getDatabaseProductVersion();
    }

    @Override
    public List<String> listSchemas(Connection conn) throws SQLException {
        String sql = "SELECT n.nspname AS schema_name FROM pg_catalog.pg_namespace n "
                + "WHERE " + SYSTEM_SCHEMA_FILTER + " ORDER BY n.nspname";
        return MetaSupport.queryStrings(conn, sql);
    }

    @Override
    public List<String> listDatabases(Connection conn) throws SQLException {
        String sql = "SELECT d.datname AS database_name FROM pg_catalog.pg_database d "
                + "WHERE d.datallowconn AND NOT d.datistemplate ORDER BY d.datname";
        return MetaSupport.queryStrings(conn, sql);
    }

    @Override
    public List<TableName> listTables(Connection conn) throws SQLException {
        String sql = "SELECT n.nspname AS schema_name, c.relname AS table_name, "
                + "CASE c.relkind WHEN 'r' THEN 'TABLE' WHEN 'p' THEN 'TABLE' "
                + "WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW' "
                + "WHEN 'f' THEN 'TABLE' END AS table_type "
                + "FROM pg_catalog.pg_class c "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE c.relkind IN ('r','p','v','m','f') AND " + SYSTEM_SCHEMA_FILTER
                + " ORDER BY n.nspname, c.relname";
        List<TableName> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new TableName(rs.getString("schema_name"), rs.getString("table_name"),
                        rs.getString("table_type")));
            }
        }
        return out;
    }

    @Override
    public TableDef readTable(Connection conn, String schema, String name) throws SQLException {
        String schemaName = MetaSupport.trimToNull(schema);
        String tableName = MetaSupport.trimToNull(name);
        if (schemaName == null || tableName == null) {
            return null;
        }
        RelationInfo info = findRelation(conn, schemaName, tableName);
        if (info == null) {
            log.debug("表/视图不存在: {}.{}", schemaName, tableName);
            return null;
        }
        TableDef def = new TableDef();
        def.setSchema(info.schemaName());
        def.setName(info.tableName());
        def.setTableType(info.tableType());
        def.setComment(info.comment());
        def.setColumns(readColumns(conn, info.oid()));
        if (info.view()) {
            def.setIndexes(new ArrayList<>());
            def.setConstraints(new ArrayList<>());
            def.setDefinition(MetaSupport.splitLines(readViewDefinition(conn, info.oid())));
        } else {
            def.setIndexes(readIndexes(conn, info.oid()));
            def.setConstraints(readConstraints(conn, info.oid(), def.getColumns()));
            def.setDefinition(new ArrayList<>());
        }
        return def;
    }

    @Override
    public long estimateRowCount(Connection conn, String schema, String table) throws SQLException {
        String schemaName = MetaSupport.trimToNull(schema);
        String tableName = MetaSupport.trimToNull(table);
        if (schemaName == null || tableName == null) {
            return -1L;
        }
        // reltuples 是 ANALYZE/autoanalyze 维护的统计估算值；-1 表示从未统计过
        String sql = "SELECT c.reltuples::bigint AS reltuples FROM pg_catalog.pg_class c "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = ? AND c.relname = ?";
        try {
            long value = MetaSupport.queryLong(conn, sql, -1L, schemaName, tableName);
            return value < 0 ? -1L : value;
        } catch (SQLException e) {
            log.debug("读取 reltuples 失败: {}", e.getMessage());
            return -1L;
        }
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 表/视图/物化视图元信息。 */
    private record RelationInfo(long oid, String schemaName, String tableName,
                                String tableType, String comment) {
        boolean view() {
            return "VIEW".equals(tableType) || "MATERIALIZED VIEW".equals(tableType);
        }
    }

    private RelationInfo findRelation(Connection conn, String schema, String table) throws SQLException {
        String sql = "SELECT c.oid AS object_id, c.relname AS relname, c.relkind::text AS relkind, "
                + "n.nspname AS schema_name, "
                + "pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment "
                + "FROM pg_catalog.pg_class c "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = ? AND c.relname = ? "
                + "AND c.relkind IN ('r','p','v','m','f')";
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            String type = relationType(rs.getString("relkind"));
            return new RelationInfo(rs.getLong("object_id"), rs.getString("schema_name"),
                    rs.getString("relname"), type, MetaSupport.trimToNull(rs.getString("table_comment")));
        }
    }

    private static String relationType(String relkind) {
        String kind = MetaSupport.trimToNull(relkind);
        if (kind == null) {
            return "TABLE";
        }
        return switch (kind) {
            case "v" -> "VIEW";
            case "m" -> "MATERIALIZED VIEW";
            default -> "TABLE";
        };
    }

    private List<ColumnDef> readColumns(Connection conn, long objectId) throws SQLException {
        String sql = "SELECT a.attname AS column_name, a.attnum AS ordinal, "
                + "a.attnotnull AS not_null, "
                + "t.typname AS type_name, pg_catalog.format_type(a.atttypid, a.atttypmod) AS raw_type, "
                + "pg_catalog.pg_get_expr(ad.adbin, ad.adrelid) AS default_expression, "
                + "a.attidentity::text AS att_identity, a.attgenerated::text AS att_generated, "
                + "pg_catalog.col_description(a.attrelid, a.attnum) AS column_comment, "
                + "coll.collname AS collation_name "
                + "FROM pg_catalog.pg_attribute a "
                + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
                + "LEFT JOIN pg_catalog.pg_attrdef ad ON ad.adrelid = a.attrelid AND ad.adnum = a.attnum "
                + "LEFT JOIN pg_catalog.pg_collation coll ON coll.oid = a.attcollation "
                + "WHERE a.attrelid = ?::oid AND a.attnum > 0 AND NOT a.attisdropped "
                + "ORDER BY a.attnum";
        List<ColumnDef> columns = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                columns.add(toColumn(rs));
            }
        }
        return columns;
    }

    private ColumnDef toColumn(ResultSet rs) throws SQLException {
        String typeName = MetaSupport.trimToNull(rs.getString("type_name"));
        String rawType = MetaSupport.trimToNull(rs.getString("raw_type"));
        String dataType = pgDataType(typeName, rawType);
        String defaultExpression = MetaSupport.trimToNull(rs.getString("default_expression"));
        String identityKind = MetaSupport.upper(rs.getString("att_identity"));
        String generatedKind = MetaSupport.upper(rs.getString("att_generated"));
        boolean identity = identityKind != null;
        boolean computed = generatedKind != null;
        Modifiers modifiers = modifiers(rawType);
        Integer length = null;
        Integer precision = null;
        Integer scale = null;
        if (dataType != null) {
            String base = dataType.endsWith("[]") ? dataType.substring(0, dataType.length() - 2) : dataType;
            if ("VARCHAR".equals(base) || "CHAR".equals(base) || "BIT".equals(base) || "VARBIT".equals(base)) {
                length = modifiers.length();
            }
            if ("NUMERIC".equals(base) || "DECIMAL".equals(base)) {
                precision = modifiers.precision();
                scale = modifiers.scale();
            }
        }
        List<String> extras = new ArrayList<>();
        if (identity) {
            extras.add("a".equals(identityKind) ? "GENERATED ALWAYS AS IDENTITY"
                    : "GENERATED BY DEFAULT AS IDENTITY");
        }
        if (computed) {
            extras.add("GENERATED ALWAYS AS (" + (defaultExpression == null ? "" : defaultExpression) + ") STORED");
        }
        return ColumnDef.builder()
                .name(rs.getString("column_name"))
                .dataType(dataType)
                .rawType(rawType == null ? dataType : rawType)
                .ordinal(rs.getInt("ordinal"))
                .nullable(!rs.getBoolean("not_null"))
                .defaultValue(computed || identity ? null : MetaSupport.normalizeDefault(defaultExpression))
                .identity(identity)
                .computed(computed)
                .generatedExpression(computed ? MetaSupport.normalizeExpression(defaultExpression) : null)
                .comment(MetaSupport.trimToNull(rs.getString("column_comment")))
                .length(length)
                .precision(precision)
                .scale(scale)
                .collation(collation(rs.getString("collation_name")))
                .extra(MetaSupport.joinExtras(extras))
                .build();
    }

    /** 系统默认排序规则（collname=default）不作为列差异展示。 */
    private static String collation(String raw) {
        String coll = MetaSupport.trimToNull(raw);
        return "default".equalsIgnoreCase(coll) ? null : coll;
    }

    /**
     * 把 PostgreSQL 内部类型名 / format_type 结果映射为规范大写基类型。
     * <p>例如 {@code character varying(50)} → {@code VARCHAR}，{@code int4} → {@code INT}。
     */
    static String pgDataType(String typeName, String rawType) {
        String tn = MetaSupport.trimToNull(typeName);
        if (tn == null) {
            return null;
        }
        boolean array = tn.startsWith("_");
        String base = array ? tn.substring(1) : tn;
        String mapped = switch (base) {
            case "int2" -> "SMALLINT";
            case "int4" -> "INT";
            case "int8" -> "BIGINT";
            case "varchar" -> "VARCHAR";
            case "bpchar" -> "CHAR";
            case "numeric" -> "NUMERIC";
            case "bool" -> "BOOLEAN";
            case "float4" -> "REAL";
            case "float8" -> "DOUBLE PRECISION";
            case "text" -> "TEXT";
            case "bytea" -> "BYTEA";
            case "timestamptz" -> "TIMESTAMPTZ";
            case "timestamp" -> "TIMESTAMP";
            case "timetz" -> "TIMETZ";
            case "time" -> "TIME";
            case "date" -> "DATE";
            case "interval" -> "INTERVAL";
            case "uuid" -> "UUID";
            case "json" -> "JSON";
            case "jsonb" -> "JSONB";
            case "xml" -> "XML";
            case "money" -> "MONEY";
            case "char" -> "CHAR";
            default -> MetaSupport.upper(base);
        };
        if (mapped == null) {
            return null;
        }
        return array ? mapped + "[]" : mapped;
    }

    /** 类型修饰符：优先从 format_type 结果解析。 */
    private static Modifiers modifiers(String rawType) {
        Integer length = null;
        Integer precision = null;
        Integer scale = null;
        if (rawType != null) {
            Matcher m = TYPE_MODIFIER.matcher(rawType);
            if (m.find()) {
                length = parseInt(m.group(1));
                if (m.group(2) != null) {
                    precision = length;
                    scale = parseInt(m.group(2));
                    length = null;
                }
            }
        }
        return new Modifiers(length, precision, scale);
    }

    private static Integer parseInt(String s) {
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 列类型修饰符。 */
    private record Modifiers(Integer length, Integer precision, Integer scale) {
    }

    private List<IndexDef> readIndexes(Connection conn, long objectId) throws SQLException {
        String sql = "SELECT i.relname AS index_name, x.indisunique AS is_unique, "
                + "x.indisprimary AS is_primary, x.indisclustered AS is_clustered, "
                + "am.amname AS method, "
                + "CASE WHEN x.indpred IS NOT NULL "
                + "THEN pg_catalog.pg_get_expr(x.indpred, x.indrelid) END AS filter_expression, "
                + "pg_catalog.obj_description(i.oid, 'pg_class') AS index_comment, "
                + "k.ord::int AS ord, "
                + "a.attname AS column_name, "
                + "CASE WHEN a.attname IS NULL "
                + "THEN pg_catalog.pg_get_indexdef(x.indexrelid, k.ord::int, true) END AS expression, "
                + "CASE WHEN (x.indoption[(k.ord - 1)::int] & 1) <> 0 THEN true ELSE false END AS is_descending, "
                + "CASE WHEN k.ord > x.indnkeyatts THEN true ELSE false END AS is_included "
                + "FROM pg_catalog.pg_index x "
                + "JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid "
                + "JOIN pg_catalog.pg_am am ON am.oid = i.relam "
                + "CROSS JOIN LATERAL unnest(x.indkey) WITH ORDINALITY AS k(attnum, ord) "
                + "LEFT JOIN pg_catalog.pg_attribute a "
                + "  ON a.attrelid = x.indrelid AND a.attnum = k.attnum "
                + "WHERE x.indrelid = ?::oid "
                + "ORDER BY i.relname, k.ord";
        Map<String, IndexDef> indexes = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String indexName = rs.getString("index_name");
                IndexDef def = indexes.get(indexName);
                if (def == null) {
                    def = IndexDef.builder()
                            .name(indexName)
                            .unique(rs.getBoolean("is_unique"))
                            .primary(rs.getBoolean("is_primary"))
                            .clustered(rs.getBoolean("is_clustered"))
                            .method(MetaSupport.upper(rs.getString("method")))
                            .columns(new ArrayList<>())
                            .filter(MetaSupport.normalizeExpression(rs.getString("filter_expression")))
                            .comment(MetaSupport.trimToNull(rs.getString("index_comment")))
                            .extra(null)
                            .build();
                    indexes.put(indexName, def);
                }
                String column = MetaSupport.trimToNull(rs.getString("column_name"));
                if (column == null) {
                    column = MetaSupport.trimToNull(rs.getString("expression"));
                }
                if (column != null) {
                    def.getColumns().add(IndexColumn.builder()
                            .name(column)
                            .descending(rs.getBoolean("is_descending"))
                            .prefixLength(null)
                            .included(rs.getBoolean("is_included"))
                            .build());
                }
            }
        }
        return new ArrayList<>(indexes.values());
    }

    private List<ConstraintDef> readConstraints(Connection conn, long objectId, List<ColumnDef> columns)
            throws SQLException {
        String sql = "SELECT con.conname AS constraint_name, con.contype::text AS constraint_type, "
                + "con.condeferrable AS is_deferrable, con.condeferred AS initially_deferred, "
                + "con.convalidated AS is_validated, "
                + "con.confdeltype::text AS delete_action, con.confupdtype::text AS update_action, "
                + "pg_catalog.pg_get_expr(con.conbin, con.conrelid) AS check_expression, "
                + "rn.nspname AS ref_schema, rc.relname AS ref_table, "
                + "(SELECT array_agg(a.attname ORDER BY k.ord) "
                + "  FROM unnest(con.conkey) WITH ORDINALITY AS k(attnum, ord) "
                + "  JOIN pg_catalog.pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.attnum) "
                + "  AS column_names, "
                + "(SELECT array_agg(a.attname ORDER BY k.ord) "
                + "  FROM unnest(con.confkey) WITH ORDINALITY AS k(attnum, ord) "
                + "  JOIN pg_catalog.pg_attribute a ON a.attrelid = con.confrelid AND a.attnum = k.attnum) "
                + "  AS ref_column_names "
                + "FROM pg_catalog.pg_constraint con "
                + "LEFT JOIN pg_catalog.pg_class rc ON rc.oid = con.confrelid "
                + "LEFT JOIN pg_catalog.pg_namespace rn ON rn.oid = rc.relnamespace "
                + "WHERE con.conrelid = ?::oid AND con.contype IN ('p','u','f','c') "
                + "ORDER BY con.contype, con.conname";
        List<ConstraintDef> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String contype = MetaSupport.trimToNull(rs.getString("constraint_type"));
                ConstraintType type = switch (contype == null ? "" : contype) {
                    case "p" -> ConstraintType.PRIMARY_KEY;
                    case "u" -> ConstraintType.UNIQUE;
                    case "f" -> ConstraintType.FOREIGN_KEY;
                    case "c" -> ConstraintType.CHECK;
                    default -> null;
                };
                if (type == null) {
                    continue;
                }
                List<String> extras = new ArrayList<>();
                if (!rs.getBoolean("is_validated")) {
                    extras.add("NOT VALID");
                }
                ConstraintDef.ConstraintDefBuilder builder = ConstraintDef.builder()
                        .name(rs.getString("constraint_name"))
                        .type(type)
                        .columns(stringArray(rs.getArray("column_names")))
                        .refColumns(new ArrayList<>())
                        .deferrable(rs.getBoolean("is_deferrable"))
                        .initiallyDeferred(rs.getBoolean("initially_deferred"))
                        .comment(MetaSupport.joinExtras(extras));
                if (type == ConstraintType.FOREIGN_KEY) {
                    builder.refSchema(MetaSupport.trimToNull(rs.getString("ref_schema")))
                            .refTable(MetaSupport.trimToNull(rs.getString("ref_table")))
                            .refColumns(stringArray(rs.getArray("ref_column_names")))
                            .onDelete(MetaSupport.pgReferenceAction(rs.getString("delete_action")))
                            .onUpdate(MetaSupport.pgReferenceAction(rs.getString("update_action")));
                } else if (type == ConstraintType.CHECK) {
                    String expression = rs.getString("check_expression");
                    if (expression == null) {
                        // 兜底：从 pg_get_constraintdef 里取 CHECK (...) 部分
                        expression = MetaSupport.queryString(conn,
                                "SELECT pg_catalog.pg_get_constraintdef(con.oid) FROM pg_catalog.pg_constraint con "
                                        + "WHERE con.conname = ? AND con.conrelid = ?::oid",
                                rs.getString("constraint_name"), objectId);
                        if (expression != null) {
                            int idx = expression.indexOf("CHECK");
                            if (idx >= 0) {
                                expression = expression.substring(idx + 5);
                            }
                        }
                    }
                    builder.expression(MetaSupport.normalizeExpression(expression));
                }
                out.add(builder.build());
            }
        }
        out.addAll(defaultConstraints(columns));
        return out;
    }

    /** PostgreSQL 的 DEFAULT 不是约束对象，由列默认值合成。 */
    private static List<ConstraintDef> defaultConstraints(List<ColumnDef> columns) {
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

    private String readViewDefinition(Connection conn, long objectId) throws SQLException {
        String sql = "SELECT pg_catalog.pg_get_viewdef(?::oid, true) AS view_definition";
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? MetaSupport.readLongText(rs, "view_definition") : null;
        }
    }

    /** 读取 PostgreSQL 文本数组列（pg_constraint.conkey 聚合结果）。 */
    private static List<String> stringArray(Array array) throws SQLException {
        List<String> out = new ArrayList<>();
        if (array == null) {
            return out;
        }
        Object raw = array.getArray();
        if (raw instanceof Object[] values) {
            for (Object value : values) {
                String s = MetaSupport.trimToNull(value == null ? null : value.toString());
                if (s != null) {
                    out.add(s);
                }
            }
        }
        return out;
    }
}
