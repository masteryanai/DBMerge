package com.dbm.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A single SQL statement produced by the tool, together with a human readable
 * explanation and a risk classification. Statements are never executed by the
 * generator: {@code ScriptExecutor} is the only component allowed to run them
 * and it validates the target database first.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SqlStatement {

    public enum Kind {
        /** CREATE TABLE / VIEW */
        CREATE,
        /** ALTER TABLE */
        ALTER,
        /** DROP ... */
        DROP,
        /** INSERT */
        INSERT,
        /** UPDATE */
        UPDATE,
        /** DELETE */
        DELETE,
        /** Engine specific / other */
        OTHER
    }

    public enum Risk {
        /** Purely additive, safe. */
        LOW,
        /** Mutates existing structure or data but is reversible. */
        MEDIUM,
        /** Drops objects or rewrites columns; may lose data. */
        HIGH
    }

    private String schema;
    private String table;
    private Kind kind;
    private Risk risk;
    private String description;
    private String sql;
    /** Grouping label used for section headers in exported scripts. */
    private String section;
    /** Whether this statement is enabled by default. */
    private boolean enabled = true;

    public String targetDisplay() {
        if (schema == null || schema.isBlank()) {
            return table == null ? "" : table;
        }
        return table == null ? schema : schema + "." + table;
    }
}
