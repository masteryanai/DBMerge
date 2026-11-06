package com.dbm.config;

import java.nio.file.*;
import java.util.*;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * Externalised configuration of the tool (see {@code application.yml}).
 */
@Data
@Component
@ConfigurationProperties(prefix = "dbmerge")
public class DbMergeProperties {

    /** Directory holding the tool's own metadata (profiles, history, audit). */
    private String dataDir = "./data";

    /** Lifetime of a confirmation token in seconds. */
    private int confirmTokenTtlSeconds = 300;

    /** Hard cap of rows compared per table in one data-diff run (0 = unlimited). */
    private long dataDiffMaxRowsPerTable = 2_000_000L;

    /** Fetch / insert batch size used by the streaming engine. */
    private int dataBatchSize = 2000;

    /** Regex (case-insensitive) matching tables that need an explicit warning. */
    private List<String> highRiskTablePatterns = new ArrayList<>();

    /** Database names that must never receive a write, in any circumstance. */
    private List<String> protectedDatabases = new ArrayList<>();

    /** Refuse to run DDL/DML when the chosen target profile is not writable. */
    private boolean requireWritableTarget = true;

    /** Upper bound of difference rows kept in memory as a preview. */
    private int previewRowLimit = 200;

    /** Maximum statements accepted in one generated script. */
    private int maxStatementsPerScript = 200_000;

    /** How long a single long-running job may take before it is aborted. */
    private int jobTimeoutMinutes = 120;

    /**
     * Connection profiles created on first start when no {@code profiles.json}
     * exists yet. Convenience only: the passwords are encrypted immediately and
     * can be edited or deleted in the UI afterwards.
     */
    private List<SeedProfile> seedProfiles = new ArrayList<>();

    /** Bootstrapping definition of a connection profile. */
    @Data
    public static class SeedProfile {
        private String name;
        private String role = "OTHER";
        private String dbType = "SQLSERVER";
        private String host = "localhost";
        private Integer port;
        private String database;
        private String username;
        private String password;
        private boolean readOnly;
        private String remark;
    }

    public Path dataPath() {
        return Paths.get(dataDir).toAbsolutePath().normalize();
    }

    public Path resolveData(String child) {
        return dataPath().resolve(child);
    }
}
