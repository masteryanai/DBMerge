package com.dbm.ddl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.TableDef;
import com.dbm.jdbc.DbDialect;

/**
 * DDL 生成共用的静态工具方法（标识符转义、约束/索引识别、视图定义整理、表达式包裹等）。
 *
 * <p>放在单独类中，方便四种方言实现与脚本服务共用，避免重复代码。</p>
 */
public final class DdlSupport {

    /**
     * 视图定义头：允许注释、CREATE/ALTER、可选列名列表（例如
     * {@code CREATE VIEW v (FACILITY_ID,FAULT_DURATION) AS ...}）以及 WITH 选项。
     * 列名列表必须单独捕获，否则重建视图会丢掉列别名，导致依赖它的视图报
     * "Invalid column name"。
     */
    private static final Pattern SQLSERVER_VIEW_HEADER = Pattern.compile(
            "(?is)^(?:[\\s]*(?:--[^\\n]*(?:\\n|$)|/\\*.*?\\*/))*[\\s]*(?:CREATE|ALTER)\\s+"
                    + "(?:(?:OR\\s+ALTER|OR\\s+REPLACE)\\s+)?VIEW\\s+"
                    + "(?:\\[[^\\]]+\\]|\"[^\"]+\"|[\\w$#@.]+)\\s*"
                    + "(?<cols>\\([^()]*\\))?\\s*"
                    + "(?:WITH\\s+[\\w\\s,=+]+?\\s+)?"
                    + "AS\\s+");

    /** 方括号标识符（SQL Server 风格），跨方言生成时转换为目标方言的引号。 */
    private static final Pattern BRACKET_IDENTIFIER = Pattern.compile("\\[([^\\[\\]]+)]");

    /** SQL Server 排序规则特征（SQL_Latin1_General_CP1_CI_AS 等）。 */
    private static final Pattern SQLSERVER_COLLATION = Pattern.compile(
            "(?i)(^SQL_|_CI_|_CS_|_BIN2?$|_AI_|^Latin1_General|_100_|^Chinese|^Japanese|^Korean)");

    /** MySQL 排序规则特征（utf8mb4_general_ci 等）。 */
    private static final Pattern MYSQL_COLLATION = Pattern.compile(
            "(?i)^(utf8|utf8mb3|utf8mb4|latin1|binary|ascii|ucs2|utf16|utf32|gbk|gb18030|gb2312|big5|"
                    + "sjis|ujis|eucjpms|euckr|cp1250|cp1251|cp1256|cp1257|cp850|cp852|cp866|cp932|"
                    + "greek|hebrew|dec8|hp8|swe7|armscii8|keybcs2|macce|macroman|tis620|koi8r|koi8u)_");

    private DdlSupport() {
    }

    /* ------------------------------------------------------- 跨方言表达式/排序规则 */

    /** 是否 SQL Server 风格排序规则。 */
    public static boolean isSqlServerCollation(String collation) {
        return !isBlank(collation) && SQLSERVER_COLLATION.matcher(collation.trim()).find();
    }

    /** 是否 MySQL 风格排序规则。 */
    public static boolean isMySqlCollation(String collation) {
        return !isBlank(collation) && MYSQL_COLLATION.matcher(collation.trim()).find();
    }

    /**
     * 目标方言是否支持该排序规则。跨数据库类型生成时，来源方言的排序规则在目标方言中通常不合法，
     * 此时忽略 COLLATE 子句（沿用目标数据库默认排序规则），避免生成无法执行的脚本。
     */
    public static boolean collationSupported(DbType target, String collation) {
        if (target == null || isBlank(collation)) {
            return false;
        }
        String text = collation.trim();
        boolean sqlServerStyle = isSqlServerCollation(text);
        boolean mySqlStyle = isMySqlCollation(text);
        return switch (target) {
            case SQLSERVER -> sqlServerStyle;
            case MYSQL -> mySqlStyle;
            case POSTGRESQL -> !sqlServerStyle && !mySqlStyle;
            case ORACLE -> !sqlServerStyle && !mySqlStyle && !text.contains(".");
        };
    }

