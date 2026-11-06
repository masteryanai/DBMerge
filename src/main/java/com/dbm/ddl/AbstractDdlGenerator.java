package com.dbm.ddl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDef;
import com.dbm.jdbc.DbDialect;

/**
 * DDL 生成器的公共基类：完成四种方言 80% 以上的通用拼装工作。
 *
 * <p>通用部分：CREATE TABLE（列/主键/唯一/检查/内联默认值）、ADD/DROP COLUMN、
 * ADD/DROP CONSTRAINT、CREATE/DROP INDEX、视图、库级语句、注释。
 * 方言差异通过少量受保护钩子（identity 子句、类型映射、注释语句、索引选项、
 * ALTER COLUMN 语法等）由子类覆盖。</p>
 */
public abstract class AbstractDdlGenerator implements DdlGenerator {

    /** 形如 {@code nvarchar(50)} / {@code decimal(10, 2)} / {@code varchar(max)} 的类型文本。 */
    private static final Pattern TYPE_PATTERN = Pattern.compile(
            "^\\s*([A-Za-z_][A-Za-z0-9_ ]*?)\\s*(\\([^)]*\\))?\\s*$");

    /** 生成器对应的目标方言；子类可直接读取（用于方言特有 SQL 片段）。 */
    protected final DbType type;

    protected AbstractDdlGenerator(DbType type) {
        this.type = type;
    }

    @Override
    public DbType dbType() {
        return type;
    }

    @Override
    public String displayName() {
        return switch (type) {
            case SQLSERVER -> "SQL Server";
            case MYSQL -> "MySQL";
            case POSTGRESQL -> "PostgreSQL";
            case ORACLE -> "Oracle";
        };
    }

    /* ================================================================ 基础 */

    protected String q(String identifier) {
        return DbDialect.quote(type, identifier);
    }

    protected String qualified(TableDef table) {
        return DbDialect.qualify(type, table.getSchema(), table.getName());
    }

    protected String qualified(String schema, String name) {
        return DbDialect.qualify(type, schema, name);
    }

    protected String schemaOf(TableDef table) {
        return DdlSupport.isBlank(table.getSchema()) ? null : table.getSchema().trim();
    }

    protected String displayName(TableDef table) {
        return table.displayName();
    }

    protected List<ColumnDef> safeColumns(TableDef table) {
        return table.getColumns() == null ? List.of() : table.getColumns();
    }

    protected List<IndexDef> safeIndexes(TableDef table) {
        return table.getIndexes() == null ? List.of() : table.getIndexes();
    }

    protected List<ConstraintDef> safeConstraints(TableDef table) {
        return table.getConstraints() == null ? List.of() : table.getConstraints();
    }

    protected SqlStatement stmt(SqlStatement.Kind kind, TableDef table, SqlStatement.Risk risk,
            String description, String sql, String section) {
        return stmt(kind, table == null ? null : table.getSchema(), table == null ? null : table.getName(),
                risk, description, sql, section);
    }

    protected SqlStatement stmt(SqlStatement.Kind kind, String schema, String tableName, SqlStatement.Risk risk,
            String description, String sql, String section) {
        if (DdlSupport.isBlank(sql)) {
            return null;
        }
        return SqlStatement.builder()
                .schema(schema)
                .table(tableName)
                .kind(kind)
                .risk(risk)
                .description(description)
                .sql(sql)
                .section(section)
                .enabled(true)
                .build();
    }

    protected String columnDisplay(TableDef table, ColumnDef column) {
        return table.displayName() + "." + column.getName();
    }

    /* ================================================================ 类型 */

    /**
     * 目标方言下的列类型文本。
     *
     * <p>优先使用元数据里的 {@code rawType}（要求保真）；当源库类型与目标方言明显不同时
     * （例如把 SQL Server 的 nvarchar 生成到 PostgreSQL），子类通过 {@link #mapType} 做最小映射，
     * 保证脚本人眼可评审；同类型源库则原样透传。</p>
     */
    protected String rawType(ColumnDef column) {
        String raw = DdlSupport.trimToEmpty(column.getRawType());
        if (raw.isEmpty()) {
            raw = fallbackType(column);
        }
        Matcher matcher = TYPE_PATTERN.matcher(raw);
        if (!matcher.matches()) {
            return raw;
        }
        String base = matcher.group(1).trim();
        String args = matcher.group(2) == null ? "" : matcher.group(2).trim();
        String mapped = mapType(DdlSupport.upper(base), args);
        return mapped == null ? raw : mapped;
    }

    private String fallbackType(ColumnDef column) {
        String base = DdlSupport.trimToEmpty(column.getDataType());
        if (base.isEmpty()) {
            return "VARCHAR(255)";
        }
        if (column.getLength() != null && column.getLength() > 0) {
            return base + "(" + column.getLength() + ")";
        }
        if (column.getPrecision() != null && column.getPrecision() > 0) {
            String args = column.getScale() == null ? String.valueOf(column.getPrecision())
                    : column.getPrecision() + "," + column.getScale();
            return base + "(" + args + ")";
        }
        return base;
    }

