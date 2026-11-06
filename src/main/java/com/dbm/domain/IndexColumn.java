package com.dbm.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One column that participates in an index or key constraint.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IndexColumn {

    private String name;
    private boolean descending;
    /** Prefix length for MySQL prefix indexes, null otherwise. */
    private Integer prefixLength;
    /** True when this is an INCLUDE column (SQL Server / PostgreSQL covering index). */
    private boolean included;

    public String signature() {
        StringBuilder b = new StringBuilder(name);
        if (prefixLength != null) {
            b.append('(').append(prefixLength).append(')');
        }
        b.append(descending ? " DESC" : " ASC");
        if (included) {
            b.append(" INCLUDE");
        }
        return b.toString();
    }
}
