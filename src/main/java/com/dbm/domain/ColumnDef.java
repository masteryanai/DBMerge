package com.dbm.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One column of a table / view.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ColumnDef {

    private String name;
    /** Normalised base type name, upper case, e.g. VARCHAR, NVARCHAR, NUMBER, INT. */
    private String dataType;
    /** Full declared type as reported by the engine, e.g. {@code nvarchar(50)}. */
    private String rawType;
    /** 1-based position. */
    private int ordinal;
    private boolean nullable;
    /** Column default expression, or null. */
    private String defaultValue;
    /** Identity / auto-increment column. */
    private boolean identity;
    /** Generated (computed) column. */
    private boolean computed;
    /** Generation expression for computed / generated columns. */
    private String generatedExpression;
    private String comment;
    private Integer length;
    private Integer precision;
    private Integer scale;
    private String collation;
    /** Extra engine specific attributes (charset, unsigned, on-update, ...). */
    private String extra;

    /** Short human readable signature used for change detection and diff display. */
    public String signature() {
        StringBuilder b = new StringBuilder();
        b.append(rawType == null ? dataType : rawType);
        b.append(nullable ? " NULL" : " NOT NULL");
        if (identity) {
            b.append(" IDENTITY");
        }
        if (computed) {
            b.append(" COMPUTED(").append(generatedExpression == null ? "" : generatedExpression).append(')');
        }
        if (defaultValue != null && !defaultValue.isBlank()) {
            b.append(" DEFAULT ").append(defaultValue.trim());
        }
        if (collation != null && !collation.isBlank()) {
            b.append(" COLLATE ").append(collation);
        }
        return b.toString();
    }
}