    /**
     * 源库基类型 → 目标方言类型映射；返回 null 表示原样使用。
     *
     * @param base 大写基类型（不含参数）
     * @param args 形如 {@code (50)} 的参数文本，可能为空
     */
    protected String mapType(String base, String args) {
        return null;
    }

    /** 拼装映射结果：模板自带括号时忽略 args；无括号时把 args 附到后面。 */
    protected String withArgs(String template, String args) {
        if (template == null) {
            return null;
        }
        if (DdlSupport.isBlank(args) || template.indexOf('(') >= 0 || "(MAX)".equalsIgnoreCase(args)) {
            return template;
        }
        return template + args;
    }

    /* ============================================================ 列定义 */

    /** 列定义（CREATE TABLE / ADD COLUMN 用）。 */
    protected String columnDefinition(ColumnDef column) {
        if (column.isComputed()) {
            return computedColumn(column);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(q(column.getName())).append(' ').append(rawType(column));
        sb.append(identityClause(column));
        sb.append(collateClause(column));
        sb.append(nullabilityClause(column));
        sb.append(defaultClause(column));
        sb.append(inlineCommentClause(column));
        return sb.toString();
    }

    protected String nullabilityClause(ColumnDef column) {
        return column.isNullable() ? " NULL" : " NOT NULL";
    }

    protected String identityClause(ColumnDef column) {
        return "";
    }

    protected String collateClause(ColumnDef column) {
        // 跨数据库类型生成时，来源方言的排序规则在目标方言中通常不合法（如 SQL Server 的
        // SQL_Latin1_General_CP1_CI_AS 在 MySQL/PostgreSQL 中非法），此时忽略 COLLATE 子句。
        if (DdlSupport.isBlank(column.getCollation())
                || !DdlSupport.collationSupported(type, column.getCollation())) {
            return "";
        }
        return " COLLATE " + column.getCollation().trim();
    }

    protected String defaultClause(ColumnDef column) {
        String expression = DdlSupport.defaultExpression(column.getDefaultValue());
        return expression == null ? "" : " DEFAULT " + expression;
    }

    /** 内联列注释：仅 MySQL 支持，其他方言由注释语句完成。 */
    protected String inlineCommentClause(ColumnDef column) {
        return "";
    }

    protected String computedExpression(ColumnDef column) {
        String expression = column.getGeneratedExpression();
        if (DdlSupport.isBlank(expression)) {
            expression = column.getExtra();
        }
        if (DdlSupport.isBlank(expression)) {
            return null;
        }
        // 跨方言时把 SQL Server 的 [列] 标识符转换为目标方言引号，保证计算列表达式可执行
        return DdlSupport.translateExpression(type, expression.trim());
    }

    /** 计算列定义（SQL Server：{@code AS (expr)}；其他方言子类覆盖）。 */
    protected String computedColumn(ColumnDef column) {
        String expression = computedExpression(column);
        if (expression == null) {
            return q(column.getName()) + " " + rawType(column);
        }
        String suffix = column.getExtra() != null
                && column.getExtra().toUpperCase(Locale.ROOT).contains("PERSISTED")
                ? " PERSISTED" : "";
        return q(column.getName()) + " AS " + parenthesized(expression) + suffix;
    }

    /** 表达式已有「完整外层括号」则不重复包裹；首尾虽是括号但未包裹整体时必须补括号。 */
    protected String parenthesized(String expression) {
        String text = expression.trim();
        if (DdlSupport.isWrappedInParens(text)) {
            return text;
        }
        return "(" + text + ")";
    }

    /**
     * 时间类型小数秒精度上限。MySQL/PostgreSQL 的 DATETIME/TIME/TIMESTAMP 精度最大为 6，
     * 直接把 SQL Server 的 datetime2(7) 透传过去会产生非法 DDL，这里统一截断。
     */
    protected String temporalArgs(String args, int max) {
        if (DdlSupport.isBlank(args)) {
            return args;
        }
        String trimmed = args.trim();
        String inner = trimmed;
        boolean parenthesized = inner.startsWith("(") && inner.endsWith(")");
        if (parenthesized) {
            inner = inner.substring(1, inner.length() - 1).trim();
        }
        try {
            int value = Integer.parseInt(inner);
            return value > max ? "(" + max + ")" : trimmed;
        } catch (NumberFormatException ignored) {
            return trimmed;
        }
    }

    /* ========================================================== CREATE TABLE */

    @Override
    public List<SqlStatement> createTable(TableDef table) {
        List<SqlStatement> out = new ArrayList<>();
        if (table == null) {
            return out;
        }
        if (table.isView()) {
            SqlStatement view = createView(table);
            if (view != null) {
                out.add(view);
            }
            return out;
        }
        List<String> parts = new ArrayList<>();
        for (ColumnDef column : safeColumns(table)) {
            String definition = columnDefinition(column);
            if (DdlSupport.isBlank(column.getDefaultValue())) {
                ConstraintDef defaultConstraint = findDefaultConstraint(table, column.getName());
                if (defaultConstraint != null && !DdlSupport.isBlank(defaultConstraint.getExpression())) {
                    definition += inlineNamedDefault(defaultConstraint);
                }
            }
            parts.add(definition);
        }
        String primaryKey = primaryKeyClause(table);
        if (primaryKey != null) {
            parts.add(primaryKey);
        }
        for (ConstraintDef unique : DdlSupport.constraintsOfType(table, ConstraintType.UNIQUE)) {
            String clause = uniqueConstraintClause(unique);
            if (clause != null) {
                parts.add(clause);
            }
        }
        for (ConstraintDef check : DdlSupport.constraintsOfType(table, ConstraintType.CHECK)) {
            String clause = checkConstraintClause(check);
            if (clause != null) {
                parts.add(clause);
            }
        }
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE TABLE ").append(qualified(table)).append(" (\n    ");
        sql.append(String.join(",\n    ", parts));
        sql.append("\n)");
        sql.append(tableOptionClause(table));
        out.add(stmt(SqlStatement.Kind.CREATE, table, SqlStatement.Risk.MEDIUM,
                "创建表 " + displayName(table), sql.toString(), "新建表"));
        out.addAll(tableComments(table, false));
        for (ColumnDef column : safeColumns(table)) {
            if (!DdlSupport.isBlank(column.getComment())) {
                out.addAll(columnComments(table, column, false));
            }
        }
        return out;
    }

    /** 表级收尾选项（MySQL 表注释/字符集用）。 */
    protected String tableOptionClause(TableDef table) {
        return "";
    }

    protected ConstraintDef findDefaultConstraint(TableDef table, String columnName) {
        if (DdlSupport.isBlank(columnName)) {
            return null;
        }
        for (ConstraintDef constraint : DdlSupport.constraintsOfType(table, ConstraintType.DEFAULT)) {
            if (constraint == null) {
                continue;
            }
            if (DdlSupport.containsName(defaultConstraintColumns(constraint), columnName)) {
                return constraint;
            }
        }
        return null;
    }

    /** 默认值约束归属的列名（不同元数据读取实现可能放在 columns / refColumns / refTable）。 */
    protected List<String> defaultConstraintColumns(ConstraintDef constraint) {
        if (constraint.getColumns() != null && !constraint.getColumns().isEmpty()) {
            return constraint.getColumns();
        }
        if (constraint.getRefColumns() != null && !constraint.getRefColumns().isEmpty()) {
            return constraint.getRefColumns();
        }
        if (!DdlSupport.isBlank(constraint.getRefTable())) {
            return List.of(constraint.getRefTable());
        }
        return List.of();
    }

    /** 列定义内的具名默认值约束（SQL Server/PG 支持，MySQL/Oracle 子类覆盖为匿名默认值）。 */
    protected String inlineNamedDefault(ConstraintDef constraint) {
        String expression = DdlSupport.defaultExpression(constraint.getExpression());
        if (expression == null) {
            return "";
        }
        if (DdlSupport.isBlank(constraint.getName())) {
            return " DEFAULT " + expression;
        }
        return " CONSTRAINT " + q(constraint.getName()) + " DEFAULT " + expression;
    }

    /** 主键子句；无主键返回 null。 */
    protected String primaryKeyClause(TableDef table) {
        IndexDef primaryIndex = DdlSupport.findPrimaryIndex(table);
        ConstraintDef primaryConstraint = DdlSupport.findConstraint(table, ConstraintType.PRIMARY_KEY);
        if (primaryIndex == null && primaryConstraint == null) {
            return null;
        }
        String name = primaryConstraint != null && !DdlSupport.isBlank(primaryConstraint.getName())
                ? primaryConstraint.getName()
                : primaryIndex == null ? null : primaryIndex.getName();
        List<String> columns = DdlSupport.primaryKeyColumns(table);
        if (columns.isEmpty()) {
            return null;
        }
        String columnSpec;
        if (primaryIndex != null && primaryIndex.getColumns() != null && !primaryIndex.getColumns().isEmpty()) {
            // PostgreSQL/Oracle 的约束列不允许 ASC/DESC 后缀，由子类通过 constraintColumnDirection 控制
            columnSpec = constraintColumnDirection() ? indexColumnSpecs(primaryIndex) : plainColumnSpecs(primaryIndex);
        } else {
            columnSpec = DdlSupport.quotedColumns(type, columns, false);
        }
        StringBuilder sb = new StringBuilder();
        if (!DdlSupport.isBlank(name)) {
            sb.append("CONSTRAINT ").append(q(name.trim())).append(' ');
        }
        sb.append("PRIMARY KEY").append(primaryKeyTypeSuffix(primaryIndex));
        sb.append(" (").append(columnSpec).append(')');
        return sb.toString();
    }

    /** 主键 clustered/非 clustered 后缀（仅 SQL Server 使用）。 */
    protected String primaryKeyTypeSuffix(IndexDef primaryIndex) {
        return "";
    }

    /** 约束（PRIMARY KEY/UNIQUE）列清单是否支持 ASC/DESC 后缀；PostgreSQL/Oracle 不支持，由子类覆盖。 */
    protected boolean constraintColumnDirection() {
        return true;
    }

    /** 不带排序方向的索引列清单（约束定义用）。 */
    protected String plainColumnSpecs(IndexDef index) {
        if (index.getColumns() == null) {
            return "";
        }
        List<String> specs = new ArrayList<>();
        for (IndexColumn column : index.getColumns()) {
            if (column == null || column.isIncluded() || DdlSupport.isBlank(column.getName())) {
                continue;
            }
            specs.add(q(column.getName().trim()));
        }
        return String.join(", ", specs);
    }

    protected String uniqueConstraintClause(ConstraintDef constraint) {
        List<String> columns = DdlSupport.distinctColumnsAsList(constraint.getColumns());
        if (columns.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (!DdlSupport.isBlank(constraint.getName())) {
            sb.append("CONSTRAINT ").append(q(constraint.getName().trim())).append(' ');
        }
        sb.append("UNIQUE (").append(DdlSupport.quotedColumns(type, columns, true)).append(')');
        return sb.toString();
    }

    protected String checkConstraintClause(ConstraintDef constraint) {
        String expression = DdlSupport.expressionBody(constraint.getExpression());
        if (DdlSupport.isBlank(expression)) {
            return null;
        }
        expression = DdlSupport.translateExpression(type, expression);
        StringBuilder sb = new StringBuilder();
        if (!DdlSupport.isBlank(constraint.getName())) {
            sb.append("CONSTRAINT ").append(q(constraint.getName().trim())).append(' ');
        }
        sb.append("CHECK ").append(parenthesized(expression));
        return sb.toString();
    }

    protected String indexColumnSpecs(IndexDef index) {
        List<String> specs = new ArrayList<>();
        if (index.getColumns() != null) {
            for (IndexColumn column : index.getColumns()) {
                if (column == null || column.isIncluded() || DdlSupport.isBlank(column.getName())) {
                    continue;
                }
                specs.add(indexColumnSpec(column));
            }
        }
        return String.join(", ", specs);
    }

    protected String indexColumnSpec(IndexColumn column) {
        StringBuilder sb = new StringBuilder(q(column.getName().trim()));
        sb.append(column.isDescending() ? " DESC" : " ASC");
        return sb.toString();
    }

    /* ============================================================== 索引 */

    @Override
    public List<SqlStatement> createIndexes(TableDef table) {
        List<SqlStatement> out = new ArrayList<>();
        for (IndexDef index : safeIndexes(table)) {
            if (DdlSupport.indexBackedByConstraint(table, index)) {
                continue;
            }
            SqlStatement statement = createIndex(table, index);
            if (statement != null) {
                out.add(statement);
            }
        }
        return out;
    }

    @Override
    public SqlStatement createIndex(TableDef table, IndexDef index) {
        if (index == null || DdlSupport.isBlank(index.getName())) {
            return null;
        }
        String columns = indexColumnSpecs(index);
        if (columns.isEmpty()) {
            return null;
        }
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE ");
        if (index.isUnique()) {
            sql.append("UNIQUE ");
        }
        sql.append(indexTypeKeyword(index));
        sql.append("INDEX ").append(indexName(index));
        sql.append(" ON ").append(qualified(table));
        sql.append(indexBeforeColumns(table, index));
        sql.append(" (").append(columns).append(')');
        sql.append(indexAfterColumns(table, index));
        return stmt(SqlStatement.Kind.CREATE, table, SqlStatement.Risk.LOW,
                "创建索引 " + displayName(table) + "." + index.getName(), sql.toString(), "新增索引");
    }

    protected String indexName(IndexDef index) {
        return q(index.getName());
    }

    protected String indexTypeKeyword(IndexDef index) {
        return "";
    }

    protected String indexBeforeColumns(TableDef table, IndexDef index) {
        return "";
    }

    protected String indexAfterColumns(TableDef table, IndexDef index) {
        return "";
    }

    /** 索引 INCLUDE 列子句（SQL Server / PostgreSQL 支持）。 */
    protected String includeClause(IndexDef index) {
        List<String> included = DdlSupport.includedColumnNames(index);
        if (included.isEmpty()) {
            return "";
        }
        return " INCLUDE (" + DdlSupport.quotedColumns(type, included, true) + ")";
    }

    /** 索引筛选条件（SQL Server / PostgreSQL 支持）。 */
    protected String filterClause(IndexDef index) {
        if (DdlSupport.isBlank(index.getFilter())) {
            return "";
        }
        return " WHERE " + parenthesized(index.getFilter().trim());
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

    /* ============================================================ 约束 */

    @Override
    public List<SqlStatement> addConstraints(TableDef table, Collection<ConstraintDef> constraints) {
        List<SqlStatement> out = new ArrayList<>();
        if (constraints == null) {
            return out;
        }
        for (ConstraintDef constraint : constraints) {
            SqlStatement statement = addConstraint(table, constraint);
            if (statement != null) {
                out.add(statement);
            }
        }
        return out;
    }

    @Override
    public SqlStatement addConstraint(TableDef table, ConstraintDef constraint) {
        if (constraint == null || constraint.getType() == null) {
            return null;
        }
        String prefix = constraintPrefix(constraint);
        String body = switch (constraint.getType()) {
            case PRIMARY_KEY -> primaryKeyBody(constraint);
            case UNIQUE -> uniqueBody(constraint);
            case FOREIGN_KEY -> foreignKeyBody(constraint);
            case CHECK -> checkBody(constraint);
            case DEFAULT -> null; // 默认值约束单独由子类实现（语法差异大）
        };
        if (constraint.getType() == ConstraintType.DEFAULT) {
            return addDefaultConstraint(table, constraint);
        }
        if (DdlSupport.isBlank(body)) {
            return null;
        }
        String sql = "ALTER TABLE " + qualified(table) + " ADD " + prefix + body;
        SqlStatement.Risk risk = constraint.getType() == ConstraintType.PRIMARY_KEY
                ? SqlStatement.Risk.HIGH : SqlStatement.Risk.MEDIUM;
        return stmt(SqlStatement.Kind.ALTER, table, risk,
                "新增" + constraintTypeName(constraint.getType()) + "约束 " + displayName(table)
                        + "." + DdlSupport.trimToEmpty(constraint.getName()),
                sql, "新增约束");
    }

    protected String constraintPrefix(ConstraintDef constraint) {
        return DdlSupport.isBlank(constraint.getName()) ? "" : "CONSTRAINT " + q(constraint.getName().trim()) + " ";
    }

    protected String primaryKeyBody(ConstraintDef constraint) {
        List<String> columns = DdlSupport.distinctColumnsAsList(constraint.getColumns());
        if (columns.isEmpty()) {
            return null;
        }
        return "PRIMARY KEY (" + DdlSupport.quotedColumns(type, columns, true) + ")";
    }

    protected String uniqueBody(ConstraintDef constraint) {
        List<String> columns = DdlSupport.distinctColumnsAsList(constraint.getColumns());
        if (columns.isEmpty()) {
            return null;
        }
        return "UNIQUE (" + DdlSupport.quotedColumns(type, columns, true) + ")";
    }

    protected String foreignKeyBody(ConstraintDef constraint) {
        List<String> columns = DdlSupport.distinctColumnsAsList(constraint.getColumns());
        if (columns.isEmpty() || DdlSupport.isBlank(constraint.getRefTable())) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("FOREIGN KEY (").append(DdlSupport.quotedColumns(type, columns, true)).append(") REFERENCES ")
                .append(qualified(constraint.getRefSchema(), constraint.getRefTable().trim()));
        List<String> refColumns = DdlSupport.distinctColumnsAsList(constraint.getRefColumns());
        if (!refColumns.isEmpty()) {
            sb.append(" (").append(DdlSupport.quotedColumns(type, refColumns, true)).append(')');
        }
        sb.append(referentialClauses(constraint));
        return sb.toString();
    }

    /** 外键的 ON DELETE / ON UPDATE 子句；Oracle 不支持 ON UPDATE，由子类覆盖。 */
    protected String referentialClauses(ConstraintDef constraint) {
        StringBuilder sb = new StringBuilder();
        if (!DdlSupport.isBlank(constraint.getOnDelete())) {
            sb.append(" ON DELETE ").append(normalizeReferentialAction(constraint.getOnDelete()));
        }
        if (!DdlSupport.isBlank(constraint.getOnUpdate())) {
            sb.append(" ON UPDATE ").append(normalizeReferentialAction(constraint.getOnUpdate()));
        }
        return sb.toString();
    }

    protected String normalizeReferentialAction(String action) {
        String upper = DdlSupport.upper(action);
        return switch (upper) {
            case "CASCADE", "SET NULL", "SET DEFAULT", "NO ACTION", "RESTRICT" -> upper;
            default -> upper.replace('_', ' ');
        };
    }

    protected String checkBody(ConstraintDef constraint) {
        String expression = DdlSupport.expressionBody(constraint.getExpression());
        if (DdlSupport.isBlank(expression)) {
            return null;
        }
        return "CHECK " + parenthesized(DdlSupport.translateExpression(type, expression));
    }

    /** 默认值约束（各方言差异：SQL Server 具名 DEFAULT FOR、MySQL/PG/Oracle 用 SET DEFAULT）。 */
    protected SqlStatement addDefaultConstraint(TableDef table, ConstraintDef constraint) {
        String expression = DdlSupport.defaultExpression(constraint.getExpression());
        String column = DdlSupport.first(defaultConstraintColumns(constraint));
        if (expression == null || DdlSupport.isBlank(column)) {
            return null;
        }
        String name = DdlSupport.isBlank(constraint.getName()) ? "" : "CONSTRAINT " + q(constraint.getName().trim()) + " ";
        String sql = "ALTER TABLE " + qualified(table) + " ADD " + name + "DEFAULT " + expression
                + " FOR " + q(column.trim());
        return stmt(SqlStatement.Kind.ALTER, table, SqlStatement.Risk.LOW,
                "新增默认值约束 " + displayName(table) + "." + column, sql, "新增约束");
    }

    @Override
    public SqlStatement dropConstraint(TableDef table, ConstraintDef constraint) {
        if (constraint == null || DdlSupport.isBlank(constraint.getName())) {
            return null;
        }
        String sql = "ALTER TABLE " + qualified(table) + " DROP CONSTRAINT " + q(constraint.getName().trim());
        return stmt(SqlStatement.Kind.DROP, table, SqlStatement.Risk.HIGH,
                "删除" + constraintTypeName(constraint.getType()) + "约束 " + displayName(table)
                        + "." + constraint.getName(), sql, "删除约束");
    }

    protected String constraintTypeName(ConstraintType constraintType) {
        if (constraintType == null) {
            return "";
        }
        return switch (constraintType) {
            case PRIMARY_KEY -> "主键";
            case UNIQUE -> "唯一";
            case FOREIGN_KEY -> "外键";
            case CHECK -> "检查";
            case DEFAULT -> "默认值";
        };
    }

    /* ================================================================ 列 */

    @Override
    public List<SqlStatement> addColumn(TableDef table, ColumnDef column) {
        List<SqlStatement> out = new ArrayList<>();
        if (column == null) {
            return out;
        }
        String definition = columnDefinition(column);
        boolean needsPlaceholder = type == DbType.SQLSERVER
                && !column.isNullable()
                && DdlSupport.isBlank(column.getDefaultValue())
                && !column.isIdentity()
                && !column.isComputed();
        SqlStatement.Risk risk = column.isNullable() || !DdlSupport.isBlank(column.getDefaultValue())
                || column.isIdentity() ? SqlStatement.Risk.MEDIUM : SqlStatement.Risk.HIGH;
        if (needsPlaceholder) {
            // SQL Server 不允许向非空表直接追加 NOT NULL 且无默认值的列：
            // 用「临时默认值 + WITH VALUES 回填 + 删除临时默认值」的方式生成可执行语句。
            String tempName = temporaryDefaultName(table, column);
            String placeholder = placeholderValue(column);
            String sql = "ALTER TABLE " + qualified(table) + " ADD " + addColumnSyntax(definition)
                    + " CONSTRAINT " + q(tempName) + " DEFAULT (" + placeholder + ") WITH VALUES";
            out.add(stmt(SqlStatement.Kind.ALTER, table, risk,
                    "新增列 " + columnDisplay(table, column) + "（用临时默认值 " + placeholder + " 回填已有行）",
                    sql, "新增列"));
            out.add(stmt(SqlStatement.Kind.ALTER, table, SqlStatement.Risk.MEDIUM,
                    "删除临时默认值约束 " + table.getSchema() + "." + table.getName() + "." + tempName,
                    "ALTER TABLE " + qualified(table) + " DROP CONSTRAINT " + q(tempName), "新增列"));
        } else {
            String sql = "ALTER TABLE " + qualified(table) + " ADD " + addColumnSyntax(definition);
            out.add(stmt(SqlStatement.Kind.ALTER, table, risk,
                    "新增列 " + columnDisplay(table, column), sql, "新增列"));
        }
        out.addAll(columnComments(table, column, false));
        return out;
    }

    /** 追加 NOT NULL 无默认值列时使用的临时默认值约束名（≤ 120 字符）。 */
    protected String temporaryDefaultName(TableDef table, ColumnDef column) {
        String name = "DF_DBM_TMP_" + column.getName();
        return name.length() <= 120 ? name : name.substring(0, 120);
    }

    /** 追加 NOT NULL 无默认值列时用于回填已有行的占位值。 */
    protected String placeholderValue(ColumnDef column) {
        String dataType = column.getDataType() == null ? "" : column.getDataType().toUpperCase(Locale.ROOT);
        if (dataType.contains("CHAR") || dataType.contains("TEXT") || dataType.contains("XML")) {
            return dataType.startsWith("N") ? "N''" : "''";
        }
        if (dataType.contains("DATETIME") || dataType.contains("DATE")) {
            return "GETDATE()";
        }
        if (dataType.contains("TIME")) {
            return "'00:00:00'";
        }
        if (dataType.contains("UNIQUEIDENTIFIER")) {
            return "NEWID()";
        }
        if (dataType.contains("BINARY") || dataType.contains("IMAGE")) {
            return "0x";
        }
        if (dataType.contains("BIT") || dataType.contains("INT") || dataType.contains("DECIMAL")
                || dataType.contains("NUMERIC") || dataType.contains("MONEY") || dataType.contains("FLOAT")
                || dataType.contains("REAL") || dataType.contains("NUMBER")) {
            return "0";
        }
        return "''";
    }

    protected String addColumnSyntax(String definition) {
        return definition;
    }

    @Override
    public List<SqlStatement> modifyColumn(TableDef table, ColumnDef oldColumn, ColumnDef newColumn) {
        List<SqlStatement> out = new ArrayList<>();
        if (oldColumn == null || newColumn == null) {
            return out;
        }
        if (oldColumn.isComputed() || newColumn.isComputed()) {
            // 计算列无法直接改写，由上层提示手工处理
            return out;
        }
        StringBuilder definition = new StringBuilder();
        definition.append(q(newColumn.getName())).append(' ').append(rawType(newColumn));
        definition.append(collateClause(newColumn));
        definition.append(nullabilityClause(newColumn));
        String sql = "ALTER TABLE " + qualified(table) + " ALTER COLUMN " + definition;
        out.add(stmt(SqlStatement.Kind.ALTER, table, modifyRisk(oldColumn, newColumn),
                "修改列 " + columnDisplay(table, newColumn) + "：" + modifyDescription(oldColumn, newColumn),
                sql, "修改列"));
        return out;
    }

    protected SqlStatement.Risk modifyRisk(ColumnDef oldColumn, ColumnDef newColumn) {
        boolean typeChanged = !DdlSupport.sameType(rawType(oldColumn), rawType(newColumn));
        boolean tightened = oldColumn.isNullable() && !newColumn.isNullable();
        return typeChanged || tightened ? SqlStatement.Risk.HIGH : SqlStatement.Risk.MEDIUM;
    }

    protected String modifyDescription(ColumnDef oldColumn, ColumnDef newColumn) {
        List<String> parts = new ArrayList<>();
        if (!DdlSupport.sameType(rawType(oldColumn), rawType(newColumn))) {
            parts.add(rawType(oldColumn) + " → " + rawType(newColumn));
        }
        if (oldColumn.isNullable() != newColumn.isNullable()) {
            parts.add(newColumn.isNullable() ? "NOT NULL → NULL" : "NULL → NOT NULL");
        }
        if (!DdlSupport.isBlank(newColumn.getCollation())
                && !DdlSupport.nameEquals(oldColumn.getCollation(), newColumn.getCollation())) {
            parts.add("COLLATE " + newColumn.getCollation());
        }
        if (!DdlSupport.isBlank(newColumn.getDefaultValue())
                && !DdlSupport.trimToEmpty(oldColumn.getDefaultValue()).equals(DdlSupport.trimToEmpty(newColumn.getDefaultValue()))) {
            parts.add("DEFAULT " + newColumn.getDefaultValue());
        }
        return parts.isEmpty() ? "定义变更" : String.join("；", parts);
    }

    @Override
    public SqlStatement dropColumn(TableDef table, ColumnDef column) {
        if (column == null || DdlSupport.isBlank(column.getName())) {
            return null;
        }
        String sql = "ALTER TABLE " + qualified(table) + " DROP COLUMN " + q(column.getName());
        return stmt(SqlStatement.Kind.DROP, table, SqlStatement.Risk.HIGH,
                "删除列 " + columnDisplay(table, column), sql, "删除列");
    }

    /* ============================================================== 注释 */

    @Override
    public List<SqlStatement> tableComments(TableDef table, boolean update) {
        List<SqlStatement> out = new ArrayList<>();
        if (table == null) {
            return out;
        }
        boolean hasComment = !DdlSupport.isBlank(table.getComment());
        if (!hasComment && !update) {
            return out;
        }
        String propertyAction = update ? (hasComment ? "sp_updateextendedproperty" : "sp_dropextendedproperty")
                : "sp_addextendedproperty";
        StringBuilder sql = new StringBuilder();
        sql.append("EXEC sys.").append(propertyAction).append(" @name=N'MS_Description'");
        if (hasComment) {
            sql.append(", @value=").append(DdlSupport.commentLiteral(table.getComment()));
        }
        sql.append(", @level0type=N'SCHEMA', @level0name=").append(DdlSupport.commentLiteral(schemaOrDefault(table)));
        sql.append(", @level1type=N'TABLE', @level1name=").append(DdlSupport.commentLiteral(table.getName()));
        String description = (update ? (hasComment ? "修改" : "删除") : "添加") + "表注释 " + displayName(table);
        out.add(stmt(SqlStatement.Kind.OTHER, table, SqlStatement.Risk.LOW, description, sql.toString(), "表注释"));
        return out;
    }

    protected String schemaOrDefault(TableDef table) {
        return DdlSupport.isBlank(table.getSchema()) ? "dbo" : table.getSchema().trim();
    }

    @Override
    public List<SqlStatement> columnComments(TableDef table, ColumnDef column, boolean update) {
        List<SqlStatement> out = new ArrayList<>();
        if (table == null || column == null || DdlSupport.isBlank(column.getName())) {
            return out;
        }
        boolean hasComment = !DdlSupport.isBlank(column.getComment());
        if (!hasComment && !update) {
            return out;
        }
        String action = update ? (hasComment ? "sp_updateextendedproperty" : "sp_dropextendedproperty")
                : "sp_addextendedproperty";
        StringBuilder sql = new StringBuilder();
        sql.append("EXEC sys.").append(action).append(" @name=N'MS_Description'");
        if (hasComment) {
            sql.append(", @value=").append(DdlSupport.commentLiteral(column.getComment()));
        }
        sql.append(", @level0type=N'SCHEMA', @level0name=").append(DdlSupport.commentLiteral(schemaOrDefault(table)));
        sql.append(", @level1type=N'TABLE', @level1name=").append(DdlSupport.commentLiteral(table.getName()));
        sql.append(", @level2type=N'COLUMN', @level2name=").append(DdlSupport.commentLiteral(column.getName()));
        String description = (update ? (hasComment ? "修改" : "删除") : "添加") + "列注释 " + columnDisplay(table, column);
        out.add(stmt(SqlStatement.Kind.OTHER, table, SqlStatement.Risk.LOW, description, sql.toString(), "列注释"));
        return out;
    }

    /* ============================================================== 视图 */

    /**
     * 视图显式列名列表（CREATE VIEW v (A,B) AS ...）。列名列表决定视图输出列名，
     * 丢掉它会让依赖视图报 "Invalid column name"，所以重建时必须保留。
     */
    protected String columnListSuffix(TableDef view) {
        String columnList = DdlSupport.viewColumnList(view);
        return columnList == null ? "" : " " + columnList;
    }

    @Override
    public SqlStatement createView(TableDef view) {
        if (view == null || DdlSupport.isBlank(view.getName())) {
            return null;
        }
        String body = DdlSupport.viewDefinition(view, type);
        if (DdlSupport.isBlank(body)) {
            return null;
        }
        String sql = "CREATE VIEW " + qualified(view) + columnListSuffix(view) + " AS\n" + body;
        return stmt(SqlStatement.Kind.CREATE, view, SqlStatement.Risk.LOW,
                "创建视图 " + displayName(view), sql, "视图变更");
    }

    @Override
    public SqlStatement alterView(TableDef view) {
        if (view == null || DdlSupport.isBlank(view.getName())) {
            return null;
        }
        String body = DdlSupport.viewDefinition(view, type);
        if (DdlSupport.isBlank(body)) {
            return null;
        }
        String sql = "CREATE OR ALTER VIEW " + qualified(view) + columnListSuffix(view) + " AS\n" + body;
        return stmt(SqlStatement.Kind.ALTER, view, SqlStatement.Risk.MEDIUM,
                "修改视图 " + displayName(view), sql, "视图变更");
    }

    @Override
    public SqlStatement dropView(TableDef view) {
        if (view == null || DdlSupport.isBlank(view.getName())) {
            return null;
        }
        String sql = "DROP VIEW " + qualified(view);
        return stmt(SqlStatement.Kind.DROP, view, SqlStatement.Risk.HIGH,
                "删除视图 " + displayName(view), sql, "视图变更");
    }

    /* ================================================================ 表 */

    @Override
    public SqlStatement dropTable(TableDef table) {
        if (table == null || DdlSupport.isBlank(table.getName())) {
            return null;
        }
        String sql = "DROP TABLE " + qualified(table);
        return stmt(SqlStatement.Kind.DROP, table, SqlStatement.Risk.HIGH,
                "删除表 " + displayName(table), sql, "删除表");
    }

    @Override
    public SqlStatement truncateTable(TableDef table) {
        if (table == null || DdlSupport.isBlank(table.getName())) {
            return null;
        }
        String sql = "TRUNCATE TABLE " + qualified(table);
        return stmt(SqlStatement.Kind.OTHER, table, SqlStatement.Risk.HIGH,
                "清空表 " + displayName(table), sql, "清空表");
    }

    /* ================================================================ 库 */

    @Override
    public SqlStatement createDatabase(String databaseName) {
        if (DdlSupport.isBlank(databaseName)) {
            return null;
        }
        String sql = "CREATE DATABASE " + q(databaseName.trim());
        return stmt(SqlStatement.Kind.CREATE, null, null, SqlStatement.Risk.MEDIUM,
                "创建数据库 " + databaseName.trim(), sql, "创建数据库");
    }

    @Override
    public SqlStatement dropDatabase(String databaseName) {
        if (DdlSupport.isBlank(databaseName)) {
            return null;
        }
        String sql = "DROP DATABASE " + q(databaseName.trim());
        return stmt(SqlStatement.Kind.DROP, null, null, SqlStatement.Risk.HIGH,
                "删除数据库 " + databaseName.trim(), sql, "删除数据库");
    }
}
