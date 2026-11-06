package com.dbm.metadata;

import java.io.IOException;
import java.io.Reader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 元数据读取器共用的纯工具方法（本包内部使用）。
 * <p>
 * 这里只放与具体数据库无关的字符串/默认值归一化逻辑，方便单元测试。
 */
final class MetaSupport {

    private MetaSupport() {
    }

    /** 去掉首尾空白；空串返回 null。 */
    static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /** 规范化为大写；空串返回 null。 */
    static String upper(String s) {
        String t = trimToNull(s);
        return t == null ? null : t.toUpperCase(Locale.ROOT);
    }

    /** 是否包含指定片段（忽略大小写）。 */
    static boolean containsIgnoreCase(String haystack, String needle) {
        if (haystack == null || needle == null) {
            return false;
        }
        return haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    /**
     * 去掉表达式最外层多余的括号，支持多层（{@code ((0))} → {@code 0}）。
     * <p>
     * 只有首尾括号确实配对包裹整个表达式时才剥离；形如
     * {@code ([a]=1) AND ([b]=2)} 的表达式不会被误剥离。字符串字面量里的括号会被忽略。
     */
    static String stripOuterParens(String expr) {
        String s = trimToNull(expr);
        if (s == null) {
            return null;
        }
        while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
            if (!wrappedInSingleParenPair(s)) {
                break;
            }
            s = s.substring(1, s.length() - 1).trim();
        }
        return s.isEmpty() ? null : s;
    }

