package com.dbm.domain;

import java.util.*;
import java.util.stream.Collectors;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * An index or index-backed key of a table.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IndexDef {

    private String name;
    private boolean unique;
    private boolean primary;
    private boolean clustered;
    /** Index method / type: BTREE, HASH, FULLTEXT, SPATIAL, ... */
    private String method;
    @Builder.Default
    private List<IndexColumn> columns = new ArrayList<>();
    /** Partial (filtered) index predicate, or null. */
    private String filter;
    private String comment;
    /** Engine specific extra options (USING, WITH (...), ...). */
    private String extra;

    public String signature() {
        String cols = columns == null ? "" : columns.stream()
                .map(IndexColumn::signature)
                .collect(Collectors.joining(", "));
        StringBuilder b = new StringBuilder();
        b.append(primary ? "PRIMARY" : (unique ? "UNIQUE" : "NONUNIQUE"));
        if (clustered) {
            b.append(" CLUSTERED");
        }
        if (method != null && !method.isBlank()) {
            b.append(' ').append(method);
        }
        b.append(" (").append(cols).append(')');
        if (filter != null && !filter.isBlank()) {
            b.append(" WHERE ").append(filter.trim());
        }
        return b.toString();
    }
}
