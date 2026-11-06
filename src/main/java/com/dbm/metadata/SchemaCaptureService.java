package com.dbm.metadata;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.dbm.domain.*;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.safety.DatabaseGuard;
import com.dbm.service.ProgressSink;

/**
 * Orchestrates a full metadata capture for one profile.
 * <p>
 * Always connects through {@link ConnectionFactory#openReadOnly(Profile)} so the
 * source database cannot be modified.
 */
@Service
public class SchemaCaptureService {

    private static final Logger log = LoggerFactory.getLogger(SchemaCaptureService.class);

    private final ConnectionFactory connectionFactory;
    private final DialectReaderRegistry registry;
    private final DatabaseGuard guard;

    public SchemaCaptureService(ConnectionFactory connectionFactory, DialectReaderRegistry registry,
                                DatabaseGuard guard) {
        this.connectionFactory = connectionFactory;
        this.registry = registry;
        this.guard = guard;
    }

    /** Capture every table/view of the profile's database. */
    public SchemaSnapshot capture(Profile profile, ProgressSink sink) throws SQLException {
        long started = System.currentTimeMillis();
        ProgressSink progress = sink == null ? ProgressSink.NOOP : sink;
        DialectReader reader = registry.forType(profile.getDbType());

        try (Connection conn = connectionFactory.openReadOnly(profile)) {
            String version;
            try {
                version = reader.serverVersion(conn);
            } catch (SQLException e) {
                version = "unknown";
            }
            List<String> schemas = reader.listSchemas(conn);
            List<TableName> tables = reader.listTables(conn);
            progress.progress(0, tables.size(), "已发现 " + tables.size() + " 个表/视图，开始读取结构");

            List<TableDef> defs = new ArrayList<>(tables.size());
            List<String> warnings = new ArrayList<>();
            int done = 0;
            for (TableName tn : tables) {
                progress.checkCancelled();
                try {
                    TableDef def = reader.readTable(conn, tn.schema(), tn.name());
                    if (def == null) {
                        warnings.add("无法读取对象定义: " + tn.key());
                        continue;
                    }
                    if (tn.type() != null) {
                        def.setTableType(tn.type());
                    }
                    try {
                        def.setRowCount(reader.estimateRowCount(conn, tn.schema(), tn.name()));
                    } catch (SQLException e) {
                        log.debug("estimate row count failed for {}: {}", tn.key(), e.getMessage());
                    }
                    defs.add(def);
                } catch (SQLException e) {
                    warnings.add("读取 " + tn.key() + " 失败: " + e.getMessage());
                }
                done++;
                if (done % 25 == 0 || done == tables.size()) {
                    progress.progress(done, tables.size(), "读取结构 " + done + "/" + tables.size());
                }
            }

            SchemaSnapshot snapshot = SchemaSnapshot.builder()
                    .id(newSnapshotId())
                    .profileId(profile.getId())
                    .profileName(profile.displayName())
                    .dbType(profile.getDbType())
                    .databaseName(guard.resolveDatabaseName(profile))
                    .serverVersion(version)
                    .capturedAt(Instant.now())
                    .durationMs(System.currentTimeMillis() - started)
                    .schemas(schemas)
                    .tables(defs)
                    .warnings(warnings)
                    .build();
            log.info("captured {} objects from {} in {} ms",
                    defs.size(), profile.displayName(), snapshot.getDurationMs());
            return snapshot;
        }
    }

    /** Read a single table definition (fresh connection). */
    public TableDef readTable(Profile profile, String schema, String name) throws SQLException {
        DialectReader reader = registry.forType(profile.getDbType());
        try (Connection conn = connectionFactory.openReadOnly(profile)) {
            return reader.readTable(conn, schema, name);
        }
    }

    /** Object list for one profile (used by the copy wizard and table pickers). */
    public List<TableName> listTables(Profile profile) throws SQLException {
        DialectReader reader = registry.forType(profile.getDbType());
        try (Connection conn = connectionFactory.openReadOnly(profile)) {
            return reader.listTables(conn);
        }
    }

    /** Databases on the profile's server (used by the copy wizard). */
    public List<String> listDatabases(Profile profile) throws SQLException {
        DialectReader reader = registry.forType(profile.getDbType());
        try (Connection conn = connectionFactory.openReadOnly(profile)) {
            return reader.listDatabases(conn);
        }
    }

    private static String newSnapshotId() {
        return "s" + Long.toHexString(System.currentTimeMillis())
                + Integer.toHexString(new Random().nextInt(0xFFFF));
    }
}
