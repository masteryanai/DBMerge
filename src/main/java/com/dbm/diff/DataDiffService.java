package com.dbm.diff;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import org.springframework.stereotype.Service;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.ColumnDef;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.TableDef;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.jdbc.DbDialect;
import com.dbm.metadata.DialectReader;
import com.dbm.metadata.DialectReaderRegistry;
import com.dbm.metadata.KeyResolver;
import com.dbm.metadata.RowCursor;
import com.dbm.metadata.TableDataReader;
import com.dbm.metadata.TableName;
import com.dbm.service.ProgressSink;

import lombok.extern.slf4j.Slf4j;

/**
 * 数据比对引擎：以只读连接分别读取两库的数据，按键列做流式 merge-join。
 *
 * <p>约定：<b>旧库是期望状态，新库是要同步的目标</b>。因此：</p>
 * <ul>
 *   <li>旧库有、新库没有的行 → {@link RowChangeType#INSERT}，源值存放在 {@code oldRow}；</li>
 *   <li>两库都有但值不同 → {@link RowChangeType#UPDATE}，{@code changes} 中
 *       {@code oldValue} = 新库当前值、{@code newValue} = 旧库期望值；</li>
 *   <li>新库有、旧库没有的行 → {@link RowChangeType#DELETE}，行存放在 {@code newRow}，
 *       默认 {@code selected=false}（sqlgen 默认不同步删除）。</li>
 * </ul>
 *
 * <p>有键表使用双向有序游标 + merge-join，任意时刻只持有一行；只有无键表才退化为
 * 全行哈希（内存开销受 {@code dataDiffMaxRowsPerTable} 限制）。逐行差异通过
 * {@link DataRowStore} 追加落盘，内存里只保留 {@code previewRowLimit} 条预览。</p>
 */
@Slf4j
@Service
public class DataDiffService implements DataDiffer {

    private static final String ID_PREFIX = "dd";
    /** 单列值显示截断长度。 */
    private static final int CELL_MAX = 1000;
    /** 行镜像每列截断长度。 */
    private static final int ROW_VALUE_MAX = 2000;
    private static final String KEY_SOURCE_HASH = "HASH";

    private final ConnectionFactory connectionFactory;
    private final DialectReaderRegistry readerRegistry;
    private final TableDataReader tableDataReader;
    private final DataRowStore rowStore;
    private final DbMergeProperties properties;

    public DataDiffService(ConnectionFactory connectionFactory,
                           DialectReaderRegistry readerRegistry,
                           TableDataReader tableDataReader,
                           DataRowStore rowStore,
                           DbMergeProperties properties) {
        this.connectionFactory = connectionFactory;
        this.readerRegistry = readerRegistry;
        this.tableDataReader = tableDataReader;
        this.rowStore = rowStore;
        this.properties = properties;
    }

    // ------------------------------------------------------------------ 主流程

