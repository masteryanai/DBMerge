package com.dbm.domain;

import java.time.Instant;
import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A generated SQL script (schema migration or data synchronisation).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SqlScript {

    public enum Kind {
        SCHEMA,
        DATA,
        CLONE
    }

    public enum Dialect {
        SQLSERVER,
        ORACLE,
        MYSQL,
        POSTGRESQL
    }

    private String id;
    private Kind kind;
    private Dialect dialect;
    private String title;
    private Instant createdAt;
    /** Database the script is meant to be executed against. */
    private String targetDatabase;
    private String sourceDatabase;
    private String generatedBy;
    @Builder.Default
    private List<SqlStatement> statements = new ArrayList<>();
    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    public String renderScript() {
        StringBuilder b = new StringBuilder();
        b.append("-- =====================================================================\n");
        b.append("-- ").append(title == null ? "DBMerge generated script" : title).append('\n');
        b.append("-- Kind      : ").append(kind).append('\n');
        b.append("-- Dialect   : ").append(dialect).append('\n');
        b.append("-- Source DB : ").append(sourceDatabase).append('\n');
        b.append("-- Target DB : ").append(targetDatabase).append('\n');
        b.append("-- Generated : ").append(createdAt).append('\n');
        b.append("-- Generator : DBMerge ").append(generatedBy).append('\n');
        b.append("-- =====================================================================\n\n");
        if (warnings != null && !warnings.isEmpty()) {
            b.append("-- WARNINGS\n");
            for (String w : warnings) {
                b.append("--   ! ").append(w).append('\n');
            }
            b.append('\n');
        }
        String section = null;
        for (SqlStatement s : statements) {
            if (s.getSection() != null && !s.getSection().equals(section)) {
                section = s.getSection();
                b.append("\n-- ---------------------------------------------------------------------\n");
                b.append("-- ").append(section).append('\n');
                b.append("-- ---------------------------------------------------------------------\n");
            }
            if (s.getDescription() != null && !s.getDescription().isBlank()) {
                b.append("-- ").append(s.getDescription().replace("\n", " ")).append('\n');
            }
            b.append(s.getSql().strip());
            if (!s.getSql().strip().endsWith(";")) {
                b.append(';');
            }
            b.append("\n\n");
        }
        return b.toString();
    }
}
