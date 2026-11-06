package com.dbm.ddl;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexDef;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDef;

/**
 * SQL Server 方言 DDL 生成器。
 *
 * <p>要点：</p>
 * <ul>
 *   <li>自增列 {@code IDENTITY(1,1)}，位置在类型之后、NULL 之前；</li>
 *   <li>主键默认 CLUSTERED，索引支持 CLUSTERED/NONCLUSTERED、INCLUDE、WHERE；</li>
 *   <li>表/列注释使用扩展属性 {@code sys.sp_addextendedproperty}（修改用 update、删除用 drop）；</li>
 *   <li>计算列形如 {@code [c] AS (表达式)}；</li>
 *   <li>{@code ALTER COLUMN} 无法修改默认值/identity，注释与默认值由独立语句处理。</li>
 * </ul>
 */
@Component
public class SqlServerDdlGenerator extends AbstractDdlGenerator {

    public SqlServerDdlGenerator() {
        super(DbType.SQLSERVER);
    }

    @Override
    protected String identityClause(ColumnDef column) {
        return column.isIdentity() ? " IDENTITY(1,1)" : "";
    }

    @Override
    protected String primaryKeyTypeSuffix(IndexDef primaryIndex) {
        if (primaryIndex == null) {
            return " CLUSTERED";
        }
        return !primaryIndex.isClustered() ? " NONCLUSTERED" : " CLUSTERED";
    }

    @Override
    protected String indexTypeKeyword(IndexDef index) {
        return index.isClustered() ? "CLUSTERED " : "";
    }

    @Override
    protected String indexAfterColumns(TableDef table, IndexDef index) {
        return includeClause(index) + filterClause(index);
    }

    @Override
    public SqlStatement dropIndex(TableDef table, IndexDef index) {
        if (index == null || DdlSupport.isBlank(index.getName())) {
            return null;
        }
        String sql = "DROP INDEX " + q(index.getName()) + " ON " + qualified(table);
        return stmt(SqlStatement.Kind.DROP, table, SqlStatement.Risk.HIGH,
                "删除索引 " + displayName(table) + "." + index.getName(), sql, "删除索引");
    }

    @Override
    public List<SqlStatement> modifyColumn(TableDef table, ColumnDef oldColumn, ColumnDef newColumn) {
        if (oldColumn == null || newColumn == null) {
            return List.of();
        }
        // SQL Server 不允许修改计算列与 identity 属性
        if (oldColumn.isComputed() || newColumn.isComputed()
                || oldColumn.isIdentity() != newColumn.isIdentity()) {
            return List.of();
        }
        List<SqlStatement> statements = new ArrayList<>();
        // 仅当类型/可空性/排序规则确实变化时才执行 ALTER COLUMN：
        // SQL Server 在列上有索引、统计信息等依赖时会拒绝 ALTER COLUMN，
        // 而只改默认值并不需要重建列定义。
        if (structuralChange(oldColumn, newColumn)) {
            statements.addAll(super.modifyColumn(table, oldColumn, newColumn));
        }
        String oldDefault = normalizeDefault(oldColumn.getDefaultValue());
        String newDefault = normalizeDefault(newColumn.getDefaultValue());
        if (!oldDefault.equals(newDefault)) {
            statements.add(defaultChangeStatement(table, newColumn, newDefault));
        }
        return statements;
    }

    /** 判断列定义的结构（类型/可空性/排序规则）是否发生变化。 */
    private static boolean structuralChange(ColumnDef oldColumn, ColumnDef newColumn) {
        return !typeText(oldColumn).equalsIgnoreCase(typeText(newColumn))
                || oldColumn.isNullable() != newColumn.isNullable()
                || !normalizeDefault(oldColumn.getCollation())
                        .equalsIgnoreCase(normalizeDefault(newColumn.getCollation()));
    }