    @Override
    public DataDiff compare(Profile oldProfile, Profile newProfile, List<String> tableKeys, ProgressSink sink)
            throws SQLException, InterruptedException {
        if (oldProfile == null || newProfile == null) {
            throw new IllegalArgumentException("数据比对需要新旧两个连接配置");
        }
        DbType oldType = oldProfile.getDbType();
        DbType newType = newProfile.getDbType();
        if (oldType == null || newType == null) {
            throw new IllegalArgumentException("数据比对需要连接配置指定数据库类型");
        }
        DialectReader oldReader = readerRegistry.forType(oldType);
        DialectReader newReader = readerRegistry.forType(newType);
        ProgressSink progress = sink == null ? ProgressSink.NOOP : sink;
        checkCancelled(progress);

        String dataDiffId = newId();
        String storageDir = rowStore.begin(dataDiffId);
        long started = System.currentTimeMillis();
        List<String> warnings = new ArrayList<>();
        List<TableDataDiff> tableDiffs = new ArrayList<>();
        int tablesCompared = 0;
        int tablesWithDiff = 0;
        long totalInserted = 0;
        long totalUpdated = 0;
        long totalDeleted = 0;
        try (Connection oldConn = connectionFactory.openReadOnly(oldProfile);
             Connection newConn = connectionFactory.openReadOnly(newProfile)) {

            List<SelectedTable> selected = selectTables(oldReader, newReader, oldConn, newConn,
                    tableKeys, warnings);
            progress.progress(0, selected.size(), "数据比对开始：共 " + selected.size() + " 张表");
            int done = 0;
            for (SelectedTable table : selected) {
                checkCancelled(progress);
                String key = table.key();
                TableDataDiff tableDiff = compareOneTable(oldConn, newConn, oldReader, newReader,
                        dataDiffId, table, warnings, progress);
                tableDiffs.add(tableDiff);
                tablesCompared++;
                if (tableDiff.hasDiff()) {
                    tablesWithDiff++;
                }
                totalInserted += tableDiff.getInserted();
                totalUpdated += tableDiff.getUpdated();
                totalDeleted += tableDiff.getDeleted();
                done++;
                progress.progress(done, selected.size(), "数据比对：" + key
                        + "（增 " + tableDiff.getInserted() + " / 改 " + tableDiff.getUpdated()
                        + " / 删 " + tableDiff.getDeleted() + "）");
            }
        } finally {
            rowStore.finish(dataDiffId);
        }

        long duration = System.currentTimeMillis() - started;
        progress.log("数据比对完成：表 " + tablesCompared + " 张，新增行 " + totalInserted
                + "，更新行 " + totalUpdated + "，删除行 " + totalDeleted + "，耗时 " + duration + "ms");
        String matchMode = MatchKeyResolver.MODE_PRIMARY_KEY;
        for (TableDataDiff tableDiff : tableDiffs) {
            if (MatchKeyResolver.MODE_BUSINESS_KEY.equals(tableDiff.getMatchMode())) {
                matchMode = MatchKeyResolver.MODE_BUSINESS_KEY;
                break;
            }
        }
        return DataDiff.builder()
                .id(dataDiffId)
                .matchMode(matchMode)
                .createdAt(Instant.now())
                .durationMs(duration)
                .oldProfileId(oldProfile.getId())
                .oldProfileName(oldProfile.displayName())
                .newProfileId(newProfile.getId())
                .newProfileName(newProfile.displayName())
                .tablesCompared(tablesCompared)
                .tablesWithDiff(tablesWithDiff)
                .totalInserted(totalInserted)
                .totalUpdated(totalUpdated)
                .totalDeleted(totalDeleted)
                .tables(tableDiffs)
                .warnings(warnings)
                .storageDir(storageDir)
                .build();
    }

    // ------------------------------------------------------------ 选择待比对表

    private record SelectedTable(String key, TableName oldTable, TableName newTable) {
    }

    /**
     * 计算待比对表集合：显式指定则逐个校验，否则取两库共有的非视图表。
     * 只有一侧存在的表、视图都跳过并记录 warning。
     */
    private List<SelectedTable> selectTables(DialectReader oldReader, DialectReader newReader,
                                             Connection oldConn, Connection newConn,
                                             List<String> tableKeys, List<String> warnings)
            throws SQLException {
        Map<String, TableName> oldTables = indexTables(oldReader.listTables(oldConn));
        Map<String, TableName> newTables = indexTables(newReader.listTables(newConn));

        List<SelectedTable> selected = new ArrayList<>();
        if (tableKeys != null && !tableKeys.isEmpty()) {
            Set<String> requested = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (String tableKey : tableKeys) {
                if (tableKey != null && !tableKey.isBlank()) {
                    requested.add(tableKey.trim());
                }
            }
            for (String key : requested) {
                TableName oldTable = oldTables.get(key);
                TableName newTable = newTables.get(key);
                if (oldTable == null && newTable == null) {
                    warnings.add("两库都不存在表 " + key + "，已跳过");
                    continue;
                }
                if (oldTable == null) {
                    warnings.add("表 " + key + " 只存在于新库，已跳过数据比对");
                    continue;
                }
                if (newTable == null) {
                    warnings.add("表 " + key + " 只存在于旧库，已跳过数据比对");
                    continue;
                }
                if (oldTable.isView() || newTable.isView()) {
                    warnings.add("表 " + key + " 是视图，已跳过数据比对");
                    continue;
                }
                selected.add(new SelectedTable(key, oldTable, newTable));
            }
            return selected;
        }

        // 未指定表：取两库共有的非视图表
        Set<String> union = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        union.addAll(oldTables.keySet());
        union.addAll(newTables.keySet());
        int onlyOld = 0;
        int onlyNew = 0;
        int views = 0;
        for (String key : union) {
            TableName oldTable = oldTables.get(key);
            TableName newTable = newTables.get(key);
            if (oldTable == null) {
                onlyNew++;
                continue;
            }
            if (newTable == null) {
                onlyOld++;
                continue;
            }
            if (oldTable.isView() || newTable.isView()) {
                views++;
                continue;
            }
            selected.add(new SelectedTable(key, oldTable, newTable));
        }
        if (onlyOld > 0) {
            warnings.add("有 " + onlyOld + " 张表只存在于旧库，未参与数据比对");
        }
        if (onlyNew > 0) {
            warnings.add("有 " + onlyNew + " 张表只存在于新库，未参与数据比对");
        }
        if (views > 0) {
            warnings.add("已跳过 " + views + " 个视图（数据比对只处理表）");
        }
        return selected;
    }

