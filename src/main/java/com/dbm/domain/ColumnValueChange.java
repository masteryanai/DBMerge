package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Value level difference of one column in one changed row.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ColumnValueChange {

    private String column;
    /** Display value from the old database (already formatted, null -> NULL). */
    private String oldValue;
    /** Display value from the new database. */
    private String newValue;
    /** True when at least one side is a binary / LOB value that was truncated. */
    private boolean truncated;

    public String display() {
        return (oldValue == null ? "NULL" : oldValue) + "  ->  " + (newValue == null ? "NULL" : newValue);
    }
}
