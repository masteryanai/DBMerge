package com.dbm.metadata;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.TableDef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SQL Server 元数据读取器。
 * <p>
 * 全部基于 {@code sys.*} 目录视图，只发 SELECT，不做任何 DDL/DML。
 * 主键 / 唯一约束对应的索引会同时出现在 {@code indexes} 与 {@code constraints} 中：
 * 前者用于索引差异比较，后者用于约束差异比较。
 */
@Slf4j
@Component
public class SqlServerDialectReader implements DialectReader {

    /** SQL Server 的默认 schema。 */
    static final String DEFAULT_SCHEMA = "dbo";

    @Override
    public DbType dbType() {
        return DbType.SQLSERVER;
    }

    @Override
    public String serverVersion(Connection conn) throws SQLException {
        String version = null;
        try {
            version = MetaSupport.queryString(conn, "SELECT @@VERSION");
        } catch (SQLException e) {
            log.debug("读取 @@VERSION 失败: {}", e.getMessage());
        }
        if (version != null && !version.isBlank()) {
            return MetaSupport.firstLine(version);
        }
        return conn.getMetaData().getDatabaseProductName() + " "
                + conn.getMetaData().getDatabaseProductVersion();
    }

    @Override
    public List<String> listSchemas(Connection conn) throws SQLException {
        String sql = "SELECT DISTINCT s.name FROM sys.schemas s "
                + "JOIN sys.objects o ON o.schema_id = s.schema_id "
                + "WHERE o.is_ms_shipped = 0 AND o.type IN ('U','V') "
                + "AND s.name NOT IN ('sys','INFORMATION_SCHEMA') ORDER BY s.name";
        return MetaSupport.queryStrings(conn, sql);
    }

    @Override
    public List<String> listDatabases(Connection conn) throws SQLException {
        String sql = "SELECT name FROM sys.databases WHERE state = 0 "
                + "AND name NOT IN ('master','tempdb','model','msdb') ORDER BY name";
        return MetaSupport.queryStrings(conn, sql);
    }

