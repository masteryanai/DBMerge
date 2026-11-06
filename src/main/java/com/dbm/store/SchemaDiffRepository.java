package com.dbm.store;

import java.util.List;
import java.util.Optional;

import com.dbm.domain.SchemaDiff;

/**
 * Persistence of schema comparison results (one JSON file per diff under
 * {@code <data-dir>/diffs/}).
 * <p>
 * Contract owner: teammate {@code diff} (implementation), used by web controllers.
 */
public interface SchemaDiffRepository {

    void save(SchemaDiff diff);

    Optional<SchemaDiff> find(String id);

    SchemaDiff findRequired(String id);

    /** Newest first, full objects (table detail included). */
    List<SchemaDiff> list();
}
