package com.dbm.domain;

import java.time.Instant;
import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Result of a schema comparison between two snapshots.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SchemaDiff {

    private String id;
    private Instant createdAt;
    private long durationMs;
    private String oldProfileId;
    private String oldProfileName;
    private String newProfileId;
    private String newProfileName;
    private DiffSummary summary;
    @Builder.Default
    private List<TableDiff> tables = new ArrayList<>();
    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    public TableDiff table(String key) {
        if (tables == null || key == null) {
            return null;
        }
        for (TableDiff t : tables) {
            if (t.key().equalsIgnoreCase(key)) {
                return t;
            }
        }
        return null;
    }

    public List<TableDiff> changedTables() {
        if (tables == null) {
            return List.of();
        }
        return tables.stream()
                .filter(t -> t.getChange() != null && t.getChange().isChange())
                .toList();
    }
}
