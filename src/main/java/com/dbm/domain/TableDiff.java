package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Full difference for one table / view.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TableDiff {

    private String schema;
    private String name;
    private String tableType;
    private ChangeType change;
    private long oldRowCount;
    private long newRowCount;
    private String commentOld;
    private String commentNew;
    @Builder.Default
    private List<ColumnDiff> columns = new ArrayList<>();
    @Builder.Default
    private List<IndexDiff> indexes = new ArrayList<>();
    @Builder.Default
    private List<ConstraintDiff> constraints = new ArrayList<>();
    @Builder.Default
    private List<FieldChange> tableChanges = new ArrayList<>();
    private boolean selected;

    public String key() {
        return schema + "." + name;
    }

    public String displayName() {
        return key();
    }

    public int changeCount() {
        int n = 0;
        if (columns != null) {
            n += (int) columns.stream().filter(c -> c.getChange() != null && c.getChange().isChange()).count();
        }
        if (indexes != null) {
            n += (int) indexes.stream().filter(c -> c.getChange() != null && c.getChange().isChange()).count();
        }
        if (constraints != null) {
            n += (int) constraints.stream().filter(c -> c.getChange() != null && c.getChange().isChange()).count();
        }
        if (tableChanges != null) {
            n += tableChanges.size();
        }
        return n;
    }

    public List<ColumnDiff> changedColumns() {
        if (columns == null) {
            return List.of();
        }
        return columns.stream().filter(c -> c.getChange() != null && c.getChange().isChange()).toList();
    }

    public List<IndexDiff> changedIndexes() {
        if (indexes == null) {
            return List.of();
        }
        return indexes.stream().filter(c -> c.getChange() != null && c.getChange().isChange()).toList();
    }

    public List<ConstraintDiff> changedConstraints() {
        if (constraints == null) {
            return List.of();
        }
        return constraints.stream().filter(c -> c.getChange() != null && c.getChange().isChange()).toList();
    }

    public boolean hasBreakingChange() {
        if (columns != null && columns.stream().anyMatch(ColumnDiff::hasBreakingChange)) {
            return true;
        }
        return tableChanges != null && tableChanges.stream().anyMatch(FieldChange::isBreaking);
    }
}
