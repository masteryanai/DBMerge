package com.dbm.service;

/**
 * Callback used by long running engines to report progress without knowing
 * anything about jobs, HTTP or the UI.
 */
public interface ProgressSink {

    /** Updates the progress counters (and optionally the status line). */
    void progress(int current, int total, String message);

    /** Appends a line to the operation log. */
    void log(String message);

    /** @return true when the operation has been cancelled by the user. */
    boolean isCancelled();

    /** Throws when the operation has been cancelled. */
    void checkCancelled();

    /** Sink that discards everything; convenient for tests and CLI paths. */
    ProgressSink NOOP = new ProgressSink() {
        @Override
        public void progress(int current, int total, String message) {
            // no-op
        }

        @Override
        public void log(String message) {
            // no-op
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public void checkCancelled() {
            // never cancelled
        }
    };
}
