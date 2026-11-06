package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Difference for one row, keyed by the table's primary key (or a hash fallback key).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RowDiff {

    private RowChangeType change;
    /** Primary key column names (may be empty for keyless tables). */
    @Builder.Default
    private List<String> keyColumns = new ArrayList<>();
    /** Display values of the key columns, aligned with {@link #keyColumns}. */
    @Builder.Default
    private List<String> keyValues = new ArrayList<>();
    /** Only populated for UPDATE rows. */
    @Builder.Default
    private List<ColumnValueChange> changes = new ArrayList<>();
    /** Full row image from the old database (display strings). */
    @Builder.Default
    private Map<String, String> oldRow = new LinkedHashMap<>();
    /** Full row image from the new database (display strings). */
    @Builder.Default
    private Map<String, String> newRow = new LinkedHashMap<>();
    /** True when this row should be included in generated scripts. */
    @Builder.Default
    private boolean selected = true;

    public String keyDisplay() {
        if (keyColumns == null || keyColumns.isEmpty()) {
            return "(no key)";
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < keyColumns.size(); i++) {
            if (i > 0) {
                b.append(", ");
            }
            b.append(keyColumns.get(i)).append('=');
            b.append(i < keyValues.size() ? keyValues.get(i) : "?");
        }
        return b.toString();
    }
}

