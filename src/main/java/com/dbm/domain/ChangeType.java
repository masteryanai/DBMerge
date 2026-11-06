package com.dbm.domain;

/**
 * Difference classification used by schema and data comparisons.
 */
public enum ChangeType {
    ADDED,
    REMOVED,
    MODIFIED,
    UNCHANGED;

    public boolean isChange() {
        return this != UNCHANGED;
    }
}
