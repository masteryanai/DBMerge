package com.dbm.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A single attribute level difference, e.g. {@code nullable: NOT NULL -> NULL}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FieldChange {

    /** Attribute name, e.g. dataType / nullable / defaultValue. */
    private String field;
    /** Human readable label shown in the UI. */
    private String label;
    private String oldValue;
    private String newValue;
    /**
     * True when the change cannot be applied in place without rewriting or
     * dropping data (type narrowing, adding NOT NULL column, ...).
     */
    private boolean breaking;

    public static FieldChange of(String field, String label, String oldValue, String newValue, boolean breaking) {
        return new FieldChange(field, label, oldValue, newValue, breaking);
    }
}
