package com.dbm.diff;

import java.util.List;

import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;

/**
 * Append-only storage for row-level differences, so a data comparison of large
 * tables never has to hold every row in memory.
 * <p>
 * The implementation writes one JSONL file per table under
 * {@code <data-dir>/datadiffs/<dataDiffId>/} (file name derived from the table
 * key, filesystem-safe) and keeps an in-memory index of offsets so paging is
 * cheap.
 * <p>
 * Contract owner: teammate {@code diff}.
 */
public interface DataRowStore {

    /** Create the storage directory and return its absolute path. */
    String begin(String dataDiffId);

    /** Append one row difference (called once per non-UNCHANGED row). */
    void append(String dataDiffId, String tableKey, RowDiff row);

    /** Rows of one table filtered by change type, paged. */
    List<RowDiff> read(String dataDiffId, String tableKey, RowChangeType type, int offset, int limit);

    /** Count of stored rows of one table for one change type (-1 if unknown). */
    long count(String dataDiffId, String tableKey, RowChangeType type);

    /** Flush and release any handles for a finished comparison. */
    void finish(String dataDiffId);
}
