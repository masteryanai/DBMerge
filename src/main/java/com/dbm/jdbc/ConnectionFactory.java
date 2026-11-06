package com.dbm.jdbc;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.safety.*;

import lombok.extern.slf4j.Slf4j;

/**
 * Creates raw JDBC connections and is the only place in the application that
 * calls {@link DriverManager#getConnection}.
 *
 * <p>Read-only connections are always wrapped by
 * {@link ReadOnlyConnectionProxy}; writable connections are only handed out
 * after {@link DatabaseGuard#assertWritable} approved the target.</p>
 */
@Slf4j
@Component
public class ConnectionFactory {

    private final SecretCipher cipher;
    private final DatabaseGuard guard;
    private final AuditService audit;
    private final Set<DbType> loadedDrivers = ConcurrentHashMap.newKeySet();

    public ConnectionFactory(SecretCipher cipher, DatabaseGuard guard, AuditService audit) {
        this.cipher = cipher;
        this.guard = guard;
        this.audit = audit;
    }

    /** Result of a connectivity test. */
    public record TestResult(boolean healthy,
                             String serverVersion,
                             String database,
                             String message,
                             long millis) {
    }

    // ------------------------------------------------------------- read only

    /**
     * Opens a connection that can only execute read-only SQL. Used for every
     * read of the source database and for catalog reads in general.
     */
    public Connection openReadOnly(Profile profile) throws SQLException {
        Connection raw = openRaw(profile, null);
        try {
            raw.setAutoCommit(true);
            String applied = ReadOnlyConnectionProxy.applySessionReadOnly(raw,
                    raw.getMetaData().getDatabaseProductName());
            audit.info("CONNECT_READONLY", label(profile), applied);
            return ReadOnlyConnectionProxy.wrap(raw, label(profile));
        } catch (SQLException | RuntimeException e) {
            JdbcUtil.closeQuietly(raw);
            throw e;
        }
    }

    // -------------------------------------------------------------- writable

    /**
     * Opens a writable connection after the guard approved {@code profile} as a
     * target for {@code action}.
     */
    public Connection openWritable(Profile profile, String action) throws SQLException {
        String db = guard.assertWritable(profile, action);
        audit.allowed(action, label(profile), "目标数据库=" + db);
        Connection raw = openRaw(profile, null);
        raw.setAutoCommit(true);
        return raw;
    }

    /**
     * Opens a writable connection to a different database on the same server
     * (used to {@code CREATE DATABASE} from a maintenance database).
     */
    public Connection openWritableAs(Profile profile, String database, String action)
            throws SQLException {
        guard.assertWritable(profile, action);
        guard.assertCreatableDatabaseName(database);
        audit.allowed(action, label(profile), "服务器级操作，目标数据库=" + database);
        Connection raw = openRaw(profile, database);
        raw.setAutoCommit(true);
        return raw;
    }

    /**
     * 打开一个「物理备份」用的维护连接（连到 master）。
     * <p>
     * BACKUP ... WITH COPY_ONLY 对源库是只读语义（不修改数据、不打断备份链），因此允许对
     * 旧库 / 受保护库执行；但本连接<b>只应</b>用于 {@code BackupRestoreDetector} 白名单内的
     * BACKUP / SERVERPROPERTY 查询，写入仍会被 {@code DatabaseGuard} 拦截。
     */
    public Connection openBackupRestoreSource(Profile profile, String action) throws SQLException {
        if (profile == null) {
            throw new SafetyException("源连接配置不能为空。");
        }
        if (profile.getDbType() != DbType.SQLSERVER) {
            throw new SafetyException("物理备份/还原仅支持 SQL Server。");
        }
        audit.allowed(action, label(profile), "备份源服务器（BACKUP DATABASE ... WITH COPY_ONLY，只读语义）");
        Connection raw = openRaw(profile, "master");
        raw.setAutoCommit(true);
        return raw;
    }

    /**
     * 打开一个「物理还原」用的维护连接（连到 master，服务器级操作）。
     * 目标必须通过 {@code DatabaseGuard.assertWritable}；副本库本身另由
     * {@code DatabaseGuard.assertCreatableDatabaseName} 校验。
     */
    public Connection openBackupRestoreTarget(Profile profile, String action) throws SQLException {
        String db = guard.assertWritable(profile, action);
        audit.allowed(action, label(profile), "还原目标服务器（master 维护连接，当前库=" + db + "）");
        Connection raw = openRaw(profile, "master");
        raw.setAutoCommit(true);
        return raw;
    }

