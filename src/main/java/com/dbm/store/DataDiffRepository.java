package com.dbm.store;

import java.util.List;
import java.util.Optional;

import com.dbm.domain.DataDiff;

/**
 * Persistence of data comparison results (one JSON file per diff under
 * {@code <data-dir>/datadiffs/<id>/diff.json}).
 * <p>
 * Contract owner: teammate {@code diff} (implementation), used by web controllers.
 */
public interface DataDiffRepository {

    void save(DataDiff diff);

    Optional<DataDiff> find(String id);

    DataDiff findRequired(String id);

    /** Newest first. */
    List<DataDiff> list();
}
