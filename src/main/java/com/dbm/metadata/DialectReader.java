package com.dbm.metadata;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import com.dbm.domain.DbType;
import com.dbm.domain.TableDef;

/**
 * Per-dialect metadata introspection strategy.
 * <p>
 * Implementations MUST read metadata only. They are always handed a read-only
 * (or plain) connection and must not issue any DDL/DML.
 * <p>
 * Contract owner: teammate {@code metadata}. One implementation per
 * {@link DbType}, registered as a Spring {@code @Component}.
 */
public interface DialectReader {

    DbType dbType();

    /** e.g. "Microsoft SQL Server 2022 (16.0.1000.6)". */
    String serverVersion(Connection conn) throws SQLException;

    /** User-visible schemas that contain tables (exclude system schemas). */
    List<String> listSchemas(Connection conn) throws SQLException;

    /** Databases / catalogs reachable from this connection (used by the clone wizard). */
    List<String> listDatabases(Connection conn) throws SQLException;

    /** All user tables and views (system objects excluded). */
    List<TableName> listTables(Connection conn) throws SQLException;

    /** Full definition of one table: columns, indexes, constraints, comment, view definition. */
    TableDef readTable(Connection conn, String schema, String name) throws SQLException;

    /** Cheap estimated row count from catalog statistics (never COUNT(*)). */
    long estimateRowCount(Connection conn, String schema, String table) throws SQLException;
}
