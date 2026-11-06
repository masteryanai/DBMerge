package com.dbm.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Aggregate counters for a schema comparison.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DiffSummary {

    private int tablesCompared;
    private int tablesAdded;
    private int tablesRemoved;
    private int tablesModified;
    private int tablesUnchanged;

    private int columnsAdded;
    private int columnsRemoved;
    private int columnsModified;

    private int indexesAdded;
    private int indexesRemoved;
    private int indexesModified;

    private int constraintsAdded;
    private int constraintsRemoved;
    private int constraintsModified;

    private int breakingChanges;

    public int totalChanges() {
        return tablesAdded + tablesRemoved + tablesModified
                + columnsAdded + columnsRemoved + columnsModified
                + indexesAdded + indexesRemoved + indexesModified
                + constraintsAdded + constraintsRemoved + constraintsModified;
    }

    public boolean hasChanges() {
        return totalChanges() > 0;
    }
}
