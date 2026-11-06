package com.dbm.safety;

import java.util.*;

/**
 * Static analysis of SQL text used to decide whether a statement is safe to run
 * on a read-only (source) connection.
 *
 * <p>The detector is deliberately <strong>deny-by-default</strong>: anything it
 * cannot prove to be a pure read is classified as {@link Classification#WRITE}
 * and rejected. It is a defence-in-depth layer on top of the JDBC proxy and the
 * database guard, never the only one.</p>
 */
public final class SqlWriteDetector {

    public enum Classification {
        /** Proven to be a read-only query. */
        READ_ONLY,
        /** Provably or probably mutating. */
        WRITE,
        /** Empty or unparsable. */
        UNKNOWN
    }

    /** Words that turn a {@code WITH} query into a data-modifying CTE. */
    private static final Set<String> WITH_TAIL_WRITES = Set.of(
            "INSERT", "UPDATE", "DELETE", "MERGE", "UPSERT", "REPLACE", "TRUNCATE");

    /**
     * Keywords that may legitimately head a read-only statement. {@code SELECT}
     * and {@code WITH} are handled separately because they can embed writes.
     */
    private static final Set<String> READ_HEADS = Set.of(
            "SELECT", "WITH", "VALUES", "TABLE", "SHOW", "DESC", "DESCRIBE",
            "EXPLAIN", "HELP");

    private SqlWriteDetector() {
    }

    /** @return classification of a single SQL statement. */
    public static Classification classify(String sql) {
        if (sql == null || sql.isBlank()) {
            return Classification.UNKNOWN;
        }
        String s;
        try {
            s = sanitize(sql);
        } catch (RuntimeException e) {
            return Classification.UNKNOWN;
        }
        s = s.strip();
        if (s.isEmpty()) {
            return Classification.UNKNOWN;
        }

        // More than one statement is never allowed on a read-only connection:
        // "SELECT 1; DROP TABLE t" would otherwise pass on its first keyword.
        List<String> parts = splitTopLevelStatements(s);
        if (parts.isEmpty()) {
            return Classification.UNKNOWN;
        }
        if (parts.size() != 1) {
            return Classification.WRITE;
        }
        s = parts.get(0).strip();
        if (s.isEmpty()) {
            return Classification.UNKNOWN;
        }

        List<String> words = topLevelWords(s);
        if (words.isEmpty()) {
            return Classification.UNKNOWN;
        }
        String head = words.get(0);

        if ("SELECT".equals(head)) {
            return selectIsSafe(s, words) ? Classification.READ_ONLY : Classification.WRITE;
        }
        if ("WITH".equals(head)) {
            return withIsSafe(s, words) ? Classification.READ_ONLY : Classification.WRITE;
        }
        if (READ_HEADS.contains(head)) {
            // SHOW / DESC / EXPLAIN / TABLE / VALUES are catalog reads without
            // any write-capable tail in the dialects we support. Still refuse if
            // a write word shows up (EXPLAIN ANALYZE runs the statement, so it is
            // not accepted at all).
            if ("EXPLAIN".equals(head)) {
                return Classification.WRITE;
            }
            for (String w : words) {
                if ("INTO".equals(w) || "FOR".equals(w) && words.contains("UPDATE")) {
                    return Classification.WRITE;
                }
            }
            return Classification.READ_ONLY;
        }
        return Classification.WRITE;
    }

    /** Convenience: true when the statement may run on a read-only connection. */
    public static boolean isReadOnly(String sql) {
        return classify(sql) == Classification.READ_ONLY;
    }

    /** Throws when the statement is not provably read-only. */
    public static void assertReadOnly(String sql) {
        if (!isReadOnly(sql)) {
            throw new ReadOnlyViolationException(
                    "拒绝执行：该 SQL 不是只读查询，源数据库连接禁止任何写操作。原语句："
                            + abbreviate(sql));
        }
    }

    // ---------------------------------------------------------------- internals

