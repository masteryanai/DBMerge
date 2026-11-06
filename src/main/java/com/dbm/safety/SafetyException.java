package com.dbm.safety;

/**
 * Raised when an operation would violate the tool's safety rules (writing to a
 * protected database, writing through a read-only profile, skipping a
 * confirmation, ...). Mapped to HTTP 403 by the web layer.
 */
public class SafetyException extends RuntimeException {

    public SafetyException(String message) {
        super(message);
    }
}
