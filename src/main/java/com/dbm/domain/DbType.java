package com.dbm.domain;

import java.util.Locale;

/**
 * Supported database engines.
 */
public enum DbType {

    SQLSERVER("SQL Server", "com.microsoft.sqlserver.jdbc.SQLServerDriver", 1433),
    ORACLE("Oracle", "oracle.jdbc.OracleDriver", 1521),
    MYSQL("MySQL", "com.mysql.cj.jdbc.Driver", 3306),
    POSTGRESQL("PostgreSQL", "org.postgresql.Driver", 5432);

    private final String displayName;
    private final String driverClass;
    private final int defaultPort;

    DbType(String displayName, String driverClass, int defaultPort) {
        this.displayName = displayName;
        this.driverClass = driverClass;
        this.defaultPort = defaultPort;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getDriverClass() {
        return driverClass;
    }

    public int getDefaultPort() {
        return defaultPort;
    }

    /** Short code used by the frontend. */
    public String getCode() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static DbType fromCode(String code) {
        if (code == null || code.isBlank()) {
            return SQLSERVER;
        }
        for (DbType t : values()) {
            if (t.name().equalsIgnoreCase(code) || t.getCode().equalsIgnoreCase(code)) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown database type: " + code);
    }
}
