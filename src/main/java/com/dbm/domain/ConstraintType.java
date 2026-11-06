package com.dbm.domain;

/**
 * Kind of table constraint.
 */
public enum ConstraintType {
    PRIMARY_KEY,
    UNIQUE,
    FOREIGN_KEY,
    CHECK,
    DEFAULT
}