    // ------------------------------------------------------------------- test

    /** Tests connectivity without remembering the result on the profile. */
    public TestResult test(Profile profile) {
        long start = System.currentTimeMillis();
        try {
            loadDriver(profile.getDbType());
            Properties info = baseProperties(profile);
            try (Connection c = DriverManager.getConnection(
                    profile.effectiveJdbcUrl(), info)) {
                String version = "unknown";
                String product = "unknown";
                try {
                    DatabaseMetaData md = c.getMetaData();
                    version = md.getDatabaseProductVersion();
                    product = md.getDatabaseProductName();
                } catch (SQLException ignored) {
                    // some proxies do not allow metadata access
                }
                String db = JdbcUtil.currentDatabase(c);
                return new TestResult(true, product + " " + version, db,
                        "连接成功", System.currentTimeMillis() - start);
            }
        } catch (Exception e) {
            return new TestResult(false, null, null,
                    "连接失败：" + rootMessage(e), System.currentTimeMillis() - start);
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Resolves a stored profile's plaintext password. */
    public String password(Profile profile) {
        return cipher.decrypt(profile.getPasswordEnc());
    }

    private Connection openRaw(Profile profile, String databaseOverride) throws SQLException {
        loadDriver(profile.getDbType());
        String url = databaseOverride == null
                ? profile.effectiveJdbcUrl()
                : urlWithDatabase(profile, databaseOverride);
        Properties info = baseProperties(profile);
        try {
            return DriverManager.getConnection(url, info);
        } catch (SQLException e) {
            audit.error("CONNECT", label(profile), "失败：" + rootMessage(e) + " url=" + url);
            throw new SQLException("无法连接到数据库「" + profile.displayName() + "」：" + rootMessage(e), e);
        }
    }

    private Properties baseProperties(Profile profile) {
        Properties info = new Properties();
        if (profile.getUsername() != null) {
            info.setProperty("user", profile.getUsername());
        }
        String pwd = password(profile);
        if (pwd != null) {
            info.setProperty("password", pwd);
        }
        if (profile.getProperties() != null) {
            profile.getProperties().forEach((k, v) -> {
                if (k != null && v != null) {
                    info.setProperty(k, v);
                }
            });
        }
        info.setProperty("ApplicationName", "DBMerge");
        return info;
    }

    /** Rebuilds the JDBC URL of a profile pointing at another database. */
    public String urlWithDatabase(Profile profile, String database) {
        DbType type = profile.getDbType();
        int p = profile.getPort() == null ? type.getDefaultPort() : profile.getPort();
        String current = profile.getDatabase() == null ? "" : profile.getDatabase();
        String url = profile.effectiveJdbcUrl();
        return switch (type) {
            case SQLSERVER -> {
                String replaced = url.replaceAll("(?i)(databaseName|database)=[^;]*",
                        "databaseName=" + database);
                yield replaced.contains("databaseName=") || replaced.contains("database=")
                        ? replaced
                        : url + (url.endsWith(";") ? "" : ";") + "databaseName=" + database;
            }
            case MYSQL, POSTGRESQL -> {
                int q = url.indexOf('?');
                String base = q >= 0 ? url.substring(0, q) : url;
                String query = q >= 0 ? url.substring(q) : "";
                int slash = base.lastIndexOf('/');
                String prefix = slash >= 0 ? base.substring(0, slash + 1) : base + "/";
                yield prefix + database + query;
            }
            case ORACLE -> url.replace(current, database);
        };
    }

    private void loadDriver(DbType type) {
        if (type == null || !loadedDrivers.add(type)) {
            return;
        }
        try {
            Class.forName(type.getDriverClass());
        } catch (ClassNotFoundException e) {
            loadedDrivers.remove(type);
            throw new IllegalStateException(
                    "缺少 " + type.getDisplayName() + " 的 JDBC 驱动：" + type.getDriverClass(), e);
        }
    }

    private String label(Profile profile) {
        if (profile == null) {
            return "null";
        }
        Role role = profile.getRole();
        return (role == null ? "" : role.name() + "/") + profile.displayName();
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return m == null ? t.getClass().getSimpleName() : m.strip();
    }
}
