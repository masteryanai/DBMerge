package com.dbm.ddl;

import java.util.List;

import org.springframework.stereotype.Component;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDef;

/**
 * MySQL 方言 DDL 生成器。
 *
 * <p>要点：</p>
 * <ul>
 *   <li>自增列 {@code AUTO_INCREMENT}（位于 NULL 与 DEFAULT 之后）；</li>
 *   <li>列注释内嵌 {@code COMMENT '...'}，表注释通过 {@code COMMENT='...'} 表选项；</li>
 *   <li>表达式型默认值需要括号（由 {@link DdlSupport#mysqlDefaultExpression(String)} 处理）；</li>
 *   <li>生成列 {@code GENERATED ALWAYS AS (...) STORED}；</li>
 *   <li>外键删除使用 {@code DROP FOREIGN KEY}，主键 {@code DROP PRIMARY KEY}，唯一约束 {@code DROP INDEX}；</li>
 *   <li>索引不支持 INCLUDE / WHERE，前缀索引使用 {@code col(n)}。</li>
 * </ul>
 */
@Component
public class MySqlDdlGenerator extends AbstractDdlGenerator {

    public MySqlDdlGenerator() {
        super(DbType.MYSQL);
    }

    @Override
    public boolean inlineComments() {
        return true;
    }

