package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Index level difference between the old and new database.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IndexDiff {

    private String name;
    private ChangeType change;
    private IndexDef oldIndex;
    private IndexDef newIndex;
    @Builder.Default
    private List<FieldChange> fieldChanges = new ArrayList<>();
    private boolean selected;

    public String oldSignature() {
        return oldIndex == null ? null : oldIndex.signature();
    }

    public String newSignature() {
        return newIndex == null ? null : newIndex.signature();
    }
}
