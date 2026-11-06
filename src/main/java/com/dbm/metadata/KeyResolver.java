package com.dbm.metadata;

import java.util.ArrayList;
import java.util.List;

import com.dbm.domain.*;

/**
 * Chooses the columns used to match rows between the two databases.
 * <ol>
 *   <li>primary key columns, when the table has one;</li>
 *   <li>otherwise the first UNIQUE index / unique constraint whose columns are
 *       all NOT NULL (safe as an identity key);</li>
 *   <li>otherwise an empty list — the caller must fall back to a full-row hash.</li>
 * </ol>
 */
public final class KeyResolver {

    private KeyResolver() {
    }

    public static List<String> keyColumns(TableDef table) {
        List<String> pk = primaryKeyColumns(table);
        if (!pk.isEmpty()) {
            return pk;
        }
        List<String> unique = uniqueKeyColumns(table);
        if (!unique.isEmpty()) {
            return unique;
        }
        return List.of();
    }

    /** Reason text for the UI ("PRIMARY KEY" / "UNIQUE INDEX: uk_xxx" / "NONE"). */
    public static String keySource(TableDef table) {
        List<String> pk = primaryKeyColumns(table);
        if (!pk.isEmpty()) {
            return "PRIMARY KEY";
        }
        List<String> unique = uniqueKeyColumns(table);
        if (!unique.isEmpty()) {
            return "UNIQUE KEY";
        }
        return "NONE";
    }

    public static List<String> primaryKeyColumns(TableDef table) {
        if (table == null) {
            return List.of();
        }
        if (table.getConstraints() != null) {
            for (ConstraintDef c : table.getConstraints()) {
                if (c.getType() == ConstraintType.PRIMARY_KEY && c.getColumns() != null && !c.getColumns().isEmpty()) {
                    return new ArrayList<>(c.getColumns());
                }
            }
        }
        if (table.getIndexes() != null) {
            for (IndexDef idx : table.getIndexes()) {
                if (idx.isPrimary() && idx.getColumns() != null && !idx.getColumns().isEmpty()) {
                    return idx.getColumns().stream().map(IndexColumn::getName).toList();
                }
            }
        }
        return List.of();
    }

    public static List<String> uniqueKeyColumns(TableDef table) {
        if (table == null) {
            return List.of();
        }
        if (table.getIndexes() == null) {
            return List.of();
        }
        for (IndexDef idx : table.getIndexes()) {
            if (!idx.isUnique() || idx.isPrimary() || idx.getColumns() == null || idx.getColumns().isEmpty()) {
                continue;
            }
            boolean allNotNull = true;
            for (IndexColumn ic : idx.getColumns()) {
                ColumnDef col = table.column(ic.getName());
                if (col == null || col.isNullable() || ic.isIncluded() || ic.getPrefixLength() != null) {
                    allNotNull = false;
                    break;
                }
            }
            if (allNotNull) {
                return idx.getColumns().stream().map(IndexColumn::getName).toList();
            }
        }
        return List.of();
    }
}
