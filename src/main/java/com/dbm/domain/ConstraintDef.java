package com.dbm.domain;

import java.util.*;
import java.util.stream.Collectors;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A table level constraint: primary key, unique, foreign key, check or default.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConstraintDef {

    private String name;
    private ConstraintType type;
    @Builder.Default
    private List<String> columns = new ArrayList<>();
    /** Referenced schema for foreign keys. */
    private String refSchema;
    /** Referenced table for foreign keys. */
    private String refTable;
    /** Referenced columns for foreign keys (aligned with {@link #columns}). */
    @Builder.Default
    private List<String> refColumns = new ArrayList<>();
    private String onDelete;
    private String onUpdate;
    /** CHECK predicate or DEFAULT expression. */
    private String expression;
    private boolean deferrable;
    private boolean initiallyDeferred;
    private String comment;

    public String signature() {
        StringBuilder b = new StringBuilder();
        b.append(type).append(' ');
        switch (type) {
            case FOREIGN_KEY -> {
                b.append('(').append(String.join(", ", columns)).append(") -> ");
                b.append(refSchema == null || refSchema.isBlank() ? "" : refSchema + ".");
                b.append(refTable).append('(').append(String.join(", ", refColumns)).append(')');
                if (onDelete != null && !onDelete.isBlank()) {
                    b.append(" ON DELETE ").append(onDelete);
                }
                if (onUpdate != null && !onUpdate.isBlank()) {
                    b.append(" ON UPDATE ").append(onUpdate);
                }
            }
            case CHECK -> b.append(expression == null ? "" : expression.trim());
            case DEFAULT -> b.append('(').append(String.join(", ", columns)).append(") = ").append(expression);
            default -> b.append('(').append(String.join(", ", columns)).append(')');
        }
        return b.toString();
    }

    public String columnsJoined() {
        return columns == null ? "" : columns.stream().collect(Collectors.joining(","));
    }
}
