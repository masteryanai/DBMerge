package com.dbm.ddl;

import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.SqlScript;

/**
 * Turns a data comparison plus a user selection into INSERT/UPDATE/DELETE
 * statements (literal values, dialect quoted).
 * <p>
 * Row detail comes from {@code DataRowStore}; only tables selected in
 * {@link DataSelection} are rendered.
 * <p>
 * Contract owner: teammate {@code ddl}. Implemented as a Spring {@code @Service}.
 */
public interface DataScriptService {

    SqlScript buildScript(DataDiff diff, DataSelection selection, DbType targetDialect,
                          String targetDatabase, String sourceDatabase);
}
