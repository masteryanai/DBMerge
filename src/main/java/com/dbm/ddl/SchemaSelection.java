package com.dbm.ddl;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import lombok.Data;

/**
 * What the user selected in the schema-diff screen for "apply" / "generate
 * script".
 * <p>
 * Semantics for every {@link TableSelection} set:
 * <ul>
 *   <li>{@code null} — apply <b>all</b> changed items of that kind;</li>
 *   <li>empty set — apply <b>none</b> of them;</li>
 *   <li>otherwise — only the named items (column / index / constraint names).</li>
 * </ul>
 */
@Data
public class SchemaSelection {

    /** When false, statements that DROP tables/columns are excluded (safe default). */
    private boolean allowDrops = false;

    /** When false, changes considered breaking are still generated but flagged HIGH risk. */
    private boolean allowBreaking = true;

    private List<TableSelection> tables = new ArrayList<>();

    public TableSelection forTable(String tableKey) {
        if (tables == null || tableKey == null) {
            return null;
        }
        for (TableSelection t : tables) {
            if (t.getTableKey() != null && t.getTableKey().equalsIgnoreCase(tableKey)) {
                return t;
            }
        }
        return null;
    }

    public boolean isSelected(String tableKey) {
        return forTable(tableKey) != null;
    }

    @Data
    public static class TableSelection {

        /** {@code schema.table} key of the compared table. */
        private String tableKey;
        /** Apply the table itself: CREATE TABLE / DROP TABLE / table-level ALTER (comment...). */
        private boolean createOrAlter = true;
        /** Columns to add/modify/drop; null = all changed. */
        private Set<String> columns = null;
        /** Indexes to create/modify/drop; null = all changed. */
        private Set<String> indexes = null;
        /** Constraints to add/modify/drop; null = all changed. */
        private Set<String> constraints = null;

        public TableSelection() {
        }

        public TableSelection(String tableKey) {
            this.tableKey = tableKey;
        }

        public TableSelection selectAll() {
            this.columns = null;
            this.indexes = null;
            this.constraints = null;
            return this;
        }

        public Set<String> columnsSet() {
            return columns == null ? null : new LinkedHashSet<>(columns);
        }
    }
}