    // ------------------------------------------------------------- 单表比对流程

    private TableDataDiff compareOneTable(Connection oldConn, Connection newConn,
                                          DialectReader oldReader, DialectReader newReader,
                                          String dataDiffId, SelectedTable table, List<String> warnings,
                                          ProgressSink progress) throws InterruptedException {
        String key = table.key();
        long tableStart = System.currentTimeMillis();
        TableDataDiff result = TableDataDiff.builder()
                .schema(schemaOf(table.oldTable()))
                .name(nameOf(table.oldTable()))
                .tableType(trimToNull(table.oldTable().type()))
                .keyColumns(new ArrayList<>())
                .keySource(KEY_SOURCE_HASH)
                .hasKey(false)
                .previewRows(new ArrayList<>())
                .selected(true)
                .build();
        try {
            String oldSchema = table.oldTable().schema();
            String oldName = table.oldTable().name();
            String newSchema = table.newTable().schema();
            String newName = table.newTable().name();
            TableDef oldTable = oldReader.readTable(oldConn, oldSchema, oldName);
            TableDef newTable = newReader.readTable(newConn, newSchema, newName);
            if (oldTable == null || newTable == null) {
                throw new SQLException("无法读取表定义");
            }
            if (oldTable.isView() || newTable.isView()) {
                result.setError("该对象是视图，数据比对只处理表");
                warnings.add("表 " + key + " 是视图，已跳过数据比对");
                return result;
            }
            compareTableRows(oldConn, newConn, oldReader, newReader, dataDiffId, table,
                    oldTable, newTable, result, warnings, progress);
        } catch (InterruptedException e) {
            // 取消必须向上冒泡为 InterruptedException，不能当普通单表错误吞掉
            throw e;
        } catch (Exception e) {
            // 单表失败不中断整次比对，记录错误后继续
            result.setError(rootMessage(e));
            warnings.add("表 " + key + " 比对失败：" + rootMessage(e));
            log.warn("表 {} 数据比对失败", key, e);
        }
        result.setDurationMs(System.currentTimeMillis() - tableStart);
        return result;
    }

