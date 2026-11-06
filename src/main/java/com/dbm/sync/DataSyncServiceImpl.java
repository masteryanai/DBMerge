package com.dbm.sync;

import com.dbm.config.DbMergeProperties;
import com.dbm.ddl.DataSelection;
import com.dbm.diff.DataRowStore;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.ConflictDecision;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.UniqueKeyConflict;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.jdbc.DbDialect;
import com.dbm.jdbc.JdbcUtil;
import com.dbm.safety.AuditService;
import com.dbm.service.ProgressSink;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据同步服务实现：把数据差异（旧库=期望状态）按表事务应用到目标库（新库）。
 *
 * <p>方向约定：INSERT 使用 {@link RowDiff#getOldRow()}，UPDATE 的 SET 使用
 * {@link ColumnValueChange#getNewValue()}，DELETE 仅在 includeDeletes=true 时按键删除。
 * 每张表一个事务，PreparedStatement 按 batchSize 分批执行；任一行失败回滚该表并抛出带表名与 SQL 的异常。</p>
 */
@Service
public class DataSyncServiceImpl implements DataSyncService {

    /** 从数据行存储分页读取一次的行数。 */
    private static final int READ_PAGE_SIZE = 500;

    /** 从数据库异常消息中提取外键约束名（SQL Server / MySQL / PostgreSQL 三种写法）。 */
    private static final Pattern FK_NAME_PATTERN = Pattern.compile(
            "(?:FOREIGN KEY constraint|foreign key constraint|外键约束)\\s*[\"`']?([^\"`'\\s]+)[\"`']?",
            Pattern.CASE_INSENSITIVE);

    private final ConnectionFactory connectionFactory;
    private final AuditService auditService;
    private final DbMergeProperties properties;
    private final ObjectProvider<DataRowStore> dataRowStoreProvider;

    public DataSyncServiceImpl(ConnectionFactory connectionFactory, AuditService auditService,
                               DbMergeProperties properties,
                               ObjectProvider<DataRowStore> dataRowStoreProvider) {
        this.connectionFactory = connectionFactory;
        this.auditService = auditService;
        this.properties = properties;
        this.dataRowStoreProvider = dataRowStoreProvider;
    }

    @Override
    public long apply(Profile target, DataDiff diff, DataSelection selection, ProgressSink sink) throws Exception {
        return apply(target, diff, selection, List.of(), sink);
    }

    @Override
    public long apply(Profile target, DataDiff diff, DataSelection selection,
                      List<ConflictDecision> conflictDecisions, ProgressSink sink) throws Exception {
        List<ConflictDecision> decisions = conflictDecisions == null ? List.of() : conflictDecisions;
        if (target == null) {
            throw new IllegalArgumentException("目标数据库连接不能为空");
        }
        if (diff == null) {
            throw new IllegalArgumentException("数据差异不能为空，请先执行数据比对");
        }
        ProgressSink progress = sink == null ? ProgressSink.NOOP : sink;
        DataSelection effective = selection == null ? new DataSelection() : selection;
        boolean singleTransaction = effective.isSingleTransaction();
        DataRowStore store = dataRowStoreProvider == null ? null : dataRowStoreProvider.getIfAvailable();
        if (store == null) {
            throw new IllegalStateException("数据行存储未启用，无法执行数据同步；请先完成数据比对并确认存储配置");
        }

        List<TableDataDiff> tables = new ArrayList<>();
        for (TableDataDiff table : safe(diff.getTables())) {
            if (table.isSelected() && table.hasDiff() && !table.isIgnored()
                    && effective.tableSelected(table.key())) {
                tables.add(table);
            }
        }
        if (tables.isEmpty()) {
            progress.log("没有需要同步的数据差异");
            return 0;
        }
        if (diff.getId() == null || diff.getId().isBlank()) {
            throw new IllegalStateException("数据差异缺少存储 ID，无法读取差异行；请重新执行数据比对");
        }

        long totalRows = 0;
        for (TableDataDiff table : tables) {
            totalRows += expectedRows(table, effective);
        }

        Connection connection = null;
        long applied = 0;
        boolean committed = false;
        DbType dbType = target.getDbType() == null ? DbType.SQLSERVER : target.getDbType();
        if (singleTransaction) {
            progress.log("整库单事务模式：全部表放在一个事务里，任意表失败将回滚本次全部已同步数据");
        }
        try {
            connection = connectionFactory.openWritable(target, "DATA_SYNC");
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            // 按外键依赖排序：被引用的父表先同步，避免子表插入触发外键冲突
            List<TableDataDiff> orderedTables = orderByForeignKey(connection, dbType, tables, progress);
            // 表之间存在外键环（互相引用）时无法用排序解决：临时禁用「双方都在本次范围」的外键，全部同步后再校验恢复
            List<String[]> guardedForeignKeys = disableScopeForeignKeys(connection, dbType, orderedTables, progress);
            int tableIndex = 0;
            try {
                for (TableDataDiff table : orderedTables) {
                    progress.checkCancelled();
                    if (table.getError() != null && !table.getError().isBlank()) {
                        progress.log("跳过表 " + table.displayName() + "：数据比对失败 - " + table.getError());
                        tableIndex++;
                        continue;
                    }
                    progress.log("开始同步表 " + table.displayName() + "（插入 "
                            + table.getInserted() + " / 更新 " + table.getUpdated()
                            + " / 删除 " + table.getDeleted() + "）");
                    long tableApplied;
                    try {
                        tableApplied = applyTable(connection, store, diff, table, effective, decisions, dbType, progress);
                        if (!singleTransaction) {
                            connection.commit();
                            committed = true;
                        }
                    } catch (Exception ex) {
                        try {
                            connection.rollback();
                            committed = true;
                        } catch (SQLException rollbackError) {
                            progress.log("表 " + table.displayName() + " 回滚失败：" + rollbackError.getMessage());
                        }
                        String message = singleTransaction
                                ? "表 " + table.displayName() + " 数据同步失败，已回滚本次全部数据（整库单事务模式）："
                                        + ex.getMessage()
                                        + foreignKeyHint(connection, dbType, tables, ex.getMessage())
                                : "表 " + table.displayName() + " 数据同步失败，已回滚该表："
                                        + ex.getMessage()
                                        + foreignKeyHint(connection, dbType, tables, ex.getMessage());
                        auditService.error("DATA_SYNC", table.displayName(), message);
                        throw new IllegalStateException(message, ex);
                    }
                    applied += tableApplied;
                    tableIndex++;
                    progress.progress(tableIndex, tables.size(),
                            "已同步表 " + table.displayName() + "（" + tableApplied + " 行）");
                }
                if (singleTransaction) {
                    connection.commit();
                    committed = true;
                    progress.log("整库单事务模式：全部表已提交");
                }
            } finally {
                try {
                    restoreForeignKeys(connection, dbType, guardedForeignKeys, progress);
                } finally {
                    try {
                        connection.setAutoCommit(originalAutoCommit);
                    } catch (SQLException ignored) {
                        // 连接即将关闭
                    }
                }
            }
            auditService.allowed("DATA_SYNC", target.displayName(),
                    "数据同步完成，共应用 " + applied + " 行差异（预计 " + totalRows + " 行"
                            + (singleTransaction ? "，整库单事务" : "") + "）");
            progress.progress(tables.size(), tables.size(), "数据同步完成，共 " + applied + " 行");
            return applied;
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new IllegalStateException("数据同步执行失败：" + ex.getMessage(), ex);
        } finally {
            JdbcUtil.closeQuietly(connection);
        }
    }

    // ---------------------------------------------------------------- 外键排序

    /**
     * 按外键依赖把表排成「父表在前」的顺序（仅 SQL Server 查询 sys.foreign_keys）。
     * 不在外键关系中的表保持原有相对顺序；存在环时按原顺序兜底，异常时回退原顺序。
     */
    private List<TableDataDiff> orderByForeignKey(Connection connection, DbType dbType,
                                                  List<TableDataDiff> tables, ProgressSink progress) {
        if (connection == null || tables == null || tables.size() < 2
                || dbType != DbType.SQLSERVER) {
            return tables;
        }
        Set<String> scope = new LinkedHashSet<>();
        Map<String, TableDataDiff> byKey = new LinkedHashMap<>();
        for (TableDataDiff table : tables) {
            String key = normalize(table.key());
            scope.add(key);
            byKey.put(key, table);
        }
        Map<String, Set<String>> parents = new LinkedHashMap<>();
        String sql = "SELECT OBJECT_SCHEMA_NAME(parent_object_id) AS cs, OBJECT_NAME(parent_object_id) AS ct, "
                + "OBJECT_SCHEMA_NAME(referenced_object_id) AS ps, OBJECT_NAME(referenced_object_id) AS pt "
                + "FROM sys.foreign_keys";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                String child = normalize(rs.getString("cs") + "." + rs.getString("ct"));
                String parent = normalize(rs.getString("ps") + "." + rs.getString("pt"));
                if (child.equals(parent) || !scope.contains(child) || !scope.contains(parent)) {
                    continue;
                }
                Set<String> set = parents.computeIfAbsent(child, k -> new LinkedHashSet<>());
                set.add(parent);
            }
        } catch (SQLException ex) {
            progress.log("读取外键关系失败，按原顺序同步：" + ex.getMessage());
            return tables;
        }
        if (parents.isEmpty()) {
            return tables;
        }
        List<TableDataDiff> ordered = new ArrayList<>(tables.size());
        Set<String> visited = new HashSet<>();
        Set<String> visiting = new HashSet<>();
        for (TableDataDiff table : tables) {
            visitParentFirst(table.key(), byKey, parents, visited, visiting, ordered);
        }
        return ordered.isEmpty() ? tables : ordered;
    }

    private void visitParentFirst(String rawKey, Map<String, TableDataDiff> byKey,
                                  Map<String, Set<String>> parents, Set<String> visited,
                                  Set<String> visiting, List<TableDataDiff> ordered) {
        String key = normalize(rawKey);
        if (visited.contains(key) || visiting.contains(key)) {
            return;
        }
        visiting.add(key);
        Set<String> parentKeys = parents.get(key);
        if (parentKeys != null) {
            for (String parent : parentKeys) {
                visitParentFirst(parent, byKey, parents, visited, visiting, ordered);
            }
        }
        visiting.remove(key);
        visited.add(key);
        TableDataDiff table = byKey.get(key);
        if (table != null) {
            ordered.add(table);
        }
    }

    /**
     * 外键失败时补充可操作提示：解析失败消息里的外键名并查出父表；若父表不在本次同步范围则提示一并加入。
     */
    private String foreignKeyHint(Connection connection, DbType dbType, List<TableDataDiff> tables,
                                  String message) {
        if (connection == null || dbType != DbType.SQLSERVER || message == null || message.isBlank()
                || tables == null || tables.isEmpty()) {
            return "";
        }
        Matcher matcher = FK_NAME_PATTERN.matcher(message);
        if (!matcher.find()) {
            return "";
        }
        String constraint = matcher.group(1);
        Set<String> scope = new LinkedHashSet<>();
        for (TableDataDiff table : tables) {
            scope.add(normalize(table.key()));
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT OBJECT_SCHEMA_NAME(parent_object_id) AS ps, OBJECT_NAME(parent_object_id) AS pt "
                        + "FROM sys.foreign_keys WHERE name = ?")) {
            statement.setString(1, constraint);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    String parentKey = normalize(rs.getString("ps") + "." + rs.getString("pt"));
                    if (!scope.contains(parentKey)) {
                        return "；该外键引用的父表 " + parentKey + " 不在本次数据合并范围内，"
                                + "请把该表一并加入数据比对后再合并（或由 DBA 先补齐父表数据）。";
                    }
                }
            }
        } catch (SQLException ignored) {
            return "";
        }
        return "";
    }

    private static String normalize(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 临时禁用「子表与父表都在本次同步范围」的外键，用于打破表间外键环。
     * 同步结束后由 {@link #restoreForeignKeys(Connection, DbType, List, ProgressSink)} 重新校验恢复。
     */
    private List<String[]> disableScopeForeignKeys(Connection connection, DbType dbType,
                                                   List<TableDataDiff> tables, ProgressSink progress) {
        List<String[]> disabled = new ArrayList<>();
        if (connection == null || dbType != DbType.SQLSERVER || tables == null || tables.size() < 2) {
            return disabled;
        }
        Set<String> scope = new LinkedHashSet<>();
        for (TableDataDiff table : tables) {
            scope.add(normalize(table.key()));
        }
        String sql = "SELECT OBJECT_SCHEMA_NAME(parent_object_id) AS cs, OBJECT_NAME(parent_object_id) AS ct, "
                + "OBJECT_SCHEMA_NAME(referenced_object_id) AS ps, OBJECT_NAME(referenced_object_id) AS pt, name "
                + "FROM sys.foreign_keys";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                String child = normalize(rs.getString("cs") + "." + rs.getString("ct"));
                String parent = normalize(rs.getString("ps") + "." + rs.getString("pt"));
                if (!scope.contains(child) || !scope.contains(parent)) {
                    continue;
                }
                String childSchema = rs.getString("cs");
                String childTable = rs.getString("ct");
                String fkName = rs.getString("name");
                JdbcUtil.execute(connection, "ALTER TABLE " + DbDialect.qualify(dbType, childSchema, childTable)
                        + " NOCHECK CONSTRAINT " + DbDialect.quote(dbType, fkName));
                disabled.add(new String[]{childSchema, childTable, fkName});
            }
        } catch (SQLException ex) {
            progress.log("临时禁用外键失败，将按排序结果继续同步：" + ex.getMessage());
            return new ArrayList<>();
        }
        if (!disabled.isEmpty()) {
            progress.log("本次有 " + disabled.size() + " 个外键（父子表都在同步范围内）已临时禁用，完成后自动校验恢复");
        }
        return disabled;
    }

    /** 恢复临时禁用的外键：先尝试 WITH CHECK 校验；存在不一致行时退化为启用但不校检并记录告警。 */
    private void restoreForeignKeys(Connection connection, DbType dbType, List<String[]> foreignKeys,
                                    ProgressSink progress) {
        if (connection == null || dbType != DbType.SQLSERVER || foreignKeys == null || foreignKeys.isEmpty()) {
            return;
        }
        int restored = 0;
        for (String[] fk : foreignKeys) {
            String qualified = DbDialect.qualify(dbType, fk[0], fk[1]);
            String quoted = DbDialect.quote(dbType, fk[2]);
            try {
                JdbcUtil.execute(connection, "ALTER TABLE " + qualified + " WITH CHECK CHECK CONSTRAINT " + quoted);
                restored++;
            } catch (SQLException ex) {
                progress.log("外键 " + fk[1] + "." + fk[2] + " 校验恢复失败：" + ex.getMessage());
                try {
                    JdbcUtil.execute(connection, "ALTER TABLE " + qualified + " WITH NOCHECK CHECK CONSTRAINT " + quoted);
                    progress.log("已启用外键 " + fk[1] + "." + fk[2]
                            + " 但未校验既有行（存在外键不一致数据，请补齐父表数据后重新校验）");
                } catch (SQLException ignored) {
                    progress.log("外键 " + fk[1] + "." + fk[2] + " 仍未恢复，请人工执行：ALTER TABLE " + qualified
                            + " WITH CHECK CHECK CONSTRAINT " + quoted);
                }
            }
        }
        progress.log("已处理 " + foreignKeys.size() + " 个临时禁用的外键（校验成功 " + restored + " 个）");
    }

    // ---------------------------------------------------------------- 单表同步

    private long applyTable(Connection connection, DataRowStore store, DataDiff diff, TableDataDiff table,
                            DataSelection selection, List<ConflictDecision> decisions,
                            DbType dbType, ProgressSink progress) throws SQLException {
        long applied = 0;
        int tableLimit = selection.getMaxRowsPerTable();
        Map<String, PreparedStatement> statements = new LinkedHashMap<>();
        try {
            // INSERT：新库缺失的行，写回旧库期望值
            if (selection.isIncludeInserts() && table.getInserted() != 0) {
                applied += syncInserts(connection, store, diff, table, dbType, tableLimit, applied,
                        statements, decisions, progress);
            }
            // UPDATE：用旧库期望值覆盖新库现值
            if (selection.isIncludeUpdates() && table.getUpdated() != 0) {
                if (!table.isHasKey()) {
                    progress.log("表 " + table.displayName() + " 没有主键/唯一键，已跳过 UPDATE");
                } else {
                    applied += syncUpdates(connection, store, diff, table, dbType, tableLimit, applied,
                            statements, progress);
                }
            }
            // DELETE：仅当允许删除时，按新库多出的行删除
            if (selection.isIncludeDeletes() && table.getDeleted() != 0) {
                if (!table.isHasKey()) {
                    progress.log("表 " + table.displayName() + " 没有主键/唯一键，已跳过 DELETE");
                } else {
                    applied += syncDeletes(connection, store, diff, table, dbType, tableLimit, applied,
                            statements, progress);
                }
            }
            return applied;
        } finally {
            for (PreparedStatement statement : statements.values()) {
                JdbcUtil.closeQuietly(statement);
            }
        }
    }

    private long syncInserts(Connection connection, DataRowStore store, DataDiff diff, TableDataDiff table,
                             DbType dbType, int tableLimit, long alreadyApplied,
                             Map<String, PreparedStatement> cache, List<ConflictDecision> decisions,
                             ProgressSink progress) throws SQLException {
        long applied = 0;
        List<String> identityColumns = identityColumns(connection, dbType, table);
        boolean identityInsert = dbType == DbType.SQLSERVER && !identityColumns.isEmpty();
        String qualified = DbDialect.qualify(dbType, table.getSchema(), table.getName());
        try {
            if (identityInsert) {
                JdbcUtil.execute(connection, "SET IDENTITY_INSERT " + qualified + " ON");
            }
            int offset = 0;
            int batchSize = batchSize();
            int pending = 0;
            while (true) {
                List<RowDiff> page = store.read(diff.getId(), table.key(), RowChangeType.INSERT, offset, READ_PAGE_SIZE);
                if (page == null || page.isEmpty()) {
                    break;
                }
                for (RowDiff row : page) {
                    if (row == null || row.getChange() != RowChangeType.INSERT || !row.isSelected()) {
                        continue;
                    }
                    if (tableLimit > 0 && alreadyApplied + applied >= tableLimit) {
                        progress.log("表 " + table.displayName() + " 达到 maxRowsPerTable 上限，已截断");
                        return flushAll(cache, applied);
                    }
                    Map<String, String> values = row.getOldRow();
                    if (values == null || values.isEmpty()) {
                        progress.log("表 " + table.displayName() + " 的插入行缺少行值，已跳过：" + row.keyDisplay());
                        continue;
                    }
                    ConflictRoute route = conflictRoute(table, values, decisions);
                    if (route != null) {
                        // 先把已积累的批量插入落库，保证裁决行与普通行的执行顺序可预期
                        for (PreparedStatement pendingStatement : cache.values()) {
                            SyncSupport.flush(pendingStatement);
                        }
                        pending = 0;
                        if (route.decision() == null) {
                            throw new IllegalStateException("表 " + table.displayName() + " 存在唯一键冲突行（键 "
                                    + displayKey(values, route.conflict().getColumns())
                                    + "）尚未裁决，请先在「冲突裁决」里处理后再执行数据合并");
                        }
                        if (ConflictDecision.MODE_UPDATE_BY_UK.equalsIgnoreCase(route.decision().getMode())) {
                            applied += executeUpdateByUniqueKey(connection, dbType, table, values, route.conflict());
                            continue;
                        }
                        if (ConflictDecision.MODE_REMAP_PK.equalsIgnoreCase(route.decision().getMode())) {
                            executeDeleteByUniqueKey(connection, dbType, table, values, route.conflict());
                            // 继续走普通 INSERT：保留基准库（期望状态）的主键
                        }
                    }
                    String columns = String.join(",", values.keySet());
                    PreparedStatement statement = cache.computeIfAbsent("I|" + columns, key -> {
                        try {
                            return connection.prepareStatement(insertSql(dbType, qualified, values.keySet()));
                        } catch (SQLException ex) {
                            throw new IllegalStateException("准备插入语句失败：" + ex.getMessage(), ex);
                        }
                    });
                    try {
                        int index = 1;
                        for (String value : values.values()) {
                            SyncSupport.bind(statement, index++, value);
                        }
                        statement.addBatch();
                        pending++;
                        applied++;
                        if (pending >= batchSize) {
                            SyncSupport.flush(statement);
                            pending = 0;
                        }
                    } catch (IllegalStateException ex) {
                        throw new IllegalStateException("表 " + table.displayName() + " 行 "
                                + row.keyDisplay() + " 无法插入：" + ex.getMessage(), ex);
                    }
                }
                if (page.size() < READ_PAGE_SIZE) {
                    break;
                }
                offset += page.size();
            }
            for (PreparedStatement statement : cache.values()) {
                SyncSupport.flush(statement);
            }
            return applied;
        } finally {
            if (identityInsert) {
                try {
                    JdbcUtil.execute(connection, "SET IDENTITY_INSERT " + qualified + " OFF");
                } catch (SQLException ex) {
                    progress.log("关闭 IDENTITY_INSERT 失败，请人工检查：" + ex.getMessage());
                }
            }
        }
    }

    private long syncUpdates(Connection connection, DataRowStore store, DataDiff diff, TableDataDiff table,
                             DbType dbType, int tableLimit, long alreadyApplied,
                             Map<String, PreparedStatement> cache, ProgressSink progress) throws SQLException {
        long applied = 0;
        String qualified = DbDialect.qualify(dbType, table.getSchema(), table.getName());
        int offset = 0;
        int batchSize = batchSize();
        while (true) {
            List<RowDiff> page = store.read(diff.getId(), table.key(), RowChangeType.UPDATE, offset, READ_PAGE_SIZE);
            if (page == null || page.isEmpty()) {
                break;
            }
            int pending = 0;
            for (RowDiff row : page) {
                if (row == null || row.getChange() != RowChangeType.UPDATE || !row.isSelected()) {
                    continue;
                }
                if (tableLimit > 0 && alreadyApplied + applied >= tableLimit) {
                    progress.log("表 " + table.displayName() + " 达到 maxRowsPerTable 上限，已截断");
                    return flushAll(cache, applied);
                }
                List<ColumnValueChange> changes = row.getChanges();
                List<String> keyColumns = keyColumns(table, row);
                if (changes == null || changes.isEmpty() || keyColumns.isEmpty()) {
                    continue;
                }
                for (ColumnValueChange change : changes) {
                    if (change != null && change.isTruncated()) {
                        throw new IllegalStateException("列 " + change.getColumn()
                                + " 的值被截断，无法安全同步，请关闭截断后重新比对或人工处理");
                    }
                }
                StringBuilder cacheKey = new StringBuilder("U|");
                for (ColumnValueChange change : changes) {
                    if (change != null && change.getColumn() != null) {
                        cacheKey.append(change.getColumn()).append(',');
                    }
                }
                cacheKey.append('|');
                for (String keyColumn : keyColumns) {
                    cacheKey.append(keyColumn).append(',');
                }
                String sqlKey = cacheKey.toString();
                PreparedStatement statement = cache.computeIfAbsent(sqlKey, key -> {
                    try {
                        return connection.prepareStatement(
                                updateSql(dbType, qualified, changes, keyColumns));
                    } catch (SQLException ex) {
                        throw new IllegalStateException("准备更新语句失败：" + ex.getMessage(), ex);
                    }
                });
                try {
                    int index = 1;
                    for (ColumnValueChange change : changes) {
                        if (change == null || change.getColumn() == null) {
                            continue;
                        }
                        SyncSupport.bind(statement, index++, change.getNewValue());
                    }
                    for (String keyColumn : keyColumns) {
                        SyncSupport.bind(statement, index++, keyValue(row, keyColumn));
                    }
                    statement.addBatch();
                    pending++;
                    applied++;
                    if (pending >= batchSize) {
                        SyncSupport.flush(statement);
                        pending = 0;
                    }
                } catch (IllegalStateException ex) {
                    throw new IllegalStateException("表 " + table.displayName() + " 行 "
                            + row.keyDisplay() + " 无法更新：" + ex.getMessage(), ex);
                }
            }
            if (page.size() < READ_PAGE_SIZE) {
                break;
            }
            offset += page.size();
        }
        for (PreparedStatement statement : cache.values()) {
            SyncSupport.flush(statement);
        }
        return applied;
    }

    private long syncDeletes(Connection connection, DataRowStore store, DataDiff diff, TableDataDiff table,
                             DbType dbType, int tableLimit, long alreadyApplied,
                             Map<String, PreparedStatement> cache, ProgressSink progress) throws SQLException {
        long applied = 0;
        String qualified = DbDialect.qualify(dbType, table.getSchema(), table.getName());
        int offset = 0;
        int batchSize = batchSize();
        while (true) {
            List<RowDiff> page = store.read(diff.getId(), table.key(), RowChangeType.DELETE, offset, READ_PAGE_SIZE);
            if (page == null || page.isEmpty()) {
                break;
            }
            int pending = 0;
            for (RowDiff row : page) {
                if (row == null || row.getChange() != RowChangeType.DELETE || !row.isSelected()) {
                    continue;
                }
                if (tableLimit > 0 && alreadyApplied + applied >= tableLimit) {
                    progress.log("表 " + table.displayName() + " 达到 maxRowsPerTable 上限，已截断");
                    return flushAll(cache, applied);
                }
                List<String> keyColumns = keyColumns(table, row);
                if (keyColumns.isEmpty()) {
                    continue;
                }
                String sqlKey = "D|" + String.join(",", keyColumns);
                PreparedStatement statement = cache.computeIfAbsent(sqlKey, key -> {
                    try {
                        return connection.prepareStatement(deleteSql(dbType, qualified, keyColumns));
                    } catch (SQLException ex) {
                        throw new IllegalStateException("准备删除语句失败：" + ex.getMessage(), ex);
                    }
                });
                try {
                    int index = 1;
                    for (String keyColumn : keyColumns) {
                        SyncSupport.bind(statement, index++, keyValue(row, keyColumn));
                    }
                    statement.addBatch();
                    pending++;
                    applied++;
                    if (pending >= batchSize) {
                        SyncSupport.flush(statement);
                        pending = 0;
                    }
                } catch (IllegalStateException ex) {
                    throw new IllegalStateException("表 " + table.displayName() + " 行 "
                            + row.keyDisplay() + " 无法删除：" + ex.getMessage(), ex);
                }
            }
            if (page.size() < READ_PAGE_SIZE) {
                break;
            }
            offset += page.size();
        }
        for (PreparedStatement statement : cache.values()) {
            SyncSupport.flush(statement);
        }
        return applied;
    }

    // ---------------------------------------------------------------- SQL 构造

    private static String insertSql(DbType dbType, String qualified, Set<String> columns) {
        List<String> quoted = new ArrayList<>();
        for (String column : columns) {
            quoted.add(DbDialect.quote(dbType, column));
        }
        List<String> placeholders = new ArrayList<>();
        for (int i = 0; i < quoted.size(); i++) {
            placeholders.add("?");
        }
        return "INSERT INTO " + qualified + " (" + String.join(", ", quoted) + ") VALUES ("
                + String.join(", ", placeholders) + ")";
    }

    private static String updateSql(DbType dbType, String qualified, List<ColumnValueChange> changes,
                                    List<String> keyColumns) {
        List<String> sets = new ArrayList<>();
        for (ColumnValueChange change : changes) {
            if (change != null && change.getColumn() != null) {
                sets.add(DbDialect.quote(dbType, change.getColumn()) + " = ?");
            }
        }
        return "UPDATE " + qualified + " SET " + String.join(", ", sets) + " WHERE "
                + whereClause(dbType, keyColumns);
    }

    private static String deleteSql(DbType dbType, String qualified, List<String> keyColumns) {
        return "DELETE FROM " + qualified + " WHERE " + whereClause(dbType, keyColumns);
    }

    private static String whereClause(DbType dbType, List<String> keyColumns) {
        List<String> conditions = new ArrayList<>();
        for (String keyColumn : keyColumns) {
            conditions.add(DbDialect.quote(dbType, keyColumn) + " = ?");
        }
        return String.join(" AND ", conditions);
    }

    // ---------------------------------------------------------------- 工具

    private List<String> identityColumns(Connection connection, DbType dbType, TableDataDiff table) {
        try {
            return SyncSupport.identityColumns(connection, dbType, table.getSchema(), table.getName());
        } catch (SQLException ex) {
            return List.of();
        }
    }

    private static List<String> keyColumns(TableDataDiff table, RowDiff row) {
        List<String> keyColumns = row.getKeyColumns();
        if (keyColumns == null || keyColumns.isEmpty()) {
            keyColumns = table.getKeyColumns();
        }
        return keyColumns == null ? List.of() : keyColumns;
    }

    /** 键值：优先 keyValues（与 keyColumns 对齐），其次 oldRow/newRow。 */
    private static String keyValue(RowDiff row, String keyColumn) {
        List<String> keyColumns = row.getKeyColumns();
        List<String> keyValues = row.getKeyValues();
        if (keyColumns != null && keyValues != null && keyColumns.size() == keyValues.size()) {
            for (int i = 0; i < keyColumns.size(); i++) {
                if (keyColumns.get(i) != null && keyColumns.get(i).equalsIgnoreCase(keyColumn)) {
                    return keyValues.get(i);
                }
            }
        }
        String value = lookup(row.getNewRow(), keyColumn);
        return value != null ? value : lookup(row.getOldRow(), keyColumn);
    }

    private static String lookup(Map<String, String> row, String column) {
        if (row == null || column == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(column)) {
                return entry.getValue();
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 唯一键冲突裁决

    private record ConflictRoute(UniqueKeyConflict conflict, ConflictDecision decision) {
    }

    private ConflictRoute conflictRoute(TableDataDiff table, Map<String, String> values,
                                        List<ConflictDecision> decisions) {
        List<UniqueKeyConflict> conflicts = table.getConflicts();
        if (conflicts == null || conflicts.isEmpty()) {
            return null;
        }
        for (UniqueKeyConflict conflict : conflicts) {
            String display = displayKey(values, conflict.getColumns());
            if (display == null) {
                continue;
            }
            boolean matched = conflict.getSampleKey() != null && conflict.getSampleKey().equalsIgnoreCase(display);
            if (!matched && conflict.getKeys() != null) {
                for (String key : conflict.getKeys()) {
                    if (key != null && key.equalsIgnoreCase(display)) {
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) {
                continue;
            }
            ConflictDecision exact = null;
            ConflictDecision batch = null;
            for (ConflictDecision decision : decisions) {
                if (decision == null || !same(decision.getTable(), table.key())
                        || !same(decision.getIndexName(), conflict.getIndexName())) {
                    continue;
                }
                if (ConflictDecision.KEY_ANY.equals(decision.getKeyValue())) {
                    batch = decision;
                } else if (same(decision.getKeyValue(), display)) {
                    exact = decision;
                }
            }
            return new ConflictRoute(conflict, exact != null ? exact : batch);
        }
        return null;
    }

    private long executeUpdateByUniqueKey(Connection connection, DbType dbType, TableDataDiff table,
                                          Map<String, String> values, UniqueKeyConflict conflict) throws SQLException {
        Set<String> keyColumns = lowerSet(table.getKeyColumns());
        Set<String> uniqueColumns = lowerSet(conflict.getColumns());
        List<String> setColumns = new ArrayList<>();
        for (String column : values.keySet()) {
            String lower = column == null ? "" : column.toLowerCase(Locale.ROOT);
            if (keyColumns.contains(lower) || uniqueColumns.contains(lower)) {
                continue;
            }
            setColumns.add(column);
        }
        if (setColumns.isEmpty()) {
            return 0;
        }
        String qualified = DbDialect.qualify(dbType, table.getSchema(), table.getName());
        StringBuilder sql = new StringBuilder("UPDATE ").append(qualified).append(" SET ");
        for (int i = 0; i < setColumns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(DbDialect.quote(dbType, setColumns.get(i))).append(" = ?");
        }
        sql.append(" WHERE ");
        appendUniqueKeyWhere(dbType, sql, conflict.getColumns(), conflict.getFilter());
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            int index = 1;
            for (String column : setColumns) {
                SyncSupport.bind(statement, index++, lookup(values, column));
            }
            for (String column : conflict.getColumns()) {
                SyncSupport.bind(statement, index++, lookup(values, column));
            }
            int updated = statement.executeUpdate();
            if (updated == 0) {
                throw new IllegalStateException("唯一键裁决按唯一键更新未命中任何行（键 "
                        + displayKey(values, conflict.getColumns()) + "）");
            }
            return updated;
        }
    }

    private void executeDeleteByUniqueKey(Connection connection, DbType dbType, TableDataDiff table,
                                          Map<String, String> values, UniqueKeyConflict conflict) throws SQLException {
        String qualified = DbDialect.qualify(dbType, table.getSchema(), table.getName());
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(qualified).append(" WHERE ");
        appendUniqueKeyWhere(dbType, sql, conflict.getColumns(), conflict.getFilter());
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            int index = 1;
            for (String column : conflict.getColumns()) {
                SyncSupport.bind(statement, index++, lookup(values, column));
            }
            int deleted = statement.executeUpdate();
            if (deleted == 0) {
                throw new IllegalStateException("唯一键裁决主键重映射时未找到目标旧行（键 "
                        + displayKey(values, conflict.getColumns()) + "）");
            }
        }
    }

    private static void appendUniqueKeyWhere(DbType dbType, StringBuilder sql, List<String> columns,
                                             String filter) {
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(" AND ");
            }
            sql.append(DbDialect.quote(dbType, columns.get(i))).append(" = ?");
        }
        if (filter != null && !filter.isBlank()) {
            sql.append(" AND ").append(filter.trim());
        }
    }

    private static String displayKey(Map<String, String> values, List<String> columns) {
        if (columns == null || columns.isEmpty()) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (String column : columns) {
            if (text.length() > 0) {
                text.append(" | ");
            }
            String value = lookup(values, column);
            text.append(value == null ? "" : value);
        }
        return text.toString();
    }

    private static Set<String> lowerSet(List<String> values) {
        Set<String> result = new HashSet<>();
        if (values != null) {
            for (String value : values) {
                if (value != null) {
                    result.add(value.toLowerCase(Locale.ROOT));
                }
            }
        }
        return result;
    }

    private static boolean same(String left, String right) {
        return left == null ? right == null : left.equalsIgnoreCase(right);
    }
    private static long flushAll(Map<String, PreparedStatement> cache, long applied) throws SQLException {
        for (PreparedStatement statement : cache.values()) {
            SyncSupport.flush(statement);
        }
        return applied;
    }

    private static long expectedRows(TableDataDiff table, DataSelection selection) {
        long rows = 0;
        if (selection.isIncludeInserts()) {
            rows += Math.max(0, table.getInserted());
        }
        if (selection.isIncludeUpdates() && table.isHasKey()) {
            rows += Math.max(0, table.getUpdated());
        }
        if (selection.isIncludeDeletes() && table.isHasKey()) {
            rows += Math.max(0, table.getDeleted());
        }
        return rows;
    }

    private int batchSize() {
        return Math.max(1, properties.getDataBatchSize());
    }

    private static <T> List<T> safe(List<T> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<T> result = new ArrayList<>(values.size());
        for (T value : values) {
            if (value != null) {
                result.add(value);
            }
        }
        return result;
    }
}
