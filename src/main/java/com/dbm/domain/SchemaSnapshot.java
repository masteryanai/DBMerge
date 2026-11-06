package com.dbm.domain;

import java.time.Instant;
import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A complete structural snapshot of one database.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SchemaSnapshot {

    /** Stable id used to reference this snapshot from a schema comparison. */
    private String id;
    private String profileId;
    private String profileName;
    private DbType dbType;
    private String databaseName;
    private String serverVersion;
    private Instant capturedAt;
    private long durationMs;
    @Builder.Default
    private List<TableDef> tables = new ArrayList<>();
    @Builder.Default
    private List<String> schemas = new ArrayList<>();
    /** Objects the reader could not introspect, with the reason. */
    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    public TableDef table(String schema, String name) {
        if (tables == null) {
            return null;
        }
        for (TableDef t : tables) {
            if (eq(t.getSchema(), schema) && eq(t.getName(), name)) {
                return t;
            }
        }
        return null;
    }

    public TableDef table(String key) {
        if (tables == null || key == null) {
            return null;
        }
        for (TableDef t : tables) {
            if (t.key().equalsIgnoreCase(key)) {
                return t;
            }
        }
        return null;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equalsIgnoreCase(b);
    }

    public int tableCount() {
        return tables == null ? 0 : (int) tables.stream().filter(t -> !t.isView()).count();
    }

    public int viewCount() {
        return tables == null ? 0 : (int) tables.stream().filter(TableDef::isView).count();
    }
}