    private void compareTableRows(Connection oldConn, Connection newConn,
                                  DialectReader oldReader, DialectReader newReader,
                                  String dataDiffId, SelectedTable table,
                                  TableDef oldTable, TableDef newTable,
                                  TableDataDiff result, List<String> warnings, ProgressSink progress)
            throws SQLException, InterruptedException {
        long cap = properties.getDataDiffMaxRowsPerTable();
        int previewLimit = Math.max(0, properties.getPreviewRowLimit());
        String tableKey = table.key();
        String schema = schemaOf(table.oldTable());

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(oldTable, newTable);
        List<String> matchColumns = new ArrayList<>(matchKey.matchColumns());
        List<String> primaryKeyColumns = targetPrimaryKeyColumns(newTable);
        boolean identityPk = isIdentityPrimaryKey(newTable, primaryKeyColumns);

        // 比对列 = 两库共有列，按旧库列顺序排列；两库分别使用各自的列名拼 SQL
        List<String> oldColumns = new ArrayList<>();
        List<String> newColumns = new ArrayList<>();
        List<ColumnDef> columnDefs = new ArrayList<>();
        for (ColumnDef oldColumn : safeColumns(oldTable)) {
            ColumnDef newColumn = newTable.column(oldColumn.getName());
            if (newColumn == null) {
                continue;
            }
            oldColumns.add(oldColumn.getName());
            newColumns.add(newColumn.getName());
            columnDefs.add(oldColumn);
        }
        if (oldColumns.isEmpty()) {
            throw new IllegalArgumentException("两库该表没有共同列，无法比对");
        }
        List<String> oldMatchColumns = actualColumnNames(oldTable, matchColumns);
        List<String> newMatchColumns = actualColumnNames(newTable, matchColumns);
        boolean matchKeyUnavailable = !matchColumns.isEmpty()
                && (oldMatchColumns.size() != matchColumns.size()
                || newMatchColumns.size() != matchColumns.size());
        if (matchKeyUnavailable) {
            warnings.add("表 " + tableKey + " 的匹配键 " + matchColumns
                    + " 无法在两侧同时定位，已退化为全行哈希比对");
            matchColumns = new ArrayList<>();
            oldMatchColumns = List.of();
            newMatchColumns = List.of();
        }
        result.setMatchMode(matchColumns.isEmpty()
                ? MatchKeyResolver.MODE_PRIMARY_KEY : matchKey.matchMode());
        result.setMatchIndexName(matchColumns.isEmpty() ? null : matchKey.matchIndexName());
        result.setMatchColumns(new ArrayList<>(matchColumns));
        result.setPrimaryKeyColumns(new ArrayList<>(primaryKeyColumns));
        result.setIdentityPk(identityPk);
        result.setKeyColumns(new ArrayList<>(matchColumns));
        result.setHasKey(!matchColumns.isEmpty());
        result.setKeySource(matchColumns.isEmpty() ? KEY_SOURCE_HASH
                : (matchKey.businessKey() ? "UNIQUE KEY" : "PRIMARY KEY"));

        // SELECT 列 = 共有列 + 两侧主键列（生成目标库定位键用）；已在共有列中时不重复追加
        List<String> oldSelectColumns = new ArrayList<>(oldColumns);
        List<String> newSelectColumns = new ArrayList<>(newColumns);
        appendMissingColumns(oldSelectColumns, actualColumnNames(oldTable, targetPrimaryKeyColumns(oldTable)));
        appendMissingColumns(newSelectColumns, actualColumnNames(newTable, primaryKeyColumns));

        int[] oldKeyIndexes = indexesOf(oldSelectColumns, oldMatchColumns);
        int[] newKeyIndexes = indexesOf(newSelectColumns, newMatchColumns);
        int[] newPkIndexes = indexesOf(newSelectColumns, primaryKeyColumns);
        List<ColumnDef> keyDefs = new ArrayList<>(oldMatchColumns.size());
        for (String matchColumn : oldMatchColumns) {
            keyDefs.add(oldTable.column(matchColumn));
        }
        List<String> oldOrderBy = oldMatchColumns;
        List<String> newOrderBy = newMatchColumns;
        int fetchSize = Math.max(properties.getDataBatchSize(), 100);

        if (matchColumns.isEmpty()) {
            if (!matchKeyUnavailable) {
                warnings.add("表 " + tableKey + " 没有可用的主键/唯一键，已退化为全行哈希比对（内存占用较高）");
            }
            hashCompare(oldConn, newConn, oldReader, newReader, dataDiffId, tableKey, schema,
                    oldTable, newTable, oldColumns, newColumns, columnDefs, result, warnings, cap, previewLimit,
                    progress);
            return;
        }

        DbType oldType = oldReader.dbType();
        DbType newType = newReader.dbType();
        if (oldType != newType) {
            warnings.add("表 " + tableKey + " 两侧方言不同（" + oldType + " / " + newType
                    + "），已退化为全行哈希比对");
            clearMatchKey(result);
            hashCompare(oldConn, newConn, oldReader, newReader, dataDiffId, tableKey, schema,
                    oldTable, newTable, oldColumns, newColumns, columnDefs, result, warnings, cap, previewLimit,
                    progress);
            return;
        }
        // SQL Server 的 CI 排序规则按「字典」顺序排（标点、数字、下划线权重与 Java 字符码位不同，
        // 例如 'SCC#SKU_1' 会排在 'SCC#SKU001' 之前），直接拿数据库顺序做归并会与 Java 比较器不一致
        // 而产生大量伪差异。这里改用二进制排序规则让数据库顺序与 String.compareTo 完全一致。
        boolean binaryKeyOrder = oldType == DbType.SQLSERVER;
        List<String> oldOrderColumns = binaryKeyOrder ? List.of() : oldOrderBy;
        List<String> newOrderColumns = binaryKeyOrder ? List.of() : newOrderBy;
        List<String> oldOrderExpressions = binaryKeyOrder ? binaryKeyOrder(oldType, oldOrderBy, keyDefs) : List.of();
        List<String> newOrderExpressions = binaryKeyOrder ? binaryKeyOrder(newType, newOrderBy, keyDefs) : List.of();
        // merge-join：两个有序游标同时前进，任意时刻各只持有一行
        // 顺带收集「更新行里发生变化的列」，用于判定该表是否只是创建/修改时间不同
        List<String> updatedColumns = new ArrayList<>();
        try (RowCursor oldCursor = tableDataReader.open(oldConn, oldType, schema,
                table.oldTable().name(), oldSelectColumns, oldOrderColumns, oldOrderExpressions, fetchSize);
             RowCursor newCursor = tableDataReader.open(newConn, newType,
                     schemaOf(table.newTable()), table.newTable().name(),
                     newSelectColumns, newOrderColumns, newOrderExpressions, fetchSize)) {

            String[] oldRow = fetch(oldCursor);
            if (oldRow != null) {
                result.setOldRowCount(result.getOldRowCount() + 1);
            }
            String[] newRow = fetch(newCursor);
            if (newRow != null) {
                result.setNewRowCount(result.getNewRowCount() + 1);
            }
            while (oldRow != null || newRow != null) {
                // 流式比对期间也要响应取消，否则大表取消后要等很久
                checkCancelled(progress);
                if (cap > 0 && result.getOldRowCount() + result.getNewRowCount() > cap) {
                    result.setTruncated(true);
                    warnings.add("表 " + tableKey + " 超过最大行数限制 " + cap + "，已截断");
                    break;
                }
                int compare;
                if (oldRow == null) {
                    compare = 1;
                } else if (newRow == null) {
                    compare = -1;
                } else {
                    compare = compareKeys(oldRow, oldKeyIndexes, newRow, newKeyIndexes, keyDefs,
                            binaryKeyOrder);
                }
                if (compare < 0) {
                    // 旧库有、新库没有 → 需要插入
                    // IDENTITY 主键由目标库生成，不写主键；否则沿用基准库主键值
                    List<String> insertTargetKeyColumns = identityPk
                            ? List.of() : new ArrayList<>(primaryKeyColumns);
                    List<String> insertTargetKeyValues = identityPk
                            ? List.of() : alignedValues(oldRow, primaryKeyColumns, oldSelectColumns);
                    RowDiff diff = RowDiff.builder()
                            .change(RowChangeType.INSERT)
                            .keyColumns(new ArrayList<>(matchColumns))
                            .keyValues(keyValues(oldRow, oldKeyIndexes))
                            .targetKeyColumns(new ArrayList<>(insertTargetKeyColumns))
                            .targetKeyValues(new ArrayList<>(insertTargetKeyValues))
                            .oldRow(rowImage(oldRow, oldColumns))
                            .newRow(new LinkedHashMap<>())
                            .selected(true)
                            .build();
                    result.setInserted(result.getInserted() + 1);
                    emit(dataDiffId, tableKey, diff, result, previewLimit);
                    oldRow = advance(oldCursor, result, true);
                } else if (compare > 0) {
                    // 新库多出的行 → 删除（默认不参与同步）
                    RowDiff diff = RowDiff.builder()
                            .change(RowChangeType.DELETE)
                            .keyColumns(new ArrayList<>(matchColumns))
                            .keyValues(keyValues(newRow, newKeyIndexes))
                            .targetKeyColumns(new ArrayList<>(primaryKeyColumns))
                            .targetKeyValues(keyValues(newRow, newPkIndexes))
                            .oldRow(new LinkedHashMap<>())
                            .newRow(rowImage(newRow, newColumns))
                            .selected(false)
                            .build();
                    result.setDeleted(result.getDeleted() + 1);
                    emit(dataDiffId, tableKey, diff, result, previewLimit);
                    newRow = advance(newCursor, result, false);
                } else {
                    // 同一行：比较共有列；业务键配对时主键列只用于定位目标行，不参与值比较
                    // （备份还原副本的 IDENTITY 主键重排不应被误判成 UPDATE）
                    List<ColumnValueChange> changes = new ArrayList<>();
                    for (int i = 0; i < oldColumns.size(); i++) {
                        if (matchKey.businessKey()
                                && containsIgnoreCase(primaryKeyColumns, oldColumns.get(i))) {
                            continue;
                        }
                        String currentValue = newRow[i];
                        String desiredValue = oldRow[i];
                        if (!Objects.equals(currentValue, desiredValue)) {
                            boolean[] truncated = new boolean[1];
                            changes.add(new ColumnValueChange(oldColumns.get(i),
                                    truncate(currentValue, CELL_MAX, truncated),
                                    truncate(desiredValue, CELL_MAX, truncated),
                                    truncated[0]));
                        }
                    }
                    if (changes.isEmpty()) {
                        result.setUnchanged(result.getUnchanged() + 1);
                    } else {
                        for (ColumnValueChange change : changes) {
                            if (!updatedColumns.contains(change.getColumn())) {
                                updatedColumns.add(change.getColumn());
                            }
                        }
                        RowDiff diff = RowDiff.builder()
                                .change(RowChangeType.UPDATE)
                                .keyColumns(new ArrayList<>(matchColumns))
                                .keyValues(keyValues(oldRow, oldKeyIndexes))
                                .targetKeyColumns(new ArrayList<>(primaryKeyColumns))
                                .targetKeyValues(keyValues(newRow, newPkIndexes))
                                .changes(changes)
                                .oldRow(rowImage(oldRow, oldColumns))
                                .newRow(rowImage(newRow, newColumns))
                                .selected(true)
                                .build();
                        result.setUpdated(result.getUpdated() + 1);
                        emit(dataDiffId, tableKey, diff, result, previewLimit);
                    }
                    oldRow = advance(oldCursor, result, true);
                    newRow = advance(newCursor, result, false);
                }
            }
        }
        result.setUpdatedColumns(updatedColumns);
        result.setTimestampOnly(TimestampOnlyPolicy.isOnlyTimestampDiff(result));
    }

