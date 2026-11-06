package com.dbm.metadata;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 * Oracle 元数据读取器：基于 ALL_* 数据字典视图。
 * <p>
 * Oracle 没有“当前库”概念，schema 即 owner；未显式给出 schema 时取会话的
 * {@code CURRENT_SCHEMA}。所有字典查询都是参数化 SELECT，标识符来自数据字典本身，
 * 不拼接用户输入。Oracle 的默认值/虚拟列表达式存放在 LONG 列 {@code DATA_DEFAULT}，
 * 统一通过 {@link MetaSupport#readLongText} 读取。
 */
@Slf4j
@Component
public class OracleDialectReader implements DialectReader {

    /** Oracle 维护的系统 schema，不作为用户对象列出。 */
    private static final String SYSTEM_OWNERS = "'SYS','SYSTEM','OUTLN','DIP','ORACLE_OCM','DBSNMP',"
            + "'APPQOSSYS','WMSYS','XDB','CTXSYS','ANONYMOUS','XS$NULL','MDSYS','OLAPSYS',"
            + "'ORDDATA','ORDPLUGINS','ORDSYS','SI_INFORMTN_SCHEMA','LBACSYS','DVSYS','DVF',"
            + "'AUDSYS','OJVMSYS','GSMADMIN_INTERNAL','GSMCATUSER','GSMROOTUSER','GSMUSER',"
            + "'SYSBACKUP','SYSDG','SYSKM','SYSRAC','SYS$UMF','DBSFWUSER',"
            + "'REMOTE_SCHEDULER_AGENT','GGSYS','PUBLIC','APEX_PUBLIC_USER'";

    @Override
    public DbType dbType() {
        return DbType.ORACLE;
    }

    @Override
    public String serverVersion(Connection conn) throws SQLException {
        try {
            String banner = MetaSupport.queryString(conn,
                    "SELECT banner FROM v$version WHERE ROWNUM = 1");
            if (banner != null && !banner.isBlank()) {
                return MetaSupport.firstLine(banner);
            }
        } catch (SQLException e) {
            log.debug("v$version 不可访问，尝试 product_component_version: {}", e.getMessage());
        }
        try {
            String version = MetaSupport.queryString(conn,
                    "SELECT version FROM product_component_version "
                            + "WHERE product LIKE 'Oracle%' AND ROWNUM = 1");
            if (version != null && !version.isBlank()) {
                return version.trim();
            }
        } catch (SQLException e) {
            log.debug("product_component_version 不可访问: {}", e.getMessage());
        }
        return conn.getMetaData().getDatabaseProductName() + " "
                + conn.getMetaData().getDatabaseProductVersion();
    }

    @Override
    public List<String> listSchemas(Connection conn) throws SQLException {
        String sql = "SELECT owner FROM (SELECT owner FROM all_tables "
                + "UNION SELECT owner FROM all_views) "
                + "WHERE owner NOT IN (" + SYSTEM_OWNERS + ") ORDER BY owner";
        return MetaSupport.queryStrings(conn, sql);
    }

    @Override
    public List<String> listDatabases(Connection conn) throws SQLException {
        // Oracle 单实例内 database 与 schema 无法一一对应，按契约返回可访问的用户 schema
        return listSchemas(conn);
    }

    @Override
    public List<TableName> listTables(Connection conn) throws SQLException {
        String sql = "SELECT owner, object_name, object_type FROM ("
                + "SELECT owner AS owner, table_name AS object_name, 'TABLE' AS object_type "
                + "FROM all_tables WHERE owner NOT IN (" + SYSTEM_OWNERS + ") "
                + "AND table_name NOT LIKE 'BIN$%' "
                + "UNION ALL "
                + "SELECT owner AS owner, view_name AS object_name, 'VIEW' AS object_type "
                + "FROM all_views WHERE owner NOT IN (" + SYSTEM_OWNERS + ")) "
                + "ORDER BY owner, object_name";
        List<TableName> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new TableName(rs.getString("owner"), rs.getString("object_name"),
                        rs.getString("object_type")));
            }
        }
        return out;
    }

    @Override
    public TableDef readTable(Connection conn, String schema, String name) throws SQLException {
        String owner = resolveSchema(conn, schema);
        String tableName = MetaSupport.trimToNull(name);
        if (owner == null || tableName == null) {
            return null;
        }
        String objectType = findObjectType(conn, owner, tableName);
        if (objectType == null) {
            log.debug("表/视图不存在: {}.{}", owner, tableName);
            return null;
        }
        boolean view = "VIEW".equals(objectType);
        TableDef def = new TableDef();
        def.setSchema(owner.toUpperCase(Locale.ROOT));
        def.setName(tableName.toUpperCase(Locale.ROOT));
        def.setTableType(objectType);
        def.setComment(readTableComment(conn, owner, tableName));
        def.setColumns(readColumns(conn, owner, tableName));
        if (view) {
            def.setIndexes(new ArrayList<>());
            def.setConstraints(new ArrayList<>());
            def.setDefinition(MetaSupport.splitLines(readViewText(conn, owner, tableName)));
        } else {
            def.setIndexes(readIndexes(conn, owner, tableName));
            def.setConstraints(readConstraints(conn, owner, tableName, def.getColumns()));
            def.setDefinition(new ArrayList<>());
        }
        return def;
    }

    @Override
    public long estimateRowCount(Connection conn, String schema, String table) throws SQLException {
        String owner = resolveSchema(conn, schema);
        String tableName = MetaSupport.trimToNull(table);
        if (owner == null || tableName == null) {
            return -1L;
        }
        // ALL_TABLES.NUM_ROWS 是统计信息估算值；绝不执行 COUNT(*)
        String sql = "SELECT num_rows FROM all_tables WHERE owner = UPPER(?) AND table_name = UPPER(?)";
        try {
            long value = MetaSupport.queryLong(conn, sql, -1L, owner, tableName);
            return value < 0 ? -1L : value;
        } catch (SQLException e) {
            log.debug("读取 ALL_TABLES.NUM_ROWS 失败: {}", e.getMessage());
            return -1L;
        }
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 解析 schema：显式 owner 优先，否则取会话当前 schema，再退回连接用户。 */
    private static String resolveSchema(Connection conn, String schema) {
        String explicit = MetaSupport.upper(schema);
        if (explicit != null) {
            return explicit;
        }
        try {
            String current = MetaSupport.queryString(conn,
                    "SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM dual");
            String value = MetaSupport.upper(current);
            if (value != null) {
                return value;
            }
        } catch (SQLException e) {
            log.debug("读取 CURRENT_SCHEMA 失败: {}", e.getMessage());
        }
        try {
            return MetaSupport.upper(MetaSupport.queryString(conn, "SELECT USER FROM dual"));
        } catch (SQLException e) {
            log.debug("读取 USER 失败: {}", e.getMessage());
            return null;
        }
    }

    /** 对象类型：TABLE / VIEW；不存在返回 null。 */
    private String findObjectType(Connection conn, String owner, String table) throws SQLException {
        String sql = "SELECT object_type FROM ("
                + "SELECT 'TABLE' AS object_type FROM all_tables "
                + "WHERE owner = UPPER(?) AND table_name = UPPER(?) "
                + "UNION ALL "
                + "SELECT 'VIEW' AS object_type FROM all_views "
                + "WHERE owner = UPPER(?) AND table_name = UPPER(?))";
        List<String> types = MetaSupport.queryStrings(conn, sql, owner, table, owner, table);
        return types.isEmpty() ? null : types.get(0);
    }

    private String readTableComment(Connection conn, String owner, String table) throws SQLException {
        String sql = "SELECT comments FROM all_tab_comments "
                + "WHERE owner = UPPER(?) AND table_name = UPPER(?)";
        return MetaSupport.trimToNull(MetaSupport.queryString(conn, sql, owner, table));
    }

    /**
     * 读取列定义。为兼容旧版本字典，{@code virtual_column} / {@code collation} /
     * {@code default_on_null} 都是可选列：查询失败时逐级降级重试。
     */
    private List<ColumnDef> readColumns(Connection conn, String owner, String table) throws SQLException {
        try {
            return queryColumns(conn, owner, table, true, true, true);
        } catch (SQLException e) {
            log.debug("ALL_TAB_COLUMNS 带 collation/virtual_column/default_on_null 查询失败，降级重试: {}",
                    e.getMessage());
        }
        try {
            return queryColumns(conn, owner, table, true, true, false);
        } catch (SQLException e) {
            log.debug("ALL_TAB_COLUMNS 带 collation 查询失败，降级重试: {}", e.getMessage());
        }
        try {
            return queryColumns(conn, owner, table, true, false, false);
        } catch (SQLException e) {
            log.debug("ALL_TAB_COLUMNS 带 virtual_column 查询失败，降级重试: {}", e.getMessage());
        }
        return queryColumns(conn, owner, table, false, false, false);
    }

    private List<ColumnDef> queryColumns(Connection conn, String owner, String table,
                                         boolean withVirtual, boolean withCollation,
                                         boolean withDefaultOnNull) throws SQLException {
        Map<String, String> comments = readColumnComments(conn, owner, table);
        Map<String, IdentityInfo> identities = readIdentityColumns(conn, owner, table);
        String sql = "SELECT column_name AS column_name, column_id AS ordinal, "
                + "data_type AS data_type, data_type_owner AS data_type_owner, "
                + "data_length AS data_length, char_length AS char_length, char_used AS char_used, "
                + "data_precision AS data_precision, data_scale AS data_scale, "
                + "nullable AS nullable, "
                + (withVirtual ? "virtual_column AS virtual_column, " : "")
                + (withCollation ? "collation AS collation, " : "")
                + (withDefaultOnNull ? "default_on_null AS default_on_null, " : "")
                + "data_default AS data_default "
                + "FROM all_tab_columns WHERE owner = UPPER(?) AND table_name = UPPER(?) "
                + "ORDER BY column_id";
        List<ColumnDef> columns = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, owner, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String columnName = rs.getString("column_name");
                String dataTypeRaw = rs.getString("data_type");
                String typeOwner = MetaSupport.trimToNull(rs.getString("data_type_owner"));
                String dataType = oracleDataType(dataTypeRaw);
                boolean virtual = withVirtual && "YES".equalsIgnoreCase(rs.getString("virtual_column"));
                String defaultText = MetaSupport.readLongText(rs, "data_default");
                Integer charLength = MetaSupport.intOrNull(rs, "char_length");
                String charUsed = MetaSupport.upper(rs.getString("char_used"));
                Integer precision = MetaSupport.intOrNull(rs, "data_precision");
                Integer scale = MetaSupport.intOrNull(rs, "data_scale");
                long dataLength = rs.getLong("data_length");
                IdentityInfo identity = identities.get(columnName);
                boolean defaultOnNull = withDefaultOnNull
                        && "YES".equalsIgnoreCase(rs.getString("default_on_null"));
                String collation = withCollation ? MetaSupport.trimToNull(rs.getString("collation")) : null;
                String rawType = oracleRawType(dataTypeRaw, typeOwner, dataLength, charLength,
                        charUsed, precision, scale);
                List<String> extras = new ArrayList<>();
                if (identity != null) {
                    extras.add(identity.label());
                }
                if (virtual) {
                    extras.add("VIRTUAL");
                }
                if (defaultOnNull) {
                    extras.add("DEFAULT ON NULL");
                }
                if (typeOwner != null) {
                    extras.add("USER TYPE " + typeOwner + "." + dataType);
                }
                columns.add(ColumnDef.builder()
                        .name(columnName)
                        .dataType(dataType)
                        .rawType(rawType)
                        .ordinal(rs.getInt("ordinal"))
                        .nullable("Y".equalsIgnoreCase(rs.getString("nullable")))
                        .defaultValue(virtual || identity != null
                                ? null : MetaSupport.normalizeDefault(defaultText))
                        .identity(identity != null)
                        .computed(virtual)
                        .generatedExpression(virtual ? MetaSupport.normalizeExpression(defaultText) : null)
                        .comment(comments.get(columnName))
                        .length(columnLength(dataType, dataLength, charLength, charUsed))
                        .precision(isNumeric(dataType) ? precision : null)
                        .scale(isNumeric(dataType) ? scale : null)
                        .collation(collation)
                        .extra(MetaSupport.joinExtras(extras))
                        .build());
            }
        }
        return columns;
    }

    /** 列注释：一次查询整表，避免每列一次往返。 */
    private Map<String, String> readColumnComments(Connection conn, String owner, String table)
            throws SQLException {
        String sql = "SELECT column_name, comments FROM all_col_comments "
                + "WHERE owner = UPPER(?) AND table_name = UPPER(?)";
        Map<String, String> out = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, owner, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String comment = MetaSupport.trimToNull(rs.getString("comments"));
                if (comment != null) {
                    out.put(rs.getString("column_name"), comment);
                }
            }
        }
        return out;
    }

    /** Oracle 12c+ 的标识列信息；旧版本没有该字典视图时按无标识列处理。 */
    private Map<String, IdentityInfo> readIdentityColumns(Connection conn, String owner, String table)
            throws SQLException {
        String sql = "SELECT column_name, generation_type, identity_options "
                + "FROM all_tab_identity_cols WHERE owner = UPPER(?) AND table_name = UPPER(?)";
        Map<String, IdentityInfo> out = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, owner, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String generation = MetaSupport.upper(rs.getString("generation_type"));
                String options = MetaSupport.trimToNull(MetaSupport.readLongText(rs, "identity_options"));
                out.put(rs.getString("column_name"), new IdentityInfo(generation, options));
            }
        } catch (SQLException e) {
            // 11g 及更早版本没有 ALL_TAB_IDENTITY_COLS
            log.debug("ALL_TAB_IDENTITY_COLS 不可用，按无标识列处理: {}", e.getMessage());
        }
        return out;
    }

    /** 标识列信息。 */
    private record IdentityInfo(String generationType, String options) {
        String label() {
            String base = "ALWAYS".equals(generationType) || "ALWAYS".equalsIgnoreCase(generationType)
                    ? "GENERATED ALWAYS AS IDENTITY" : "GENERATED BY DEFAULT AS IDENTITY";
            return options == null ? base : base + " (" + options + ")";
        }
    }

    /** Oracle 数据字典里的 DATA_TYPE 规范化：去掉精度/时区等修饰，保留基类型。 */
    static String oracleDataType(String dataType) {
        String base = MetaSupport.removeParenGroups(dataType);
        return MetaSupport.upper(base);
    }

    /** 是否为数值类型（precision/scale 只对这些类型有意义）。 */
    private static boolean isNumeric(String dataType) {
        return "NUMBER".equals(dataType) || "FLOAT".equals(dataType);
    }

    /**
     * 还原 Oracle 列声明类型（rawType）：
     * {@code varchar2(50)}、{@code number(12,2)}、{@code timestamp(6)} 等。
     */
    static String oracleRawType(String dataType, String typeOwner, long dataLength,
                                Integer charLength, String charUsed, Integer precision, Integer scale) {
        String raw = MetaSupport.trimToNull(dataType);
        if (raw == null) {
            return null;
        }
        String base = oracleDataType(raw);
        if (base == null) {
            return raw;
        }
        if (typeOwner != null) {
            return typeOwner + "." + raw;
        }
        if (charType(base)) {
            long len = charLength != null ? charLength : dataLength;
            String suffix = "C".equalsIgnoreCase(charUsed) ? " CHAR" : " BYTE";
            return base + "(" + len + suffix + ")";
        }
        if ("NUMBER".equals(base)) {
            if (precision == null) {
                return "NUMBER";
            }
            return "NUMBER(" + precision + "," + (scale == null ? 0 : scale) + ")";
        }
        if ("FLOAT".equals(base)) {
            return precision == null ? "FLOAT" : "FLOAT(" + precision + ")";
        }
        if ("RAW".equals(base)) {
            return "RAW(" + dataLength + ")";
        }
        if (raw.toUpperCase(Locale.ROOT).startsWith("TIMESTAMP")
                || raw.toUpperCase(Locale.ROOT).startsWith("INTERVAL")) {
            return raw;
        }
        return raw;
    }

    /** Oracle 字符/二进制类型。 */
    private static boolean charType(String base) {
        return switch (base) {
            case "VARCHAR2", "NVARCHAR2", "CHAR", "NCHAR" -> true;
            default -> false;
        };
    }

    /** 字符类型长度：字符语义用 CHAR_LENGTH，字节语义用 DATA_LENGTH。 */
    private static Integer columnLength(String dataType, long dataLength,
                                        Integer charLength, String charUsed) {
        if (dataType == null) {
            return null;
        }
        if ("RAW".equals(dataType)) {
            return (int) Math.min(dataLength, Integer.MAX_VALUE);
        }
        if (!charType(dataType)) {
            return null;
        }
        long len = "C".equalsIgnoreCase(charUsed) && charLength != null ? charLength : dataLength;
        return len < 0 || len > Integer.MAX_VALUE ? null : (int) len;
    }

    private String readViewText(Connection conn, String owner, String table) throws SQLException {
        String sql = "SELECT text FROM all_views WHERE owner = UPPER(?) AND view_name = UPPER(?)";
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, owner, table);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? MetaSupport.readLongText(rs, "text") : null;
        }
    }

    private List<IndexDef> readIndexes(Connection conn, String owner, String table) throws SQLException {
        String sql = "SELECT i.index_name AS index_name, i.uniqueness AS uniqueness, "
                + "i.index_type AS index_type, i.compression AS compression, i.status AS status, "
                + "CASE WHEN pk.constraint_type = 'P' THEN 'Y' ELSE 'N' END AS primary_flag, "
                + "ic.column_position AS column_position, ic.column_name AS column_name, "
                + "ic.descend AS descend, e.column_expression AS column_expression "
                + "FROM all_indexes i "
                + "LEFT JOIN all_constraints pk ON pk.owner = i.table_owner "
                + "  AND pk.table_name = i.table_name AND pk.constraint_type = 'P' "
                + "  AND pk.index_name = i.index_name "
                + "LEFT JOIN all_ind_columns ic ON ic.index_owner = i.owner "
                + "  AND ic.index_name = i.index_name AND ic.table_name = i.table_name "
                + "LEFT JOIN all_ind_expressions e ON e.index_owner = i.owner "
                + "  AND e.index_name = i.index_name AND e.table_name = i.table_name "
                + "  AND e.column_position = ic.column_position "
                + "WHERE i.table_owner = UPPER(?) AND i.table_name = UPPER(?) "
                + "  AND i.index_type <> 'LOB' "
                + "ORDER BY i.index_name, ic.column_position";
        Map<String, IndexDef> indexes = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, owner, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String indexName = rs.getString("index_name");
                IndexDef def = indexes.get(indexName);
                if (def == null) {
                    List<String> extras = new ArrayList<>();
                    if ("ENABLED".equalsIgnoreCase(rs.getString("compression"))) {
                        extras.add("COMPRESS");
                    }
                    if ("UNUSABLE".equalsIgnoreCase(rs.getString("status"))) {
                        extras.add("UNUSABLE");
                    }
                    def = IndexDef.builder()
                            .name(indexName)
                            .unique("UNIQUE".equalsIgnoreCase(rs.getString("uniqueness")))
                            .primary("Y".equalsIgnoreCase(rs.getString("primary_flag")))
                            .clustered(false)
                            .method(indexMethod(rs.getString("index_type")))
                            .columns(new ArrayList<>())
                            .filter(null)
                            .comment(null)
                            .extra(MetaSupport.joinExtras(extras))
                            .build();
                    indexes.put(indexName, def);
                }
                String column = MetaSupport.trimToNull(rs.getString("column_name"));
                if (rs.getObject("column_position") != null) {
                    String expression = MetaSupport.trimToNull(rs.getString("column_expression"));
                    if (expression != null) {
                        column = expression;
                    }
                    if (column != null) {
                        def.getColumns().add(IndexColumn.builder()
                                .name(column)
                                .descending("DESC".equalsIgnoreCase(rs.getString("descend")))
                                .prefixLength(null)
                                .included(false)
                                .build());
                    }
                }
            }
        }
        return new ArrayList<>(indexes.values());
    }

    /** Oracle INDEX_TYPE → 统一索引方法名。 */
    static String indexMethod(String indexType) {
        String type = MetaSupport.upper(indexType);
        if (type == null) {
            return null;
        }
        return switch (type) {
            case "NORMAL", "FUNCTION-BASED NORMAL", "IOT - TOP", "CLUSTER" -> "BTREE";
            case "BITMAP", "FUNCTION-BASED BITMAP" -> "BITMAP";
            default -> type;
        };
    }

    private List<ConstraintDef> readConstraints(Connection conn, String owner, String table,
                                               List<ColumnDef> columns) throws SQLException {
        Map<String, List<String>> constraintColumns = readConstraintColumns(conn, owner, table);
        String sql = "SELECT c.constraint_name AS constraint_name, c.constraint_type AS constraint_type, "
                + "c.search_condition AS search_condition, c.delete_rule AS delete_rule, "
                + "c.update_rule AS update_rule, c.deferrable AS deferrable, c.deferred AS deferred, "
                + "c.status AS status, c.r_owner AS ref_owner, c.r_constraint_name AS ref_constraint, "
                + "rc.table_name AS ref_table "
                + "FROM all_constraints c "
                + "LEFT JOIN all_constraints rc ON rc.owner = c.r_owner "
                + "  AND rc.constraint_name = c.r_constraint_name "
                + "WHERE c.owner = UPPER(?) AND c.table_name = UPPER(?) "
                + "  AND c.constraint_type IN ('P','U','R','C') "
                + "ORDER BY c.constraint_type, c.constraint_name";
        List<ConstraintDef> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, owner, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String name = rs.getString("constraint_name");
                String constraintType = MetaSupport.upper(rs.getString("constraint_type"));
                ConstraintType type = switch (constraintType == null ? "" : constraintType) {
                    case "P" -> ConstraintType.PRIMARY_KEY;
                    case "U" -> ConstraintType.UNIQUE;
                    case "R" -> ConstraintType.FOREIGN_KEY;
                    case "C" -> ConstraintType.CHECK;
                    default -> null;
                };
                if (type == null) {
                    continue;
                }
                List<String> extras = new ArrayList<>();
                if ("DISABLED".equalsIgnoreCase(rs.getString("status"))) {
                    extras.add("DISABLED");
                }
                ConstraintDef.ConstraintDefBuilder builder = ConstraintDef.builder()
                        .name(name)
                        .type(type)
                        .columns(new ArrayList<>(constraintColumns.getOrDefault(name, List.of())))
                        .refColumns(new ArrayList<>())
                        .deferrable("DEFERRABLE".equalsIgnoreCase(rs.getString("deferrable")))
                        .initiallyDeferred("DEFERRED".equalsIgnoreCase(rs.getString("deferred")))
                        .comment(MetaSupport.joinExtras(extras));
                if (type == ConstraintType.FOREIGN_KEY) {
                    String refOwner = MetaSupport.upper(rs.getString("ref_owner"));
                    String refConstraint = rs.getString("ref_constraint");
                    builder.refSchema(refOwner)
                            .refTable(MetaSupport.upper(rs.getString("ref_table")))
                            .refColumns(new ArrayList<>(readReferencedColumns(
                                    conn, refOwner, refConstraint)))
                            .onDelete(MetaSupport.referenceAction(rs.getString("delete_rule")))
                            .onUpdate(MetaSupport.referenceAction(rs.getString("update_rule")));
                } else if (type == ConstraintType.CHECK) {
                    builder.expression(MetaSupport.normalizeExpression(
                            MetaSupport.readLongText(rs, "search_condition")));
                }
                out.add(builder.build());
            }
        }
        out.addAll(readDefaultConstraints(columns));
        return out;
    }

    /** 约束涉及的列（一次查询整表，按约束名分组）。 */
    private Map<String, List<String>> readConstraintColumns(Connection conn, String owner, String table)
            throws SQLException {
        String sql = "SELECT constraint_name, column_name FROM all_cons_columns "
                + "WHERE owner = UPPER(?) AND table_name = UPPER(?) ORDER BY constraint_name, position";
        Map<String, List<String>> out = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, owner, table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.computeIfAbsent(rs.getString("constraint_name"), k -> new ArrayList<>())
                        .add(rs.getString("column_name"));
            }
        }
        return out;
    }

    /** 外键引用列（按引用约束的列顺序）。 */
    private List<String> readReferencedColumns(Connection conn, String refOwner, String refConstraint)
            throws SQLException {
        String sql = "SELECT column_name FROM all_cons_columns "
                + "WHERE owner = ? AND constraint_name = ? ORDER BY position";
        return MetaSupport.queryStrings(conn, sql, refOwner, refConstraint);
    }

    /** Oracle 的 DEFAULT 不是约束对象，由列默认值合成。 */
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
}
