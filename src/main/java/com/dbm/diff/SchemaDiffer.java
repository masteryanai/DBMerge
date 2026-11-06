package com.dbm.diff;

import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SchemaSnapshot;
import com.dbm.service.ProgressSink;

/**
 * Structural comparison of two captured snapshots.
 * <p>
 * Implementations MUST be pure computation: no database access, no persistence.
 * The implementation sets {@code diff.id} (prefix {@code sd}) and
 * {@code diff.createdAt}; the caller stores the {@link SchemaDiff}.
 * <p>
 * Contract owner: teammate {@code diff}.
 */
public interface SchemaDiffer {

    SchemaDiff compare(SchemaSnapshot oldSnapshot, SchemaSnapshot newSnapshot, ProgressSink sink);
}
