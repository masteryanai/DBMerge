package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Column level difference between the old and new database.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ColumnDiff {

    private String name;
    private ChangeType change;
    private ColumnDef oldColumn;
    private ColumnDef newColumn;
    @Builder.Default
    private List<FieldChange> fieldChanges = new ArrayList<>();
    /** Selected for synchronisation by the operator. */
    private boolean selected;

    public String oldSignature() {
        return oldColumn == null ? null : oldColumn.signature();
    }

    public String newSignature() {
        return newColumn == null ? null : newColumn.signature();
    }

    public boolean hasBreakingChange() {
        return fieldChanges != null && fieldChanges.stream().anyMatch(FieldChange::isBreaking);
    }
}