    /**
     * 跨方言表达式转换：把 SQL Server 的方括号标识符 {@code [col]} 换成目标方言的引号形式。
     * 目标为 SQL Server 或表达式为空时原样返回。
     */
    public static String translateExpression(DbType target, String expression) {
        if (expression == null || target == null || target == DbType.SQLSERVER) {
            return expression;
        }
        Matcher matcher = BRACKET_IDENTIFIER.matcher(expression);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(sb,
                    Matcher.quoteReplacement(DbDialect.quote(target, matcher.group(1).trim())));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /* ------------------------------------------------------------ 基础判断 */

    public static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    /** 大写化并去空，便于做类型/选项比较。 */
    public static String upper(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    /** 从里层（不含括号）的表达式文本中取出内容；已有外层括号则原样返回。 */
    public static String expressionBody(String expression) {
        if (isBlank(expression)) {
            return null;
        }
        String text = expression.trim();
        while (text.length() >= 2 && text.charAt(0) == '(' && text.charAt(text.length() - 1) == ')') {
            // 只在最外层括号配对时才剥掉，避免 ((a)+(b)) 被剥成 (a)+(b) 误判
            if (!balancedInner(text)) {
                break;
            }
            text = text.substring(1, text.length() - 1).trim();
        }
        return text;
    }

    private static boolean balancedInner(String text) {
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\'') {
                // 跳过字符串字面量
                i++;
                while (i < text.length()) {
                    if (text.charAt(i) == '\'') {
                        if (i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0 && i < text.length() - 1) {
                    return false;
                }
            }
        }
        return depth == 0;
    }

    /** 计算表达式外层括号内的内容，不会跨过字符串字面量。 */
    public static String stripOuterParens(String expression) {
        String body = expressionBody(expression);
        return body == null ? "" : body;
    }

    /**
     * 判断表达式是否被一对「完整包裹」的括号包住 —— 首字符是 (、末字符是 )，
     * 且括号深度只在末字符处归零。像 {@code (A) AND (B)} 这种首尾虽是括号但并未
     * 包裹整个表达式的文本会返回 false，调用方据此补括号。
     */
    public static boolean isWrappedInParens(String expression) {
        if (isBlank(expression)) {
            return false;
        }
        String text = expression.trim();
        if (text.length() < 2 || text.charAt(0) != '(' || text.charAt(text.length() - 1) != ')') {
            return false;
        }
        return balancedInner(text);
    }

    /* ------------------------------------------------------------ 标识符 */

    public static String quote(DbType type, String name) {
        return DbDialect.quote(type, name);
    }

    public static String qualify(DbType type, TableDef table) {
        return DbDialect.qualify(type, table.getSchema(), table.getName());
    }

    public static String qualify(DbType type, String schema, String name) {
        return DbDialect.qualify(type, schema, name);
    }

    /** 用目标方言转义一组标识符并加序号列；跳过的列（如 included 列）由 include 集合控制。 */
    public static String quotedColumns(DbType type, Collection<String> columns, boolean ascending) {
        List<String> out = new ArrayList<>();
        if (columns != null) {
            for (String column : columns) {
                if (isBlank(column)) {
                    continue;
                }
                String quoted = quote(type, column.trim());
                out.add(ascending ? quoted : quoted + " DESC");
            }
        }
        return String.join(", ", out);
    }

    /** 列名列表（已去重、保持顺序）。 */
    public static List<String> columnNames(Collection<ColumnDef> columns) {
        List<String> names = new ArrayList<>();
        if (columns != null) {
            for (ColumnDef column : columns) {
                if (column != null && !isBlank(column.getName())) {
                    names.add(column.getName());
                }
            }
        }
        return names;
    }

    /* ------------------------------------------------------------ 约束识别 */

    public static ConstraintDef findConstraint(TableDef table, ConstraintType type) {
        if (table == null || table.getConstraints() == null) {
            return null;
        }
        for (ConstraintDef constraint : table.getConstraints()) {
            if (constraint != null && constraint.getType() == type) {
                return constraint;
            }
        }
        return null;
    }

    public static List<ConstraintDef> constraintsOfType(TableDef table, ConstraintType type) {
        List<ConstraintDef> out = new ArrayList<>();
        if (table != null && table.getConstraints() != null) {
            for (ConstraintDef constraint : table.getConstraints()) {
                if (constraint != null && constraint.getType() == type) {
                    out.add(constraint);
                }
            }
        }
        return out;
    }

    public static IndexDef findPrimaryIndex(TableDef table) {
        if (table == null || table.getIndexes() == null) {
            return null;
        }
        for (IndexDef index : table.getIndexes()) {
            if (index != null && index.isPrimary()) {
                return index;
            }
        }
        return null;
    }

    /** 主键列名：优先索引定义，其次约束定义。 */
    public static List<String> primaryKeyColumns(TableDef table) {
        IndexDef index = findPrimaryIndex(table);
        if (index != null && index.getColumns() != null && !index.getColumns().isEmpty()) {
            List<String> names = new ArrayList<>();
            for (IndexColumn column : index.getColumns()) {
                if (column != null && !isBlank(column.getName())) {
                    names.add(column.getName());
                }
            }
            if (!names.isEmpty()) {
                return names;
            }
        }
        ConstraintDef pk = findConstraint(table, ConstraintType.PRIMARY_KEY);
        return pk != null && pk.getColumns() != null ? new ArrayList<>(pk.getColumns()) : List.of();
    }

    /**
     * 判断索引是否由「内嵌在 CREATE TABLE 中的约束」创建（主键 / 唯一约束），
     * 这类索引不再单独生成 CREATE INDEX，避免重复创建。
     */
    public static boolean indexBackedByConstraint(TableDef table, IndexDef index) {
        if (index == null) {
            return true;
        }
        if (index.isPrimary()) {
            return true;
        }
        if (!index.isUnique() || !isBlank(index.getFilter())) {
            return false;
        }
        List<String> indexColumns = keyColumnNames(index);
        if (indexColumns.isEmpty()) {
            return false;
        }
        if (table == null || table.getConstraints() == null) {
            return false;
        }
        for (ConstraintDef constraint : table.getConstraints()) {
            if (constraint == null) {
                continue;
            }
            if (constraint.getType() == ConstraintType.PRIMARY_KEY) {
                if (sameColumns(indexColumns, constraint.getColumns())) {
                    return true;
                }
            } else if (constraint.getType() == ConstraintType.UNIQUE) {
                if (sameColumns(indexColumns, constraint.getColumns())) {
                    return true;
                }
                if (!isBlank(constraint.getName()) && !isBlank(index.getName())
                        && constraint.getName().equalsIgnoreCase(index.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    public static List<String> keyColumnNames(IndexDef index) {
        List<String> names = new ArrayList<>();
        if (index != null && index.getColumns() != null) {
            for (IndexColumn column : index.getColumns()) {
                if (column != null && !column.isIncluded() && !isBlank(column.getName())) {
                    names.add(column.getName());
                }
            }
        }
        return names;
    }

    public static List<String> includedColumnNames(IndexDef index) {
        List<String> names = new ArrayList<>();
        if (index != null && index.getColumns() != null) {
            for (IndexColumn column : index.getColumns()) {
                if (column != null && column.isIncluded() && !isBlank(column.getName())) {
                    names.add(column.getName());
                }
            }
        }
        return names;
    }

    public static boolean sameColumns(Collection<String> left, Collection<String> right) {
        if (left == null || right == null || left.size() != right.size()) {
            return false;
        }
        List<String> l = new ArrayList<>();
        for (String value : left) {
            l.add(upper(value));
        }
        List<String> r = new ArrayList<>();
        for (String value : right) {
            r.add(upper(value));
        }
        return l.equals(r);
    }

    /** 约束涉及的列集合（去重、保持顺序）。 */
    public static Set<String> distinctColumns(Collection<String> columns) {
        return new LinkedHashSet<>(distinctColumnsAsList(columns));
    }

    /** 约束涉及的列列表（去重、保持顺序）。 */
    public static List<String> distinctColumnsAsList(Collection<String> columns) {
        Set<String> out = new LinkedHashSet<>();
        if (columns != null) {
            for (String column : columns) {
                if (!isBlank(column)) {
                    out.add(column.trim());
                }
            }
        }
        return new ArrayList<>(out);
    }

    /* ------------------------------------------------------------ 默认值表达式 */

    /** SQL Server/PG/Oracle 直接把元数据里的默认值表达式拼到 DEFAULT 后面。 */
    public static String defaultExpression(String defaultValue) {
        return isBlank(defaultValue) ? null : defaultValue.trim();
    }

    /**
     * MySQL 8 要求表达式型默认值加括号（字面量与 CURRENT_TIMESTAMP 除外）。
     */
    public static String mysqlDefaultExpression(String defaultValue) {
        if (isBlank(defaultValue)) {
            return null;
        }
        String text = defaultValue.trim();
        if (text.startsWith("(")) {
            return text;
        }
        String upper = upper(text);
        if ("NULL".equals(upper) || "TRUE".equals(upper) || "FALSE".equals(upper)) {
            return text;
        }
        if (upper.startsWith("CURRENT_TIMESTAMP") || upper.startsWith("CURRENT_DATE")
                || upper.startsWith("CURRENT_TIME") || upper.startsWith("LOCALTIME")
                || upper.startsWith("LOCALTIMESTAMP") || upper.startsWith("NOW(")) {
            return text;
        }
        if (text.matches("-?\\d+(\\.\\d+)?") || (text.startsWith("'") && text.endsWith("'"))) {
            return text;
        }
        // 常见函数/表达式 -> 加括号，避免 MySQL 语法错误
        return "(" + text + ")";
    }

    /* ------------------------------------------------------------ 视图定义 */

    /**
     * 整理视图定义文本：合并多行、去掉结尾分号；SQL Server 的 sys.sql_modules
     * 存放的是完整 CREATE VIEW 文本，需要裁掉前缀只保留查询体。
     */
    public static String viewDefinition(TableDef view, DbType type) {
        String text = rawViewText(view);
        if (text.isEmpty()) {
            return "";
        }
        // SQL Server 的 sys.sql_modules 保存完整 CREATE VIEW 文本；其他方言一般是查询体。
        // 这里统一尝试裁掉 CREATE [OR ALTER|OR REPLACE] VIEW ... AS 前缀，再按目标方言转换方括号标识符。
        Matcher matcher = SQLSERVER_VIEW_HEADER.matcher(text);
        if (matcher.find()) {
            text = text.substring(matcher.end()).trim();
        }
        if (type != null && type != DbType.SQLSERVER) {
            text = translateExpression(type, text);
        }
        return text;
    }

    /**
     * 视图定义里显式声明的列名列表（例如 {@code CREATE VIEW v (A,B) AS ...} 的 {@code (A,B)}）。
     * 原样返回带括号的文本；没有声明时返回 null。
     */
    public static String viewColumnList(TableDef view) {
        String text = rawViewText(view);
        if (text.isEmpty()) {
            return null;
        }
        Matcher matcher = SQLSERVER_VIEW_HEADER.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        String cols = matcher.group("cols");
        return isBlank(cols) ? null : cols.trim();
    }

    /** 原始视图定义文本（合并定义行、去掉 GO 与结尾分号）。 */
    private static String rawViewText(TableDef view) {
        if (view == null || view.getDefinition() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : view.getDefinition()) {
            if (line == null) {
                continue;
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty() || "GO".equalsIgnoreCase(trimmed) || "GO;".equalsIgnoreCase(trimmed)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(line);
        }
        String text = sb.toString().trim();
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).trim();
        }
        return text;
    }

    /** 视图定义缺失时给出可读的占位提示（用于生成有意义的报错/描述）。 */
    public static boolean hasViewDefinition(TableDef view) {
        return view != null && !isBlank(viewDefinition(view, DbType.SQLSERVER))
                && !"/* 缺少视图定义 */".equals(viewDefinition(view, DbType.SQLSERVER));
    }

    /* ------------------------------------------------------------ 注释文本 */

    /** 把注释文本转成 N'...'（SQL Server 扩展属性/注释用），并转义单引号。 */
    public static String commentLiteral(String comment) {
        String text = comment == null ? "" : comment.trim();
        return "N'" + text.replace("'", "''") + "'";
    }

    public static String textLiteral(String text) {
        return "'" + (text == null ? "" : text).replace("'", "''") + "'";
    }

    /** 标识符比较（大小写不敏感、容忍空白）。 */
    public static boolean nameEquals(String left, String right) {
        return left != null && right != null && left.trim().equalsIgnoreCase(right.trim());
    }

    /** 集合中是否包含给定名称（大小写不敏感）。 */
    public static boolean containsName(Collection<String> names, String name) {
        if (names == null) {
            return true;
        }
        for (String candidate : names) {
            if (nameEquals(candidate, name)) {
                return true;
            }
        }
        return false;
    }

    public static boolean containsAnyName(Collection<String> names, String name) {
        return names == null || containsName(names, name);
    }

    /** 安全取第一个元素。 */
    public static String first(Collection<String> values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (!isBlank(value)) {
                return value;
            }
        }
        return null;
    }

    public static boolean sameType(String left, String right) {
        return Objects.equals(upper(left), upper(right));
    }
}
