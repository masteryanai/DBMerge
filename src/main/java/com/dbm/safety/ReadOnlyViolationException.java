package com.dbm.safety;

/**
 * Thrown whenever something tries to perform a write through a connection that
 * is not allowed to write. This is the last line of defence of the "never touch
 * the original database" guarantee.
 */
public class ReadOnlyViolationException extends RuntimeException {

    public ReadOnlyViolationException(String message) {
        super(message);
    }

    public ReadOnlyViolationException(String message, Throwable cause) {
        super(message, cause);
    }
}