    private static boolean selectIsSafe(String s, List<String> words) {
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            if ("INTO".equals(w)) {
                return false; // SELECT ... INTO creates a table (T-SQL)
            }
            if ("FOR".equals(w) && i + 1 < words.size()
                    && ("UPDATE".equals(words.get(i + 1)) || "SHARE".equals(words.get(i + 1)))) {
                return false; // row locks
            }
        }
        // Lock hints live inside a parenthesised table hint clause, so they are
        // not visible in the depth-0 word list. Reject them explicitly.
        return !containsWord(s, "UPDLOCK") && !containsWord(s, "XLOCK")
                && !containsWord(s, "TABLOCKX") && !containsWord(s, "HOLDLOCK")
                && !containsWord(s, "TABLOCK");
    }

    private static boolean containsWord(String sanitized, String word) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)(?<![A-Za-z0-9_$#])" + word + "(?![A-Za-z0-9_$#])")
                .matcher(sanitized);
        return m.find();
    }

    /**
     * {@code WITH cte AS (SELECT ...) SELECT ...} is fine; {@code WITH ... INSERT}
     * / {@code UPDATE} / {@code DELETE} / {@code MERGE} is not.
     */
    private static boolean withIsSafe(String s, List<String> words) {
        int mainSelect = -1;
        for (int i = 1; i < words.size(); i++) {
            if ("SELECT".equals(words.get(i))) {
                mainSelect = i;
                break;
            }
        }
        if (mainSelect < 0) {
            return false;
        }
        // A CTE prefix is "name AS (...)" repeated, so nothing mutating can
        // appear at depth 0 before the main SELECT.
        for (int i = 1; i < mainSelect; i++) {
            if (WITH_TAIL_WRITES.contains(words.get(i))) {
                return false;
            }
        }
        // The main query must itself be a plain SELECT.
        for (int i = mainSelect; i < words.size(); i++) {
            String w = words.get(i);
            if ("INTO".equals(w)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Replaces comments, string literals and quoted identifiers with opaque
     * placeholders so that keyword scanning cannot be fooled by
     * {@code SELECT 'DROP TABLE x'} or {@code WHERE note = '--'}.
     */
    static String sanitize(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i = skipToLineEnd(sql, i);
                out.append(' ');
                continue;
            }
            if (c == '#' && isLineCommentStart(sql, i)) {
                i = skipToLineEnd(sql, i);
                out.append(' ');
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                i = skipBlockComment(sql, i);
                out.append(' ');
                continue;
            }
            if (c == '\'') {
                i = skipQuoted(sql, i, '\'', true);
                out.append(" ~ ");
                continue;
            }
            if (c == '"') {
                i = skipQuoted(sql, i, '"', false);
                out.append(" ~ ");
                continue;
            }
            if (c == '`') {
                i = skipQuoted(sql, i, '`', false);
                out.append(" ~ ");
                continue;
            }
            if (c == '[') {
                i = skipBracketIdent(sql, i);
                out.append(" ~ ");
                continue;
            }
            if (c == '$') {
                int end = dollarQuoteEnd(sql, i);
                if (end > i) {
                    i = end;
                    out.append(" ~ ");
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean isLineCommentStart(String sql, int i) {
        for (int j = i - 1; j >= 0; j--) {
            char p = sql.charAt(j);
            if (p == '\n' || p == '\r') {
                return true;
            }
            if (!Character.isWhitespace(p)) {
                return false;
            }
        }
        return true;
    }

    private static int skipToLineEnd(String sql, int i) {
        int n = sql.length();
        while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static int skipBlockComment(String sql, int start) {
        // T-SQL allows nesting, so track depth.
        int depth = 0;
        int i = start;
        int n = sql.length();
        while (i < n) {
            if (sql.charAt(i) == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                depth++;
                i += 2;
            } else if (sql.charAt(i) == '*' && i + 1 < n && sql.charAt(i + 1) == '/') {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return n;
    }

    private static int skipQuoted(String sql, int start, char quote, boolean backslashEscapes) {
        int i = start + 1;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (backslashEscapes && c == '\\' && i + 1 < n) {
                i += 2;
                continue;
            }
            if (c == quote) {
                if (i + 1 < n && sql.charAt(i + 1) == quote) {
                    i += 2; // doubled quote
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    private static int skipBracketIdent(String sql, int start) {
        int i = start + 1;
        int n = sql.length();
        while (i < n) {
            if (sql.charAt(i) == ']') {
                if (i + 1 < n && sql.charAt(i + 1) == ']') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    /** @return end index of a {@code $tag$...$tag$} literal, or {@code start} if none. */
    private static int dollarQuoteEnd(String sql, int start) {
        int n = sql.length();
        int j = start + 1;
        while (j < n) {
            char c = sql.charAt(j);
            if (c == '$') {
                String tag = sql.substring(start, j + 1);
                int close = sql.indexOf(tag, j + 1);
                return close < 0 ? n : close + tag.length();
            }
            if (!Character.isLetterOrDigit(c) && c != '_') {
                return start;
            }
            j++;
        }
        return start;
    }

    /** Splits on depth-0 semicolons; trailing empty fragments are dropped. */
    static List<String> splitTopLevelStatements(String sanitized) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        int n = sanitized.length();
        for (int i = 0; i < n; i++) {
            char c = sanitized.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth = Math.max(0, depth - 1);
            } else if (c == ';' && depth == 0) {
                String p = sanitized.substring(start, i).strip();
                if (!p.isEmpty()) {
                    parts.add(p);
                }
                start = i + 1;
            }
        }
        String tail = sanitized.substring(start).strip();
        if (!tail.isEmpty()) {
            parts.add(tail);
        }
        // A single trailing ";" yields exactly one part. More parts => many statements.
        return parts;
    }

    /** Case-normalised words that appear at parenthesis depth 0. */
    static List<String> topLevelWords(String sanitized) {
        List<String> words = new ArrayList<>();
        int depth = 0;
        int n = sanitized.length();
        int i = 0;
        while (i < n) {
            char c = sanitized.charAt(i);
            if (c == '(') {
                depth++;
                i++;
                continue;
            }
            if (c == ')') {
                depth = Math.max(0, depth - 1);
                i++;
                continue;
            }
            if (Character.isLetter(c)) {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(sanitized.charAt(j)) || sanitized.charAt(j) == '_'
                        || sanitized.charAt(j) == '$' || sanitized.charAt(j) == '#')) {
                    j++;
                }
                if (depth == 0) {
                    words.add(sanitized.substring(i, j).toUpperCase(Locale.ROOT));
                }
                i = j;
                continue;
            }
            i++;
        }
        return words;
    }

    private static String abbreviate(String sql) {
        if (sql == null) {
            return "null";
        }
        String t = sql.replaceAll("\\s+", " ").strip();
        return t.length() <= 300 ? t : t.substring(0, 300) + "...";
    }
}
