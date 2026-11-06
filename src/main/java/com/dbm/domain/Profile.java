package com.dbm.domain;

import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.annotation.JsonIgnore;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A stored database connection profile.
 *
 * <p>The password is persisted encrypted and is never exposed to the browser:
 * {@link #passwordEnc} is annotated {@link JsonIgnore}, the web layer works with
 * {@code ProfileForm} instead.</p>
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class Profile {

    private String id;
    private String name;
    private Role role;
    private DbType dbType;

    private String host;
    private Integer port;

    /**
     * Database name. For Oracle this may be a service name; when
     * {@link #oracleSid} is true it is treated as a SID.
     */
    private String database;

    private String username;

    /** AES-GCM encrypted password, base64. Never rendered or logged. */
    @JsonIgnore
    private String passwordEnc;

    /**
     * When true the profile is locked read-only by the operator. No DDL / DML is
     * ever executed through it.
     */
    private boolean readOnly;

    /** Optional explicit JDBC URL. Overrides host / port / database when set. */
    private String jdbcUrl;

    /** Extra JDBC connection properties. */
    @Builder.Default
    private Map<String, String> properties = new LinkedHashMap<>();

    /** Oracle only: treat {@link #database} as a SID instead of a service name. */
    private boolean oracleSid;

    /** Free-form remark shown in the UI. */
    private String remark;

    /**
     * 仅「旧库副本」使用：该副本备份还原自哪个正式旧库连接。
     * 导出正式合并脚本时，脚本头的「正式执行目标」即取此连接对应的库。
     */
    private String parentProfileId;

    /** 仅「旧库副本」使用：备份还原时的源库名（正式库当时的库名）。 */
    private String copiedDatabase;

    /** 仅「旧库副本」使用：副本创建的备份文件路径（服务器视角）。 */
    private String backupFilePath;

    /** 仅「旧库副本」使用：副本创建时间。 */
    private Instant copiedAt;

    private Instant createdAt;
    private Instant updatedAt;

    /** Last successful connectivity check. */
    private Instant lastCheckedAt;
    private String lastCheckMessage;

    public String effectiveJdbcUrl() {
        if (jdbcUrl != null && !jdbcUrl.isBlank()) {
            return jdbcUrl.trim();
        }
        int p = port == null ? dbType.getDefaultPort() : port;
        String db = database == null ? "" : database;
        return switch (dbType) {
            case SQLSERVER -> "jdbc:sqlserver://" + host + ":" + p
                    + ";databaseName=" + db
                    + ";encrypt=false;trustServerCertificate=true;loginTimeout=15";
            case MYSQL -> "jdbc:mysql://" + host + ":" + p + "/" + db
                    + "?useUnicode=true&characterEncoding=UTF-8&useSSL=false"
                    + "&allowPublicKeyRetrieval=true&serverTimezone=UTC&connectTimeout=15000"
                    + "&zeroDateTimeBehavior=CONVERT_TO_NULL";
            case POSTGRESQL -> "jdbc:postgresql://" + host + ":" + p + "/" + db
                    + "?connectTimeout=15&reWriteBatchedInserts=true";
            case ORACLE -> oracleSid
                    ? "jdbc:oracle:thin:@" + host + ":" + p + ":" + db
                    : "jdbc:oracle:thin:@//" + host + ":" + p + "/" + db;
        };
    }

    /** Masked URL safe for display and logging. */
    public String safeUrl() {
        return effectiveJdbcUrl();
    }

    public String displayName() {
        return (name == null || name.isBlank()) ? (dbType + " " + host + "/" + database) : name;
    }

    /** Shallow copy without credentials, used for JSON persistence of nested payloads. */
    public Profile withoutSecret() {
        Profile p = new Profile();
        p.id = id;
        p.name = name;
        p.role = role;
        p.dbType = dbType;
        p.host = host;
        p.port = port;
        p.database = database;
        p.username = username;
        p.readOnly = readOnly;
        p.jdbcUrl = jdbcUrl;
        p.properties = properties;
        p.oracleSid = oracleSid;
        p.remark = remark;
        p.parentProfileId = parentProfileId;
        p.copiedDatabase = copiedDatabase;
        p.backupFilePath = backupFilePath;
        p.copiedAt = copiedAt;
        return p;
    }
}
