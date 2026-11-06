package com.dbm.copy;

import com.dbm.service.ProgressSink;

/**
 * Copies a source database (read-only) into a newly created database on a
 * writable server: CREATE DATABASE → schema objects → streamed data copy.
 * <p>
 * Hard rules for the implementation:
 * <ul>
 *   <li>the source is opened with {@code ConnectionFactory.openReadOnly};</li>
 *   <li>every write goes through {@code ConnectionFactory.openWritableAs(...)}
 *       so {@code DatabaseGuard} refuses the old / protected database name;</li>
 *   <li>the new database name is validated by
 *       {@code DatabaseGuard.assertCreatableDatabaseName}.</li>
 * </ul>
 * Contract owner: teammate {@code ddl}. Spring {@code @Service}.
 */
public interface DatabaseCopyService {

    CopyPlan preflight(CopyRequest request);

    /** Runs the copy; reports progress/table-level log lines through {@code sink}. */
    void execute(CopyRequest request, ProgressSink sink) throws Exception;
}
