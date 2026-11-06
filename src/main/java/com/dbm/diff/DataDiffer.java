package com.dbm.diff;

import java.sql.SQLException;
import java.util.List;

import com.dbm.domain.DataDiff;
import com.dbm.domain.Profile;
import com.dbm.service.ProgressSink;

/**
 * Row-level comparison of two databases.
 * <p>
 * Implementations open read-only connections through
 * {@code ConnectionFactory.openReadOnly(profile)} and stream every table with a
 * merge join on the resolved key columns. Full row detail is appended to
 * {@link DataRowStore}; only a small preview stays in memory on each
 * {@code TableDataDiff}.
 * <p>
 * The implementation sets {@code diff.id} (prefix {@code dd}) and
 * {@code diff.createdAt} and fills {@code diff.storageDir}. The caller persists
 * the {@link DataDiff} object itself.
 * <p>
 * Contract owner: teammate {@code diff}.
 */
public interface DataDiffer {

    /**
     * @param tableKeys {@code schema.table} keys to compare; empty/null = all
     *                  common tables
     * @throws SQLException       when a database cannot be read
     * @throws InterruptedException when the job is cancelled
     */
    DataDiff compare(Profile oldProfile, Profile newProfile, List<String> tableKeys,
                     ProgressSink sink) throws SQLException, InterruptedException;
}