    /**
     * 无键表兜底：旧库全行哈希入内存，新库流式比对；相同行计 UNCHANGED，
     * 新库多出计 DELETE，旧库剩余计 INSERT。
     */
    private void hashCompare(Connection oldConn, Connection newConn,
                             DialectReader oldReader, DialectReader newReader,
                             String dataDiffId, String tableKey, String schema,
                             TableDef oldTable, TableDef newTable,
                             List<String> oldColumns, List<String> newColumns, List<ColumnDef> columnDefs,
                             TableDataDiff result, List<String> warnings, long cap, int previewLimit,
                             ProgressSink progress)
            throws SQLException, InterruptedException {
        int fetchSize = Math.max(properties.getDataBatchSize(), 100);
        Map<String, List<String[]>> buckets = new LinkedHashMap<>();
        try (RowCursor oldCursor = tableDataReader.open(oldConn, oldReader.dbType(), schemaOf(oldTable),
                oldTable.getName(), oldColumns, List.of(), fetchSize)) {
            String[] row;
            while ((row = fetch(oldCursor)) != null) {
                checkCancelled(progress);
                result.setOldRowCount(result.getOldRowCount() + 1);
                if (cap > 0 && result.getOldRowCount() > cap) {
                    result.setTruncated(true);
                    warnings.add("表 " + tableKey + " 超过最大行数限制 " + cap + "，已截断");
                    return;
                }
                buckets.computeIfAbsent(rowHash(row), k -> new ArrayList<>()).add(row);
            }
        }
        try (RowCursor newCursor = tableDataReader.open(newConn, newReader.dbType(),
                schemaOf(newTable), newTable.getName(), newColumns, List.of(), fetchSize)) {
            String[] row;
            while ((row = fetch(newCursor)) != null) {
                checkCancelled(progress);
                result.setNewRowCount(result.getNewRowCount() + 1);
                if (cap > 0 && result.getOldRowCount() + result.getNewRowCount() > cap) {
                    result.setTruncated(true);
                    warnings.add("表 " + tableKey + " 超过最大行数限制 " + cap + "，已截断");
                    return;
                }
                List<String[]> candidates = buckets.get(rowHash(row));
                if (candidates != null && !candidates.isEmpty()) {
                    candidates.remove(candidates.size() - 1);
                    result.setUnchanged(result.getUnchanged() + 1);
                } else {
                    RowDiff diff = RowDiff.builder()
                            .change(RowChangeType.DELETE)
                            .keyColumns(new ArrayList<>())
                            .keyValues(new ArrayList<>())
                            .oldRow(new LinkedHashMap<>())
                            .newRow(rowImage(row, newColumns))
                            .selected(false)
                            .build();
                    result.setDeleted(result.getDeleted() + 1);
                    emit(dataDiffId, tableKey, diff, result, previewLimit);
                }
            }
        }
        // 旧库剩余行 → 需要插入
        for (List<String[]> rows : buckets.values()) {
            for (String[] row : rows) {
                checkCancelled(progress);
                RowDiff diff = RowDiff.builder()
                        .change(RowChangeType.INSERT)
                        .keyColumns(new ArrayList<>())
                        .keyValues(new ArrayList<>())
                        .oldRow(rowImage(row, oldColumns))
                        .newRow(new LinkedHashMap<>())
                        .selected(true)
                        .build();
                result.setInserted(result.getInserted() + 1);
                emit(dataDiffId, tableKey, diff, result, previewLimit);
            }
        }
    }

