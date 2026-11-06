package com.dbm.sync;

import java.util.List;

import com.dbm.domain.Profile;
import com.dbm.domain.SqlStatement;
import com.dbm.service.ProgressSink;

/**
 * Executes prepared DDL statements against the writable target database.
 * <p>
 * Implementations MUST open the connection via
 * {@code ConnectionFactory.openWritable(profile, "SCHEMA_SYNC")} (which refuses
 * the old/protected database) and run statements one by one, reporting progress.
 * <p>
 * Contract owner: teammate {@code ddl}. Implemented as a Spring {@code @Service}.
 */
public interface SchemaSyncService {

    /**
     * @return number of statements executed
     */
    int apply(Profile target, List<SqlStatement> statements, ProgressSink sink) throws Exception;
}