    /** 判断整个字符串是否恰好被一对最外层括号包裹。 */
    private static boolean wrappedInSingleParenPair(String s) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    // SQL 里连续两个引号表示转义
                    if (i + 1 < s.length() && s.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0 && i < s.length() - 1) {
                    return false;
                }
                if (depth < 0) {
                    return false;
                }
            }
        }
        return depth == 0;
    }

    /**
     * 归一化列默认值：去掉 {@code DEFAULT} 前缀、首尾空白和最外层多余括号。
     * <p>例如 {@code ((0))} → {@code 0}，{@code (getdate())} → {@code getdate()}。
     */
    static String normalizeDefault(String raw) {
        String s = trimToNull(raw);
        if (s == null) {
            return null;
        }
        if (s.length() >= 7 && s.regionMatches(true, 0, "DEFAULT", 0, 7)
                && (s.length() == 7 || Character.isWhitespace(s.charAt(7)))) {
            s = s.substring(7).trim();
        }
        // 列默认值写成 NULL 等价于没有默认值
        if (s.length() == 4 && s.equalsIgnoreCase("NULL")) {
            return null;
        }
        String stripped = stripOuterParens(s);
        return stripped;
    }

    /** 归一化生成列/CHECK 表达式：去首尾空白与外层多余括号。 */
    static String normalizeExpression(String raw) {
        return stripOuterParens(raw);
    }

    /** 取多行文本的第一行（用于 @@VERSION）。 */
    static String firstLine(String s) {
        if (s == null) {
            return null;
        }
        int idx = s.indexOf('\n');
        String line = idx < 0 ? s : s.substring(0, idx);
        return line.replace("\r", "").trim();
    }

    /** 视图定义拆成行；去掉首尾空白行（引擎常在定义前拼接换行），保留中间空行。 */
    static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        if (text == null) {
            return lines;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        for (String line : normalized.split("\n", -1)) {
            lines.add(line);
        }
        while (!lines.isEmpty() && lines.get(0).isBlank()) {
            lines.remove(0);
        }
        while (!lines.isEmpty() && lines.get(lines.size() - 1).isBlank()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    /** SQL Server 外键动作码 → 统一动作名（无动作时返回 NO ACTION）。 */
    static String referenceAction(int code) {
        return switch (code) {
            case 0 -> "NO ACTION";
            case 1 -> "CASCADE";
            case 2 -> "SET NULL";
            case 3 -> "SET DEFAULT";
            default -> null;
        };
    }

    /** 各引擎文本形式的外键动作 → 统一动作名；RESTRICT 语义等同 NO ACTION。 */
    static String referenceAction(String raw) {
        String s = upper(raw);
        if (s == null) {
            return null;
        }
        if (s.startsWith("RESTRICT") || s.startsWith("NO ACTION")) {
            return "NO ACTION";
        }
        if (s.startsWith("CASCADE")) {
            return "CASCADE";
        }
        if (s.startsWith("SET NULL")) {
            return "SET NULL";
        }
        if (s.startsWith("SET DEFAULT")) {
            return "SET DEFAULT";
        }
        return null;
    }

    /** PostgreSQL pg_constraint.confdeltype/confupdtype 单字符 → 统一动作名。 */
    static String pgReferenceAction(String code) {
        if (code == null || code.isEmpty()) {
            return null;
        }
        return switch (code.charAt(0)) {
            case 'a', 'r' -> "NO ACTION";
            case 'c' -> "CASCADE";
            case 'n' -> "SET NULL";
            case 'd' -> "SET DEFAULT";
            default -> null;
        };
    }

    /**
     * 读取可能的 LONG / LONGVARCHAR / text 大字段（Oracle LONG、MySQL longtext 等）。
     * 优先 {@code getString}，失败时退回字符流。
     */
    static String readLongText(ResultSet rs, String label) throws SQLException {
        try {
            return rs.getString(label);
        } catch (SQLException e) {
            try (Reader reader = rs.getCharacterStream(label)) {
                return readAll(reader);
            } catch (IOException io) {
                throw new SQLException("读取大字段失败: " + label, io);
            }
        }
    }

    /** 读取可能的 LONG 大字段（按列号）。 */
    static String readLongText(ResultSet rs, int index) throws SQLException {
        try {
            return rs.getString(index);
        } catch (SQLException e) {
            try (Reader reader = rs.getCharacterStream(index)) {
                return readAll(reader);
            } catch (IOException io) {
                throw new SQLException("读取大字段失败: 第 " + index + " 列", io);
            }
        }
    }

    private static String readAll(Reader reader) throws IOException {
        if (reader == null) {
            return null;
        }
        StringBuilder b = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        while ((n = reader.read(buf)) > 0) {
            b.append(buf, 0, n);
        }
        return b.toString();
    }

    /** ResultSet 可空整数列，null 保持 null。 */
    static Integer intOrNull(ResultSet rs, String label) throws SQLException {
        Object o = rs.getObject(label);
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        String s = o.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** ResultSet 可空长整数列，null 保持 null。 */
    static Long longOrNull(ResultSet rs, String label) throws SQLException {
        Object o = rs.getObject(label);
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        String s = o.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 去掉所有括号分组（用于从声明类型里提取基础类型名）。 */
    static String removeParenGroups(String type) {
        String s = trimToNull(type);
        if (s == null) {
            return null;
        }
        StringBuilder b = new StringBuilder(s.length());
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                b.append(ch);
            }
        }
        return b.toString().replaceAll("\\s+", " ").trim();
    }

    /** 预编译并绑定参数（所有元数据查询一律参数化，禁止拼接值）。 */
    static PreparedStatement prepare(Connection conn, String sql, Object... params) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(sql);
        try {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
        } catch (SQLException e) {
            ps.close();
            throw e;
        }
        return ps;
    }

    /** 查询单列多行字符串。 */
    static List<String> queryStrings(Connection conn, String sql, Object... params) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = prepare(conn, sql, params); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** 查询单值，无结果行时返回 null。 */
    static String queryString(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = prepare(conn, sql, params); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /** 查询单值 long，无结果行或为 NULL 时返回默认值。 */
    static long queryLong(Connection conn, String sql, long defaultValue, Object... params) throws SQLException {
        try (PreparedStatement ps = prepare(conn, sql, params); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return defaultValue;
            }
            long v = rs.getLong(1);
            return rs.wasNull() ? defaultValue : v;
        }
    }

    /** 多个片段用 ", " 连接；空集合返回 null。 */
    static String joinExtras(List<String> parts) {
        List<String> clean = new ArrayList<>();
        for (String p : parts) {
            String t = trimToNull(p);
            if (t != null) {
                clean.add(t);
            }
        }
        return clean.isEmpty() ? null : String.join(", ", clean);
    }
}
