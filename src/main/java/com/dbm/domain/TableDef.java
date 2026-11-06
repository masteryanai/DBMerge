package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A single table / view definition captured from one database.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TableDef {

    private String schema;
    private String name;
    /** TABLE or VIEW. */
    private String tableType;
    private String comment;
    private long rowCount;
    @Builder.Default
    private List<ColumnDef> columns = new ArrayList<>();
    @Builder.Default
    private List<IndexDef> indexes = new ArrayList<>();
    @Builder.Default
    private List<ConstraintDef> constraints = new ArrayList<>();
    private List<String> definition;  // for views: definition lines

    public String key() {
        return schema + "." + name;
    }

    public String displayName() {
        return schema + "." + name;
    }

    public boolean isView() {
        return "VIEW".equalsIgnoreCase(tableType);
    }

    public ColumnDef column(String colName) {
        if (columns == null) {
            return null;
        }
        for (ColumnDef c : columns) {
            if (c.getName().equalsIgnoreCase(colName)) {
                return c;
            }
        }
        return null;
    }
}