    // ------------------------------------------------------------------ 行工具

    private void emit(String dataDiffId, String tableKey, RowDiff row, TableDataDiff result, int previewLimit) {
        rowStore.append(dataDiffId, tableKey, row);
        if (result.getPreviewRows().size() < previewLimit) {
            result.getPreviewRows().add(row);
        }
    }

    private static String[] fetch(RowCursor cursor) throws SQLException {
        return cursor.next() ? cursor.values() : null;
    }

    private static String[] advance(RowCursor cursor, TableDataDiff result, boolean oldSide)
            throws SQLException {
        String[] row = fetch(cursor);
        if (row != null) {
            if (oldSide) {
                result.setOldRowCount(result.getOldRowCount() + 1);
            } else {
                result.setNewRowCount(result.getNewRowCount() + 1);
            }
        }
        return row;
    }

    private static int compareKeys(String[] oldRow, int[] oldIndexes, String[] newRow, int[] newIndexes,
                                   List<ColumnDef> keyDefs, boolean binaryKeyOrder) {
        for (int i = 0; i < oldIndexes.length; i++) {
            int index = oldIndexes[i];
            String left = index < oldRow.length ? oldRow[index] : null;
            String right = index < newRow.length ? newRow[newIndexes[i]] : null;
            int compare = compareKeyValue(left, right, keyDefs.get(i), binaryKeyOrder);
            if (compare != 0) {
                return compare;
            }
        }
        return 0;
    }