    @Override
    public List<TableName> listTables(Connection conn) throws SQLException {
        String sql = "SELECT s.name AS schema_name, o.name AS object_name, "
                + "CASE WHEN RTRIM(o.type) = 'V' THEN 'VIEW' ELSE 'TABLE' END AS object_type "
                + "FROM sys.objects o JOIN sys.schemas s ON s.schema_id = o.schema_id "
                + "WHERE o.is_ms_shipped = 0 AND o.type IN ('U','V') "
                + "AND s.name NOT IN ('sys','INFORMATION_SCHEMA') "
                + "ORDER BY s.name, o.name";
        List<TableName> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new TableName(rs.getString("schema_name"),
                        rs.getString("object_name"), rs.getString("object_type")));
            }
        }
        return out;
    }

    @Override
    public TableDef readTable(Connection conn, String schema, String name) throws SQLException {
        String schemaName = blankToDefaultSchema(schema);
        String tableName = name == null ? null : name.trim();
        if (tableName == null || tableName.isEmpty()) {
            return null;
        }
        ObjectInfo info = findObject(conn, schemaName, tableName);
        if (info == null) {
            log.debug("表/视图不存在: {}.{}", schemaName, tableName);
            return null;
        }
        TableDef def = new TableDef();
        def.setSchema(info.schemaName());
        def.setName(info.objectName());
        def.setTableType(info.view() ? "VIEW" : "TABLE");
        def.setComment(info.comment());
        def.setColumns(readColumns(conn, info.objectId()));
        // 索引视图也可能有索引，统一读取；非索引视图返回空表。
        def.setIndexes(readIndexes(conn, info.objectId()));
        def.setConstraints(info.view() ? new ArrayList<>() : readConstraints(conn, info.objectId()));
        def.setDefinition(info.view()
                ? MetaSupport.splitLines(readViewDefinition(conn, info.objectId()))
                : new ArrayList<>());
        return def;
    }

    @Override
    public long estimateRowCount(Connection conn, String schema, String table) throws SQLException {
        String schemaName = blankToDefaultSchema(schema);
        String tableName = table == null ? null : table.trim();
        if (tableName == null || tableName.isEmpty()) {
            return -1L;
        }
        // 首选分区统计信息；个别权限受限的库退回到 sys.partitions。
        try {
            String sql = "SELECT COALESCE(SUM(ps.row_count), -1) FROM sys.dm_db_partition_stats ps "
                    + "JOIN sys.objects o ON o.object_id = ps.object_id "
                    + "JOIN sys.schemas s ON s.schema_id = o.schema_id "
                    + "WHERE s.name = ? AND o.name = ? AND ps.index_id IN (0, 1)";
            return MetaSupport.queryLong(conn, sql, -1L, schemaName, tableName);
        } catch (SQLException e) {
            log.debug("dm_db_partition_stats 读取行数失败，尝试 sys.partitions: {}", e.getMessage());
        }
        try {
            String sql = "SELECT COALESCE(SUM(p.rows), -1) FROM sys.partitions p "
                    + "JOIN sys.objects o ON o.object_id = p.object_id "
                    + "JOIN sys.schemas s ON s.schema_id = o.schema_id "
                    + "WHERE s.name = ? AND o.name = ? AND p.index_id IN (0, 1)";
            return MetaSupport.queryLong(conn, sql, -1L, schemaName, tableName);
        } catch (SQLException e) {
            log.debug("sys.partitions 读取行数失败: {}", e.getMessage());
            return -1L;
        }
    }

    private static String blankToDefaultSchema(String schema) {
        return schema == null || schema.isBlank() ? DEFAULT_SCHEMA : schema.trim();
    }

    /** SQL Server 对象（表或视图）及其表级注释。 */
    private record ObjectInfo(int objectId, String schemaName, String objectName,
                              boolean view, String comment) {
    }

    private ObjectInfo findObject(Connection conn, String schema, String table) throws SQLException {
        String sql = "SELECT o.object_id, o.name AS object_name, s.name AS schema_name, "
                + "RTRIM(o.type) AS object_type, "
                + "CAST(ep.value AS nvarchar(max)) AS table_comment "
                + "FROM sys.objects o JOIN sys.schemas s ON s.schema_id = o.schema_id "
                + "LEFT JOIN sys.extended_properties ep ON ep.class = 1 AND ep.major_id = o.object_id "
                + "AND ep.minor_id = 0 AND ep.name = 'MS_Description' "
                + "WHERE s.name = ? AND o.name = ? AND o.is_ms_shipped = 0 AND o.type IN ('U','V')";
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, schema, table);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            return new ObjectInfo(rs.getInt("object_id"), rs.getString("schema_name"),
                    rs.getString("object_name"), "V".equals(rs.getString("object_type")),
                    MetaSupport.trimToNull(rs.getString("table_comment")));
        }
    }

    private List<ColumnDef> readColumns(Connection conn, int objectId) throws SQLException {
        String sql = "SELECT c.column_id AS ordinal, c.name AS column_name, c.is_nullable, "
                + "c.max_length, c.precision, c.scale, c.is_identity, c.is_computed, c.is_sparse, "
                + "c.collation_name, c.generated_always_type, "
                + "ty.name AS type_name, ty.is_user_defined, bt.name AS base_type_name, "
                + "dc.definition AS default_definition, "
                + "cc.definition AS computed_definition, cc.is_persisted, "
                + "CAST(idc.seed_value AS nvarchar(100)) AS seed_value, "
                + "CAST(idc.increment_value AS nvarchar(100)) AS increment_value, "
                + "CAST(ep.value AS nvarchar(max)) AS column_comment "
                + "FROM sys.columns c "
                + "JOIN sys.types ty ON ty.user_type_id = c.user_type_id "
                + "LEFT JOIN sys.types bt ON bt.user_type_id = c.system_type_id "
                + "AND bt.user_type_id = bt.system_type_id "
                + "LEFT JOIN sys.default_constraints dc ON dc.parent_object_id = c.object_id "
                + "AND dc.parent_column_id = c.column_id "
                + "LEFT JOIN sys.computed_columns cc ON cc.object_id = c.object_id "
                + "AND cc.column_id = c.column_id "
                + "LEFT JOIN sys.identity_columns idc ON idc.object_id = c.object_id "
                + "AND idc.column_id = c.column_id "
                + "LEFT JOIN sys.extended_properties ep ON ep.class = 1 "
                + "AND ep.major_id = c.object_id AND ep.minor_id = c.column_id "
                + "AND ep.name = 'MS_Description' "
                + "WHERE c.object_id = ? ORDER BY c.column_id";
        List<ColumnDef> columns = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String declared = rs.getString("type_name");
                String base = rs.getString("base_type_name");
                String baseName = base != null ? base : declared;
                String typeUpper = MetaSupport.upper(baseName);
                boolean identity = rs.getBoolean("is_identity");
                boolean computed = rs.getBoolean("is_computed");
                int nowType = rs.getInt("generated_always_type");

                List<String> extras = new ArrayList<>();
                if (identity) {
                    String seed = MetaSupport.trimToNull(rs.getString("seed_value"));
                    String incr = MetaSupport.trimToNull(rs.getString("increment_value"));
                    extras.add("IDENTITY(" + (seed == null ? "1" : seed) + ","
                            + (incr == null ? "1" : incr) + ")");
                }
                if (computed && rs.getBoolean("is_persisted")) {
                    extras.add("PERSISTED");
                }
                if ("TIMESTAMP".equals(typeUpper) || "ROWVERSION".equals(typeUpper)) {
                    extras.add("ROWVERSION");
                }
                if (rs.getBoolean("is_sparse")) {
                    extras.add("SPARSE");
                }
                if (nowType == 1) {
                    extras.add("GENERATED ALWAYS AS ROW START");
                } else if (nowType == 2) {
                    extras.add("GENERATED ALWAYS AS ROW END");
                }
                if (rs.getBoolean("is_user_defined")) {
                    extras.add("USER TYPE " + declared);
                }

                Integer precision = null;
                Integer scale = null;
                if ("DECIMAL".equals(typeUpper) || "NUMERIC".equals(typeUpper)) {
                    precision = rs.getInt("precision");
                    scale = rs.getInt("scale");
                }

                columns.add(ColumnDef.builder()
                        .name(rs.getString("column_name"))
                        .dataType(typeUpper)
                        .rawType(rawType(declared, baseName, rs.getBoolean("is_user_defined"),
                                rs.getInt("max_length"), rs.getInt("precision"), rs.getInt("scale")))
                        .ordinal(rs.getInt("ordinal"))
                        .nullable(rs.getBoolean("is_nullable"))
                        .defaultValue(computed ? null
                                : MetaSupport.normalizeDefault(rs.getString("default_definition")))
                        .identity(identity)
                        .computed(computed)
                        .generatedExpression(computed
                                ? MetaSupport.normalizeExpression(rs.getString("computed_definition"))
                                : null)
                        .comment(MetaSupport.trimToNull(rs.getString("column_comment")))
                        .length(length(baseName, rs.getInt("max_length")))
                        .precision(precision)
                        .scale(scale)
                        .collation(MetaSupport.trimToNull(rs.getString("collation_name")))
                        .extra(MetaSupport.joinExtras(extras))
                        .build());
            }
        }
        return columns;
    }

    /**
     * 还原 SQL Server 的声明类型（rawType）。{@code sys.types.name} 是系统基类型名，
     * 长度 / 精度 / 小数位按引擎声明习惯拼回，例如 {@code nvarchar(50)}、{@code decimal(18,4)}、
     * {@code nvarchar(max)}、{@code datetime2(7)}。别名用户类型按类型名原样显示。
     */
    static String rawType(String declaredName, String baseName, boolean userDefined,
                          int maxLength, int precision, int scale) {
        String base = baseName != null ? baseName : declaredName;
        if (userDefined) {
            return declaredName;
        }
        if (base == null) {
            return null;
        }
        String b = base.toLowerCase(Locale.ROOT);
        return switch (b) {
            case "nvarchar", "nchar" -> maxLength < 0
                    ? base + "(max)" : base + "(" + (maxLength / 2) + ")";
            case "varchar", "char", "varbinary", "binary" -> maxLength < 0
                    ? base + "(max)" : base + "(" + maxLength + ")";
            case "decimal", "numeric" -> base + "(" + precision + "," + scale + ")";
            case "datetime2", "time", "datetimeoffset" -> base + "(" + scale + ")";
            case "float" -> precision == 53 ? base : base + "(" + precision + ")";
            default -> base;
        };
    }

    /** 字符 / 二进制类型的声明长度；{@code varchar(max)} 返回 null。 */
    static Integer length(String baseName, int maxLength) {
        if (baseName == null || maxLength < 0) {
            return null;
        }
        return switch (baseName.toLowerCase(Locale.ROOT)) {
            case "nvarchar", "nchar" -> maxLength / 2;
            case "varchar", "char", "varbinary", "binary" -> maxLength;
            default -> null;
        };
    }

    /** SQL Server 索引类型码 → 统一索引方法名。 */
    static String indexMethod(int type, String typeDesc) {
        return switch (type) {
            case 1, 2 -> "BTREE";
            case 3 -> "XML";
            case 4 -> "SPATIAL";
            case 5, 6 -> "COLUMNSTORE";
            case 7 -> "HASH";
            default -> typeDesc == null ? null : typeDesc.toUpperCase(Locale.ROOT);
        };
    }

    private List<IndexDef> readIndexes(Connection conn, int objectId) throws SQLException {
        String sql = "SELECT i.index_id, i.name AS index_name, i.is_unique, i.is_primary_key, "
                + "i.type AS index_type, i.type_desc, i.fill_factor, i.is_padded, i.has_filter, "
                + "i.filter_definition, i.is_disabled, "
                + "ic.index_column_id, ic.key_ordinal, ic.is_included_column, ic.is_descending_key, "
                + "col.name AS column_name "
                + "FROM sys.indexes i "
                + "JOIN sys.index_columns ic ON ic.object_id = i.object_id AND ic.index_id = i.index_id "
                + "LEFT JOIN sys.columns col ON col.object_id = ic.object_id "
                + "AND col.column_id = ic.column_id "
                + "WHERE i.object_id = ? AND i.type > 0 AND i.is_hypothetical = 0 "
                + "ORDER BY i.index_id, CASE WHEN ic.is_included_column = 1 THEN 1 ELSE 0 END, "
                + "ic.key_ordinal, ic.index_column_id";
        Map<Integer, IndexDef> byId = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                int indexId = rs.getInt("index_id");
                int indexType = rs.getInt("index_type");
                IndexDef index = byId.get(indexId);
                if (index == null) {
                    List<String> extras = new ArrayList<>();
                    int fillFactor = rs.getInt("fill_factor");
                    if (fillFactor > 0 && fillFactor != 100) {
                        extras.add("FILLFACTOR=" + fillFactor);
                    }
                    if (rs.getBoolean("is_padded")) {
                        extras.add("PAD_INDEX=ON");
                    }
                    if (rs.getBoolean("is_disabled")) {
                        extras.add("DISABLED");
                    }
                    index = IndexDef.builder()
                            .name(rs.getString("index_name"))
                            .unique(rs.getBoolean("is_unique"))
                            .primary(rs.getBoolean("is_primary_key"))
                            .clustered(indexType == 1 || indexType == 5)
                            .method(indexMethod(indexType, rs.getString("type_desc")))
                            .columns(new ArrayList<>())
                            .filter(rs.getBoolean("has_filter")
                                    ? MetaSupport.trimToNull(rs.getString("filter_definition")) : null)
                            .extra(MetaSupport.joinExtras(extras))
                            .build();
                    byId.put(indexId, index);
                }
                boolean included = rs.getBoolean("is_included_column");
                int keyOrdinal = rs.getInt("key_ordinal");
                boolean key = keyOrdinal > 0;
                if (!key && !included) {
                    // 列存索引没有 key_ordinal；分区列则表现为隐式 INCLUDE。
                    if (indexType == 5 || indexType == 6) {
                        key = true;
                    } else {
                        included = true;
                    }
                }
                index.getColumns().add(IndexColumn.builder()
                        .name(rs.getString("column_name"))
                        .descending(key && rs.getBoolean("is_descending_key"))
                        .included(included)
                        .build());
            }
        }
        return new ArrayList<>(byId.values());
    }

    private List<ConstraintDef> readConstraints(Connection conn, int objectId) throws SQLException {
        List<ConstraintDef> out = new ArrayList<>();
        out.addAll(readKeyConstraints(conn, objectId));
        out.addAll(readForeignKeys(conn, objectId));
        out.addAll(readCheckConstraints(conn, objectId));
        out.addAll(readDefaultConstraints(conn, objectId));
        return out;
    }

    private List<ConstraintDef> readKeyConstraints(Connection conn, int objectId) throws SQLException {
        String sql = "SELECT kc.name AS constraint_name, kc.type AS constraint_type, "
                + "ic.key_ordinal, col.name AS column_name "
                + "FROM sys.key_constraints kc "
                + "JOIN sys.index_columns ic ON ic.object_id = kc.parent_object_id "
                + "AND ic.index_id = kc.unique_index_id "
                + "JOIN sys.columns col ON col.object_id = ic.object_id "
                + "AND col.column_id = ic.column_id "
                + "WHERE kc.parent_object_id = ? "
                + "ORDER BY kc.name, ic.key_ordinal";
        Map<String, ConstraintDef> byName = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String constraintName = rs.getString("constraint_name");
                ConstraintDef def = byName.get(constraintName);
                if (def == null) {
                    ConstraintType type = "PK".equals(rs.getString("constraint_type"))
                            ? ConstraintType.PRIMARY_KEY : ConstraintType.UNIQUE;
                    def = ConstraintDef.builder()
                            .name(constraintName)
                            .type(type)
                            .columns(new ArrayList<>())
                            .refColumns(new ArrayList<>())
                            .build();
                    byName.put(constraintName, def);
                }
                def.getColumns().add(rs.getString("column_name"));
            }
        }
        return new ArrayList<>(byName.values());
    }

    private List<ConstraintDef> readForeignKeys(Connection conn, int objectId) throws SQLException {
        String sql = "SELECT fk.name AS constraint_name, "
                + "fk.delete_referential_action, fk.update_referential_action, fk.is_disabled, "
                + "pc.name AS column_name, rc.name AS ref_column_name, "
                + "rs.name AS ref_schema, rt.name AS ref_table, "
                + "fkc.constraint_column_id "
                + "FROM sys.foreign_keys fk "
                + "JOIN sys.foreign_key_columns fkc ON fkc.constraint_object_id = fk.object_id "
                + "JOIN sys.columns pc ON pc.object_id = fkc.parent_object_id "
                + "AND pc.column_id = fkc.parent_column_id "
                + "JOIN sys.columns rc ON rc.object_id = fkc.referenced_object_id "
                + "AND rc.column_id = fkc.referenced_column_id "
                + "JOIN sys.tables rt ON rt.object_id = fkc.referenced_object_id "
                + "JOIN sys.schemas rs ON rs.schema_id = rt.schema_id "
                + "WHERE fk.parent_object_id = ? "
                + "ORDER BY fk.name, fkc.constraint_column_id";
        Map<String, ConstraintDef> byName = new LinkedHashMap<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String constraintName = rs.getString("constraint_name");
                ConstraintDef def = byName.get(constraintName);
                if (def == null) {
                    def = ConstraintDef.builder()
                            .name(constraintName)
                            .type(ConstraintType.FOREIGN_KEY)
                            .columns(new ArrayList<>())
                            .refSchema(rs.getString("ref_schema"))
                            .refTable(rs.getString("ref_table"))
                            .refColumns(new ArrayList<>())
                            .onDelete(MetaSupport.referenceAction(rs.getInt("delete_referential_action")))
                            .onUpdate(MetaSupport.referenceAction(rs.getInt("update_referential_action")))
                            .comment(rs.getBoolean("is_disabled") ? "DISABLED" : null)
                            .build();
                    byName.put(constraintName, def);
                }
                def.getColumns().add(rs.getString("column_name"));
                def.getRefColumns().add(rs.getString("ref_column_name"));
            }
        }
        return new ArrayList<>(byName.values());
    }

    private List<ConstraintDef> readCheckConstraints(Connection conn, int objectId) throws SQLException {
        // parent_column_id > 0 表示列级 CHECK，可把受约束列填进 ConstraintDef.columns；
        // 表级 CHECK 的 parent_column_id 为 0，columns 保持空。
        String sql = "SELECT cc.name AS constraint_name, cc.definition, cc.is_disabled, "
                + "col.name AS column_name "
                + "FROM sys.check_constraints cc "
                + "LEFT JOIN sys.columns col ON col.object_id = cc.parent_object_id "
                + "AND col.column_id = cc.parent_column_id "
                + "WHERE cc.parent_object_id = ? ORDER BY cc.name";
        List<ConstraintDef> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                List<String> columns = new ArrayList<>();
                String column = MetaSupport.trimToNull(rs.getString("column_name"));
                if (column != null) {
                    columns.add(column);
                }
                out.add(ConstraintDef.builder()
                        .name(rs.getString("constraint_name"))
                        .type(ConstraintType.CHECK)
                        .columns(columns)
                        .refColumns(new ArrayList<>())
                        .expression(MetaSupport.normalizeExpression(rs.getString("definition")))
                        .comment(rs.getBoolean("is_disabled") ? "DISABLED" : null)
                        .build());
            }
        }
        return out;
    }

    private List<ConstraintDef> readDefaultConstraints(Connection conn, int objectId) throws SQLException {
        String sql = "SELECT dc.name AS constraint_name, dc.definition, col.name AS column_name "
                + "FROM sys.default_constraints dc "
                + "JOIN sys.columns col ON col.object_id = dc.parent_object_id "
                + "AND col.column_id = dc.parent_column_id "
                + "WHERE dc.parent_object_id = ? ORDER BY dc.name";
        List<ConstraintDef> out = new ArrayList<>();
        try (PreparedStatement ps = MetaSupport.prepare(conn, sql, objectId);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                List<String> columns = new ArrayList<>();
                columns.add(rs.getString("column_name"));
                out.add(ConstraintDef.builder()
                        .name(rs.getString("constraint_name"))
                        .type(ConstraintType.DEFAULT)
                        .columns(columns)
                        .refColumns(new ArrayList<>())
                        .expression(MetaSupport.normalizeDefault(rs.getString("definition")))
                        .build());
            }
        }
        return out;
    }

    private String readViewDefinition(Connection conn, int objectId) throws SQLException {
        return MetaSupport.queryString(conn,
                "SELECT m.definition FROM sys.sql_modules m WHERE m.object_id = ?", objectId);
    }
}
