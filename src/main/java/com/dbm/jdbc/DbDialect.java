package com.dbm.jdbc;

import java.util.Locale;

import com.dbm.domain.DbType;

/**
 * Small set of dialect helpers shared by the metadata, diff, sync and clone
 * engines: identifier quoting, literal escaping, qualified names and row limits.
 */
public final class DbDialect {

    private DbDialect() {
    }

    /** Quotes an identifier for the given dialect. */
    public static String quote(DbType type, String identifier) {
        if (identifier == null) {
            return "NULL";
        }
        return switch (type) {
            case SQLSERVER -> "[" + identifier.replace("]", "]]") + "]";
            case MYSQL -> "`" + identifier.replace("`", "``") + "`";
            case ORACLE, POSTGRESQL -> "\"" + identifier.replace("\"", "\"\"") + "\"";
        };
    }

    /** {@code schema.table} (schema omitted when blank). */
    public static String qualify(DbType type, String schema, String table) {
        if (schema == null || schema.isBlank()) {
            return quote(type, table);
        }
        return quote(type, schema) + "." + quote(type, table);
    }

    /** {@code database.schema.table} for cross-database references. */
    public static String qualifyDb(DbType type, String database, String schema, String table) {
        StringBuilder b = new StringBuilder();
        if (database != null && !database.isBlank()) {
            b.append(quote(type, database)).append('.');
        }
        if (schema != null && !schema.isBlank()) {
            b.append(quote(type, schema)).append('.');
        }
        b.append(quote(type, table));
        return b.toString();
    }

    /** Single-quoted SQL string literal. */
    public static String literal(DbType type, String value) {
        if (value == null) {
            return "NULL";
        }
        String escaped = value.replace("'", "''");
        if (type == DbType.MYSQL) {
            escaped = escaped.replace("\\", "\\\\");
        }
        return "'" + escaped + "'";
    }

    /**
     * Adds a row limit to a complete SELECT statement. SQL Server needs
     * {@code TOP (n)} injected after {@code SELECT [DISTINCT]}, every other
     * dialect appends {@code LIMIT n}.
     */
    public static String applyLimit(DbType type, String sql, long limit) {
        if (limit <= 0) {
            return sql;
        }
        if (type == DbType.SQLSERVER) {
            String s = sql;
            int idx = indexOfKeyword(s, "SELECT");
            if (idx < 0) {
                return s;
            }
            int insertAt = idx + "SELECT".length();
            String rest = s.substring(insertAt).stripLeading();
            String upper = rest.toUpperCase(Locale.ROOT);
            int skip = -1;
            if (upper.startsWith("DISTINCT")) {
                skip = "DISTINCT".length();
            } else if (upper.startsWith("ALL")) {
                skip = "ALL".length();
            }
            if (skip > 0) {
                insertAt = s.length() - rest.length() + skip;
            }
            return s.substring(0, insertAt) + " TOP (" + limit + ") " + s.substring(insertAt);
        }
        return "SELECT * FROM (" + sql + ") dbm_limit_wrap LIMIT " + limit;
    }

    private static int indexOfKeyword(String sql, String keyword) {
        String upper = sql.toUpperCase(Locale.ROOT);
        int i = 0;
        while (true) {
            int idx = upper.indexOf(keyword, i);
            if (idx < 0) {
                return -1;
            }
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(upper.charAt(idx - 1));
            int end = idx + keyword.length();
            boolean rightOk = end >= upper.length() || !Character.isLetterOrDigit(upper.charAt(end));
            if (leftOk && rightOk) {
                return idx;
            }
            i = idx + 1;
        }
    }

    /** The schema that holds the catalog for the dialect (for information_schema use). */
    public static String informationSchema(DbType type) {
        return switch (type) {
            case SQLSERVER -> "INFORMATION_SCHEMA";
            case MYSQL -> "information_schema";
            case ORACLE -> "ALL_TABLES";
            case POSTGRESQL -> "information_schema";
        };
    }

    /**
     * Normalises an object name for comparison. Oracle stores unquoted names in
     * upper case while MySQL and PostgreSQL use lower case, so comparisons are
     * case-insensitive across the board.
     */
    public static String normalizeName(String name) {
        return name == null ? null : name.strip().toLowerCase(Locale.ROOT);
    }

    /** True when the dialect supports {@code CREATE TABLE IF NOT EXISTS}. */
    public static boolean supportsIfNotExists(DbType type) {
        return type != DbType.ORACLE && type != DbType.SQLSERVER;
    }
}
