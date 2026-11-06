package com.dbm.safety;

import java.util.*;
import java.util.regex.*;

import org.springframework.stereotype.Component;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;

import lombok.extern.slf4j.Slf4j;

/**
 * Central decision point for "may this operation write to this database?".
 *
 * <p>Every DDL / DML / copy operation must pass through {@link #assertWritable}
 * before a connection is opened. The rules are:</p>
 * <ol>
 *   <li>a target profile with role {@link Role#OLD} is <em>never</em> writable;</li>
 *   <li>a profile flagged {@code readOnly} is <em>never</em> writable;</li>
 *   <li>the resolved database name must not appear in {@code protected-databases}
 *       (default: {@code scc}, the original database);</li>
 *   <li>a database may only be created under a name that passes
 *       {@link #assertCreatableDatabaseName}.</li>
 * </ol>
 */
@Slf4j
@Component
public class DatabaseGuard {

    private static final Pattern SAFE_DB_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    private static final Pattern SQLSERVER_DB = Pattern.compile(
            "(?i)(?:databaseName|database)\\s*=\\s*([^;\\s&]+)");

    private final DbMergeProperties properties;

    public DatabaseGuard(DbMergeProperties properties) {
        this.properties = properties;
    }

    // ------------------------------------------------------------------ checks

    /**
     * Verifies that {@code target} may be written to and returns the resolved
     * database name.
     *
     * @param target  connection profile about to receive writes
     * @param action  human readable action name, used in the error message
     * @return the resolved database name
     * @throws SafetyException when writing is not allowed
     */
    public String assertWritable(Profile target, String action) {
        if (target == null) {
            throw new SafetyException("没有选择目标数据库连接，操作已取消。");
        }
        String db = resolveDatabaseName(target);
        if (target.getRole() == Role.OLD) {
            throw new SafetyException("安全策略拒绝：" + action
                    + " 不能以旧数据库（源库）作为目标。旧数据库在整个工具中永远是只读的。");
        }
        if (target.isReadOnly()) {
            throw new SafetyException("安全策略拒绝：" + action
                    + " 的目标连接「" + target.displayName() + "」被标记为只读，无法写入。");
        }
        if (isProtected(db)) {
            throw new SafetyException("安全策略拒绝：" + action
                    + " 的目标数据库「" + db + "」在受保护列表中，禁止任何写入。");
        }
        if (properties.isRequireWritableTarget() && db == null) {
            throw new SafetyException("安全策略拒绝：无法解析目标连接对应的数据库名称。");
        }
        return db;
    }

    /** Verifies a name that the tool is about to {@code CREATE DATABASE}. */
    public void assertCreatableDatabaseName(String name) {
        if (name == null || name.isBlank()) {
            throw new SafetyException("新数据库名称不能为空。");
        }
        String n = name.strip();
        if (!SAFE_DB_NAME.matcher(n).matches()) {
            throw new SafetyException("新数据库名称只能包含字母、数字和下划线，且不能以数字开头：" + n);
        }
        if (isProtected(n)) {
            throw new SafetyException("新数据库名称「" + n + "」在受保护列表中，不能作为复制目标。");
        }
    }

    /** True when the database name is configured as protected. */
    public boolean isProtected(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            return false;
        }
        String n = databaseName.strip().toLowerCase(Locale.ROOT);
        for (String p : properties.getProtectedDatabases()) {
            if (p == null || p.isBlank()) {
                continue;
            }
            if (p.strip().toLowerCase(Locale.ROOT).equals(n)) {
                return true;
            }
        }
        return false;
    }

    /** True when the table name matches one of the high-risk patterns. */
    public boolean isHighRiskTable(String tableName) {
        if (tableName == null || properties.getHighRiskTablePatterns().isEmpty()) {
            return false;
        }
        for (String regex : properties.getHighRiskTablePatterns()) {
            try {
                if (Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(tableName).matches()) {
                    return true;
                }
            } catch (PatternSyntaxException e) {
                log.warn("忽略非法的高风险表匹配表达式 {}", regex);
            }
        }
        return false;
    }

    public List<String> protectedDatabases() {
        return Collections.unmodifiableList(properties.getProtectedDatabases());
    }

    /**
     * Resolves the database name a profile is connected to, honouring an
     * explicit JDBC URL when present.
     */
    public String resolveDatabaseName(Profile profile) {
        if (profile == null) {
            return null;
        }
        String url = profile.getJdbcUrl();
        if (url != null && !url.isBlank()) {
            if (profile.getDbType() != null) {
                switch (profile.getDbType()) {
                    case SQLSERVER: {
                        Matcher m = SQLSERVER_DB.matcher(url);
                        if (m.find()) {
                            return m.group(1).replace("'", "").replace("\"", "").strip();
                        }
                        break;
                    }
                    case MYSQL:
                    case POSTGRESQL: {
                        int q = url.indexOf('?');
                        String base = q >= 0 ? url.substring(0, q) : url;
                        int slash = base.lastIndexOf('/');
                        if (slash > 0 && slash + 1 < base.length()) {
                            return base.substring(slash + 1).strip();
                        }
                        break;
                    }
                    case ORACLE: {
                        int slash = url.lastIndexOf('/');
                        if (slash > 0) {
                            return url.substring(slash + 1).strip();
                        }
                        int colon = url.lastIndexOf(':');
                        if (colon > 0) {
                            return url.substring(colon + 1).strip();
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        }
        return profile.getDatabase() == null ? null : profile.getDatabase().strip();
    }
}