    private static String typeText(ColumnDef column) {
        String raw = column.getRawType();
        if (raw != null && !raw.isBlank()) {
            return raw.trim();
        }
        return DdlSupport.trimToEmpty(column.getDataType());
    }

    /**
     * 生成修改默认值语句。SQL Server 的 {@code ALTER COLUMN} 不能修改默认值约束，
     * 且默认约束名通常由系统生成，因此在脚本执行时先用动态 SQL 查找并删除旧默认约束，
     * 再按期望值创建新的默认约束（幂等、无需预先知道约束名）。
     */
    private SqlStatement defaultChangeStatement(TableDef table, ColumnDef column, String newDefault) {
        String qualifiedName = qualified(table);
        StringBuilder sql = new StringBuilder();
        sql.append("DECLARE @dbm_default sysname;\n");
        sql.append("DECLARE @dbm_sql nvarchar(400);\n");
        sql.append("SELECT @dbm_default = dc.name FROM sys.default_constraints dc ")
                .append("JOIN sys.columns c ON c.object_id = dc.parent_object_id ")
                .append("AND c.column_id = dc.parent_column_id ")
                .append("WHERE dc.parent_object_id = OBJECT_ID(")
                .append(DdlSupport.commentLiteral(qualifiedName))
                .append(") AND c.name = ")
                .append(DdlSupport.commentLiteral(column.getName())).append(";\n");
        sql.append("IF @dbm_default IS NOT NULL\nBEGIN\n    SET @dbm_sql = N'ALTER TABLE ")
                .append(qualifiedName.replace("'", "''"))
                .append(" DROP CONSTRAINT ' + QUOTENAME(@dbm_default);\n")
                .append("    EXEC sp_executesql @dbm_sql;\nEND;");
        if (!newDefault.isBlank()) {
            sql.append("\nALTER TABLE ").append(qualifiedName).append(" ADD DEFAULT (")
                    .append(DdlSupport.expressionBody(newDefault)).append(") FOR ")
                    .append(q(column.getName())).append(';');
        }
        String description = newDefault.isBlank()
                ? "删除列默认值 " + displayName(table) + "." + column.getName()
                : "修改列默认值 " + displayName(table) + "." + column.getName() + " = " + newDefault;
        return stmt(SqlStatement.Kind.ALTER, table, SqlStatement.Risk.MEDIUM, description,
                sql.toString(), "修改列默认值");
    }

    private static String normalizeDefault(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 目标为 SQL Server 时，把其他数据库方言的专有类型映射为等价类型；
     * SQL Server 自身类型返回 null（原样透传），保证同类型库之间生成的结构脚本完全保真。
     */
    @Override
    protected String mapType(String base, String args) {
        return switch (base) {
            case "VARCHAR2", "SYSNAME" -> withArgs("VARCHAR", args);
            case "NVARCHAR2", "NCHAR2" -> withArgs("NVARCHAR", args);
            case "NUMBER" -> withArgs("NUMERIC", args);
            case "CLOB", "NCLOB", "LONG", "TEXT", "JSON", "JSONB" -> "NVARCHAR(MAX)";
            case "BLOB", "BYTEA", "LONGBLOB", "MEDIUMBLOB", "TINYBLOB" -> "VARBINARY(MAX)";
            case "RAW" -> withArgs("VARBINARY", args);
            case "UUID" -> "UNIQUEIDENTIFIER";
            case "BOOLEAN" -> "BIT";
            case "ENUM", "SET", "TINYTEXT", "MEDIUMTEXT", "LONGTEXT" -> "NVARCHAR(MAX)";
            case "YEAR" -> "SMALLINT";
            case "MEDIUMINT" -> "INT";
            case "TIMESTAMPTZ" -> "DATETIMEOFFSET(7)";
            case "BINARY" -> withArgs("BINARY", args);
            case "VARBINARY" -> withArgs("VARBINARY", args);
            case "TIME" -> withArgs("TIME", args);
            default -> null;
        };
    }
}