    @Override
    protected String columnDefinition(ColumnDef column) {
        if (column.isComputed()) {
            return computedColumn(column);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(q(column.getName())).append(' ').append(rawType(column));
        sb.append(collateClause(column));
        sb.append(nullabilityClause(column));
        sb.append(defaultClause(column));
        if (column.isIdentity()) {
            sb.append(" AUTO_INCREMENT");
        }
        sb.append(inlineCommentClause(column));
        return sb.toString();
    }

    @Override
    protected String defaultClause(ColumnDef column) {
        String expression = DdlSupport.mysqlDefaultExpression(column.getDefaultValue());
        return expression == null ? "" : " DEFAULT " + expression;
    }

    @Override
    protected String inlineNamedDefault(ConstraintDef constraint) {
        String expression = DdlSupport.mysqlDefaultExpression(constraint.getExpression());
        return expression == null ? "" : " DEFAULT " + expression;
    }

    @Override
    protected String inlineCommentClause(ColumnDef column) {
        return DdlSupport.isBlank(column.getComment()) ? "" : " COMMENT " + DdlSupport.textLiteral(column.getComment());
    }

    @Override
    protected String computedColumn(ColumnDef column) {
        String expression = computedExpression(column);
        String type = rawType(column);
        if (expression == null) {
            return q(column.getName()) + " " + type;
        }
        return q(column.getName()) + " " + type + " GENERATED ALWAYS AS (" + expression + ") STORED";
    }

    @Override
    protected String tableOptionClause(TableDef table) {
        if (DdlSupport.isBlank(table.getComment())) {
            return "";
        }
        return " COMMENT=" + DdlSupport.textLiteral(table.getComment());
    }

    /* ---------------------------------------------------------- 索引 */

    @Override
    protected String indexColumnSpec(IndexColumn column) {
        StringBuilder sb = new StringBuilder(q(column.getName().trim()));
        if (column.getPrefixLength() != null && column.getPrefixLength() > 0) {
            sb.append('(').append(column.getPrefixLength()).append(')');
        }
        sb.append(column.isDescending() ? " DESC" : " ASC");
        return sb.toString();
    }

    @Override
    protected String indexAfterColumns(TableDef table, IndexDef index) {
        if (!DdlSupport.isBlank(index.getMethod())) {
            return " USING " + index.getMethod().trim();
        }
        return "";
    }

    @Override
    protected String includeClause(IndexDef index) {
        return "";
    }

    @Override
    protected String filterClause(IndexDef index) {
        return "";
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

    /* ---------------------------------------------------------- 约束 */

    @Override
    public SqlStatement addDefaultConstraint(TableDef table, ConstraintDef constraint) {
        String expression = DdlSupport.mysqlDefaultExpression(constraint.getExpression());
        String column = DdlSupport.first(defaultConstraintColumns(constraint));
        if (expression == null || DdlSupport.isBlank(column)) {
            return null;
        }
        String sql = "ALTER TABLE " + qualified(table) + " ALTER COLUMN " + q(column.trim())
                + " SET DEFAULT " + expression;
        return stmt(SqlStatement.Kind.ALTER, table, SqlStatement.Risk.LOW,
                "新增默认值约束 " + displayName(table) + "." + column, sql, "新增约束");
    }

    @Override
    public SqlStatement dropConstraint(TableDef table, ConstraintDef constraint) {
        if (constraint == null || constraint.getType() == null) {
            return null;
        }
        String name = DdlSupport.trimToEmpty(constraint.getName());
        String sql;
        switch (constraint.getType()) {
            case FOREIGN_KEY -> {
                if (DdlSupport.isBlank(name)) {
                    return null;
                }
                sql = "ALTER TABLE " + qualified(table) + " DROP FOREIGN KEY " + q(name);
            }
            case PRIMARY_KEY -> sql = "ALTER TABLE " + qualified(table) + " DROP PRIMARY KEY";
            case UNIQUE -> {
                if (DdlSupport.isBlank(name)) {
                    return null;
                }
                sql = "ALTER TABLE " + qualified(table) + " DROP INDEX " + q(name);
            }
            case CHECK -> {
                if (DdlSupport.isBlank(name)) {
                    return null;
                }
                sql = "ALTER TABLE " + qualified(table) + " DROP CHECK " + q(name);
            }
            case DEFAULT -> {
                String column = DdlSupport.first(defaultConstraintColumns(constraint));
                if (DdlSupport.isBlank(column)) {
                    return null;
                }
                sql = "ALTER TABLE " + qualified(table) + " ALTER COLUMN " + q(column.trim()) + " DROP DEFAULT";
            }
            default -> {
                return null;
            }
        }
        return stmt(SqlStatement.Kind.DROP, table, SqlStatement.Risk.HIGH,
                "删除" + constraintTypeName(constraint.getType()) + "约束 " + displayName(table)
                        + (DdlSupport.isBlank(name) ? "" : "." + name),
                sql, "删除约束");
    }

    /* -------------------------------------------------------------- 视图 */

    @Override
    public SqlStatement alterView(TableDef view) {
        if (view == null || DdlSupport.isBlank(view.getName())) {
            return null;
        }
        String body = DdlSupport.viewDefinition(view, type);
        if (DdlSupport.isBlank(body)) {
            return null;
        }
        // MySQL 不支持 CREATE OR ALTER VIEW，使用 CREATE OR REPLACE VIEW
        String sql = "CREATE OR REPLACE VIEW " + qualified(view) + " AS\n" + body;
        return stmt(SqlStatement.Kind.ALTER, view, SqlStatement.Risk.MEDIUM,
                "修改视图 " + displayName(view), sql, "视图变更");
    }

    /* ------------------------------------------------------ 列修改/注释 */

    @Override
    public List<SqlStatement> modifyColumn(TableDef table, ColumnDef oldColumn, ColumnDef newColumn) {
        if (oldColumn == null || newColumn == null) {
            return List.of();
        }
        String sql = "ALTER TABLE " + qualified(table) + " MODIFY COLUMN " + columnDefinition(newColumn);
        return List.of(stmt(SqlStatement.Kind.ALTER, table, modifyRisk(oldColumn, newColumn),
                "修改列 " + columnDisplay(table, newColumn) + "：" + modifyDescription(oldColumn, newColumn),
                sql, "修改列"));
    }

    @Override
    public List<SqlStatement> tableComments(TableDef table, boolean update) {
        if (!update || table == null) {
            // 新建表时注释内嵌在 CREATE TABLE 的 COMMENT 表选项里
            return List.of();
        }
        String comment = DdlSupport.isBlank(table.getComment()) ? "''" : DdlSupport.textLiteral(table.getComment());
        String sql = "ALTER TABLE " + qualified(table) + " COMMENT = " + comment;
        return List.of(stmt(SqlStatement.Kind.ALTER, table, SqlStatement.Risk.LOW,
                (DdlSupport.isBlank(table.getComment()) ? "删除" : "修改") + "表注释 " + displayName(table),
                sql, "表注释"));
    }

    @Override
    public List<SqlStatement> columnComments(TableDef table, ColumnDef column, boolean update) {
        if (!update || table == null || column == null) {
            // 新增列/新建表时列注释内嵌在列定义里
            return List.of();
        }
        String sql = "ALTER TABLE " + qualified(table) + " MODIFY COLUMN " + columnDefinition(column);
        return List.of(stmt(SqlStatement.Kind.ALTER, table, SqlStatement.Risk.LOW,
                "修改列注释 " + columnDisplay(table, column), sql, "列注释"));
    }

    /* ------------------------------------------------------------ 库 */

    @Override
    public SqlStatement createDatabase(String databaseName) {
        if (DdlSupport.isBlank(databaseName)) {
            return null;
        }
        String sql = "CREATE DATABASE " + q(databaseName.trim())
                + " CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci";
        return stmt(SqlStatement.Kind.CREATE, null, null, SqlStatement.Risk.MEDIUM,
                "创建数据库 " + databaseName.trim(), sql, "创建数据库");
    }

    /* ------------------------------------------------------------ 类型 */

    @Override
    protected String mapType(String base, String args) {
        return switch (base) {
            case "NVARCHAR", "NCHAR", "VARCHAR2", "NVARCHAR2", "SYSNAME" ->
                    withArgs("VARCHAR", args);
            case "NCHAR2" -> withArgs("CHAR", args);
            case "DATETIME2", "DATETIMEOFFSET", "SMALLDATETIME" -> withArgs("DATETIME", temporalArgs(args, 6));
            case "MONEY", "SMALLMONEY" -> "DECIMAL(19,4)";
            case "UNIQUEIDENTIFIER" -> "CHAR(36)";
            case "BIT" -> "TINYINT(1)";
            case "TEXT", "NTEXT", "CLOB", "NCLOB", "XML" -> "LONGTEXT";
            case "IMAGE", "BLOB" -> "LONGBLOB";
            case "VARBINARY", "BINARY", "RAW", "BYTEA" -> withArgs("VARBINARY", args);
            case "BOOLEAN" -> "TINYINT(1)";
            case "NUMBER" -> withArgs("DECIMAL", args);
            case "FLOAT", "BINARY_DOUBLE" -> "DOUBLE";
            case "REAL", "BINARY_FLOAT" -> "FLOAT";
            case "TINYINT" -> "TINYINT";
            case "INT", "INTEGER" -> withArgs("INT", args);
            case "BIGINT" -> "BIGINT";
            case "SMALLINT" -> "SMALLINT";
            case "TIMESTAMP", "TIMESTAMPTZ" -> withArgs("TIMESTAMP", temporalArgs(args, 6));
            case "TIME" -> withArgs("TIME", temporalArgs(args, 6));
            case "DATE" -> "DATE";
            default -> null;
        };
    }
}
