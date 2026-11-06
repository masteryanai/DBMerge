package com.dbm.domain;

import java.time.Instant;
import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Result of a data comparison between two databases.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DataDiff {

    private String id;
    private Instant createdAt;
    private long durationMs;
    private String oldProfileId;
    private String oldProfileName;
    private String newProfileId;
    private String newProfileName;

    private int tablesCompared;
    private int tablesWithDiff;
    private long totalInserted;
    private long totalUpdated;
    private long totalDeleted;

    @Builder.Default
    private List<TableDataDiff> tables = new ArrayList<>();
    @Builder.Default
    private List<String> warnings = new ArrayList<>();
    /** Directory holding the paged row detail files for this run. */
    private String storageDir;

    public TableDataDiff table(String key) {
        if (tables == null || key == null) {
            return null;
        }
        for (TableDataDiff t : tables) {
            if (t.key().equalsIgnoreCase(key)) {
                return t;
            }
        }
        return null;
    }

    public List<TableDataDiff> diffTables() {
        if (tables == null) {
            return List.of();
        }
        return tables.stream().filter(TableDataDiff::hasDiff).toList();
    }

    public boolean hasChanges() {
        return totalInserted + totalUpdated + totalDeleted > 0;
    }
}
