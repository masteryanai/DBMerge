package com.dbm.ddl;

import java.util.List;

import com.dbm.domain.DbType;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;

/**
 * Turns a schema comparison plus a user selection into executable SQL, for both
 * "download a script" and "apply in the UI".
 * <p>
 * Contract owner: teammate {@code ddl}. Implemented as a Spring {@code @Service}.
 */
public interface SchemaScriptService {

    /** Build a downloadable SQL script (dialect = the compared new database). */
    SqlScript buildScript(SchemaDiff diff, SchemaSelection selection, DbType targetDialect,
                          String targetDatabase, String sourceDatabase);

    /** Flat statement list, ordered: DROP constraints/indexes → ALTER columns → ADD columns → ADD indexes/constraints → CREATE tables → DROP tables. */
    List<SqlStatement> planStatements(SchemaDiff diff, SchemaSelection selection, DbType targetDialect);

    /** Summary used by the confirmation dialog: counts + highest risk + warnings. */
    ScriptSummary summarize(SchemaDiff diff, SchemaSelection selection, DbType targetDialect);

    record ScriptSummary(int statementCount, int highRiskCount, int tableCount, List<String> warnings) {
    }
}
