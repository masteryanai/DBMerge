package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Constraint level difference between the old and new database.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConstraintDiff {

    private String name;
    private ConstraintType type;
    private ChangeType change;
    private ConstraintDef oldConstraint;
    private ConstraintDef newConstraint;
    @Builder.Default
    private List<FieldChange> fieldChanges = new ArrayList<>();
    private boolean selected;

    public String oldSignature() {
        return oldConstraint == null ? null : oldConstraint.signature();
    }

    public String newSignature() {
        return newConstraint == null ? null : newConstraint.signature();
    }
}
