package com.dbm.metadata;

/**
 * One table or view discovered during metadata scan.
 *
 * @param schema owning schema / catalog (e.g. dbo), may be null for MySQL/Oracle
 * @param name   object name (original case)
 * @param type   TABLE / VIEW / MATERIALIZED VIEW
 */
public record TableName(String schema, String name, String type) {

    public String key() {
        return (schema == null || schema.isBlank() ? "" : schema + ".") + name;
    }

    public boolean isView() {
        return type != null && type.toUpperCase().contains("VIEW");
    }
}
