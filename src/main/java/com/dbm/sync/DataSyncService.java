package com.dbm.sync;

import com.dbm.ddl.DataSelection;
import com.dbm.domain.ConflictDecision;
import com.dbm.domain.DataDiff;
import com.dbm.domain.Profile;
import com.dbm.service.ProgressSink;

import java.util.List;

/**
 * Applies row-level changes of a data comparison to the writable target database.
 * <p>
 * Implementations MUST open the connection via
 * {@code ConnectionFactory.openWritable(profile, "DATA_SYNC")}, use prepared
 * statements in batches inside a transaction per table, and report progress.
 * <p>
 * Contract owner: teammate {@code ddl}. Implemented as a Spring {@code @Service}.
 */
public interface DataSyncService {

    /**
     * @return total number of rows inserted + updated + deleted
     */
    long apply(Profile target, DataDiff diff, DataSelection selection, ProgressSink sink) throws Exception;

    /**
     * Applies data changes honoring unique-key conflict decisions: decided insert rows are
     * rewritten into UPDATE-by-unique-key or primary-key remapping instead of plain INSERTs.
     * Undecided conflicting rows abort the run.
     */
    default long apply(Profile target, DataDiff diff, DataSelection selection,
                       List<ConflictDecision> conflictDecisions, ProgressSink sink) throws Exception {
        return apply(target, diff, selection, sink);
    }
}