    /**
     * 键值比较必须与数据库 ORDER BY 的顺序一致：数值按数值比较；字符串在 SQL Server 下按
     * 二进制排序规则比较（String.compareTo，与 {@code COLLATE Latin1_General_BIN} 一致），
     * 其它方言按大小写不敏感比较（常见默认排序规则）。
     * NULL 排最前（ASC 默认）。
     */
    private static int compareKeyValue(String left, String right, ColumnDef def, boolean binaryKeyOrder) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return -1;
        }
        if (right == null) {
            return 1;
        }
        String dataType = def == null ? null : normalizeType(def.getDataType());
        if (isNumericType(dataType)) {
            try {
                return new BigDecimal(left.trim()).compareTo(new BigDecimal(right.trim()));
            } catch (NumberFormatException ignore) {
                // 落回字符串比较
            }
        }
        if (binaryKeyOrder) {
            return left.compareTo(right);
        }
        int compare = left.compareToIgnoreCase(right);
        if (compare != 0) {
            return compare;
        }
        return left.compareTo(right);
    }

    /**
     * 为 SQL Server 生成 ORDER BY 表达式列表：字符串键列追加 {@code COLLATE Latin1_General_BIN}
     * 让数据库顺序与 {@code String.compareTo} 完全一致（默认 CI 排序规则是字典序，标点/数字权重
     * 与 Java 字符码位不同，会造成流式归并错位）；数值列保持原样。
     */
    private static List<String> binaryKeyOrder(DbType dbType, List<String> orderColumns,
                                               List<ColumnDef> keyDefs) {
        if (orderColumns == null || orderColumns.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (int i = 0; i < orderColumns.size(); i++) {
            ColumnDef def = i < keyDefs.size() ? keyDefs.get(i) : null;
            String type = normalizeType(def == null ? null : def.getDataType());
            String quoted = DbDialect.quote(dbType, orderColumns.get(i));
            boolean textKey = type != null && (type.contains("CHAR") || type.contains("TEXT"));
            result.add(textKey ? quoted + " COLLATE Latin1_General_BIN" : quoted);
        }
        return result;
    }

    private static boolean isNumericType(String type) {
        if (type == null) {
            return false;
        }
        return switch (type) {
            case "TINYINT", "SMALLINT", "MEDIUMINT", "INT", "INTEGER", "BIGINT",
                    "DECIMAL", "NUMERIC", "NUMBER", "MONEY", "SMALLMONEY",
                    "FLOAT", "REAL", "DOUBLE", "DOUBLE PRECISION", "BIT" -> true;
            default -> false;
        };
    }

    private static String normalizeType(String type) {
        return type == null ? null : type.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static List<String> keyValues(String[] row, int[] indexes) {
        List<String> values = new ArrayList<>(indexes.length);
        for (int index : indexes) {
            values.add(index < row.length ? row[index] : null);
        }
        return values;
    }

    private static LinkedHashMap<String, String> rowImage(String[] row, List<String> columns) {
        LinkedHashMap<String, String> image = new LinkedHashMap<>();
        for (int i = 0; i < columns.size() && i < row.length; i++) {
            image.put(columns.get(i), truncate(row[i], ROW_VALUE_MAX, null));
        }
        return image;
    }

    private static String truncate(String value, int max, boolean[] truncated) {
        if (value == null || value.length() <= max) {
            return value;
        }
        if (truncated != null) {
            truncated[0] = true;
        }
        return value.substring(0, max);
    }

    /** 无键表的行哈希键：长度前缀 + 分隔符，避免列值拼接歧义。 */
    private static String rowHash(String[] row) {
        StringBuilder builder = new StringBuilder(row.length * 16);
        for (String value : row) {
            if (value == null) {
                builder.append('\u0000');
            } else {
                builder.append(value.length()).append(':').append(value);
            }
            builder.append('\u0001');
        }
        return builder.toString();
    }

    private static int[] indexesOf(List<String> columns, List<String> names) {
        int[] indexes = new int[names.size()];
        for (int i = 0; i < names.size(); i++) {
            indexes[i] = indexOfIgnoreCase(columns, names.get(i));
        }
        return indexes;
    }

    private static int indexOfIgnoreCase(List<String> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- 其他工具

    /** 目标表主键列的真实列名；没有主键或元数据不完整时返回空列表。 */
    private static List<String> targetPrimaryKeyColumns(TableDef table) {
        return actualColumnNames(table, KeyResolver.primaryKeyColumns(table));
    }

    /** 目标表主键是否 IDENTITY 自增主键（主键列全部为 identity 列）。 */
    private static boolean isIdentityPrimaryKey(TableDef table, List<String> primaryKeyColumns) {
        if (primaryKeyColumns == null || primaryKeyColumns.isEmpty()) {
            return false;
        }
        for (String column : primaryKeyColumns) {
            ColumnDef def = table.column(column);
            if (def == null || !def.isIdentity()) {
                return false;
            }
        }
        return true;
    }

    /** 把列名解析为表定义中的真实列名；任一列不存在则返回空列表。 */
    private static List<String> actualColumnNames(TableDef table, List<String> names) {
        if (table == null || names == null || names.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(names.size());
        for (String name : names) {
            if (name == null || name.isBlank()) {
                return List.of();
            }
            ColumnDef column = table.column(name);
            if (column == null || column.getName() == null) {
                return List.of();
            }
            result.add(column.getName());
        }
        return result;
    }

    private static void appendMissingColumns(List<String> columns, List<String> candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !containsIgnoreCase(columns, candidate)) {
                columns.add(candidate);
            }
        }
    }

    /** 按列名从行里取值；任一列缺失时返回空列表（目标库定位键宁可缺省也不拼错列）。 */
    private static List<String> alignedValues(String[] row, List<String> columns, List<String> selectColumns) {
        if (columns == null || columns.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> values = new ArrayList<>(columns.size());
        for (String column : columns) {
            int index = indexOfIgnoreCase(selectColumns, column);
            if (index < 0 || index >= row.length) {
                return new ArrayList<>();
            }
            values.add(row[index]);
        }
        return values;
    }

    /** 哈希退化时清掉匹配键信息，避免遗留“看起来有业务键”的字段。 */
    private static void clearMatchKey(TableDataDiff result) {
        result.setMatchMode(MatchKeyResolver.MODE_PRIMARY_KEY);
        result.setMatchIndexName(null);
        result.setMatchColumns(new ArrayList<>());
        result.setKeyColumns(new ArrayList<>());
        result.setHasKey(false);
        result.setKeySource(KEY_SOURCE_HASH);
    }

    private static boolean containsIgnoreCase(List<String> values, String target) {
        return indexOfIgnoreCase(values, target) >= 0;
    }

    private static List<ColumnDef> safeColumns(TableDef table) {
        if (table.getColumns() == null || table.getColumns().isEmpty()) {
            return List.of();
        }
        List<ColumnDef> columns = new ArrayList<>(table.getColumns().size());
        for (ColumnDef column : table.getColumns()) {
            if (column != null && column.getName() != null) {
                columns.add(column);
            }
        }
        return columns;
    }

    private static Map<String, TableName> indexTables(List<TableName> tables) {
        Map<String, TableName> map = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (tables == null) {
            return map;
        }
        for (TableName table : tables) {
            if (table == null || table.name() == null) {
                continue;
            }
            map.putIfAbsent(table.key(), table);
        }
        return map;
    }

    private static void checkCancelled(ProgressSink sink) throws InterruptedException {
        try {
            sink.checkCancelled();
        } catch (CancellationException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedException("数据比对已被取消");
        }
    }

    private static String schemaOf(TableName table) {
        return table == null || table.schema() == null ? "" : table.schema();
    }

    private static String nameOf(TableName table) {
        return table == null || table.name() == null ? "" : table.name();
    }

    private static String schemaOf(TableDef table) {
        return table == null || table.getSchema() == null ? "" : table.getSchema();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message.trim();
    }

    private static String newId() {
        return ID_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
