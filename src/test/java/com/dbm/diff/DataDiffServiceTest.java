package com.dbm.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.ColumnDef;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.TableDef;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.metadata.DialectReader;
import com.dbm.metadata.DialectReaderRegistry;
import com.dbm.metadata.RowCursor;
import com.dbm.metadata.TableDataReader;
import com.dbm.metadata.TableName;
import com.dbm.service.ProgressSink;
import com.dbm.store.JsonStore;

/**
 * DataDiffService 的纯单元测试：mock DialectReader / TableDataReader / RowCursor，
 * 用真实 {@link JsonlDataRowStore} + {@link JsonStore} 验证落盘内容。
 *
 * <p>重点覆盖：双向 merge-join、数据方向约定（旧库=期望状态）、共有列过滤、
 * 无键表 HASH 退化、长值截断、单表异常继续、取消抛出 InterruptedException、空表。</p>
 */
class DataDiffServiceTest {

    private static final Pattern DATA_DIFF_ID = Pattern.compile("dd[0-9a-f]{16}");

    @TempDir
    Path tempDir;

    private DbMergeProperties props;
    private JsonlDataRowStore rowStore;
    private ConnectionFactory connectionFactory;
    private DialectReader reader;
    private TableDataReader tableDataReader;
    private DataDiffService service;

    private Connection oldConn;
    private Connection newConn;
    private Profile oldProfile;
    private Profile newProfile;

    @BeforeEach
    void setUp() {
        props = new DbMergeProperties();
        props.setDataDir(tempDir.toString());
        props.setPreviewRowLimit(200);
        props.setDataBatchSize(100);
        props.setDataDiffMaxRowsPerTable(1_000_000L);
        rowStore = new JsonlDataRowStore(new JsonStore(props));

        oldConn = mock(Connection.class);
        newConn = mock(Connection.class);
        connectionFactory = mock(ConnectionFactory.class);
        try {
            when(connectionFactory.openReadOnly(any(Profile.class))).thenReturn(oldConn, newConn);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }

        reader = mock(DialectReader.class);
        when(reader.dbType()).thenReturn(DbType.SQLSERVER);
        tableDataReader = mock(TableDataReader.class);

        service = new DataDiffService(connectionFactory,
                new DialectReaderRegistry(List.of(reader)), tableDataReader, rowStore, props);

        oldProfile = profile("old", "scc", Role.OLD);
        newProfile = profile("new", "scc_2", Role.NEW);
    }

    @Test
    @DisplayName("有键表 merge-join：INSERT/UPDATE/DELETE/UNCHANGED 计数与数据方向正确并落盘")
    void mergeJoinProducesCorrectDirectionsAndCounts() throws Exception {
        TableDef oldTable = table("T_MAIN",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_MAIN", "PK"));
        TableDef newTable = table("T_MAIN",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_MAIN", "PK"));
        stubTables(oldTable, newTable);

        stubOpen("T_MAIN",
                cursor(row("1", "a"), row("2", "b"), row("3", "c")),
                cursor(row("2", "b"), row("3", "x"), row("4", "d")));

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_MAIN"), ProgressSink.NOOP);

        assertTrue(DATA_DIFF_ID.matcher(diff.getId()).matches(), "id 应为 dd+16hex: " + diff.getId());
        assertNotNull(diff.getStorageDir());
        assertNotNull(diff.getCreatedAt());
        assertEquals(1, diff.getTablesCompared());
        assertEquals(1, diff.getTablesWithDiff());
        assertEquals(1L, diff.getTotalInserted());
        assertEquals(1L, diff.getTotalUpdated());
        assertEquals(1L, diff.getTotalDeleted());
        assertTrue(diff.hasChanges());

        TableDataDiff table = diff.table("dbo.T_MAIN");
        assertNotNull(table);
        assertEquals(List.of("PK"), table.getKeyColumns());
        assertEquals("PRIMARY KEY", table.getKeySource());
        assertTrue(table.isHasKey());
        assertEquals(3L, table.getOldRowCount());
        assertEquals(3L, table.getNewRowCount());
        assertEquals(1L, table.getInserted());
        assertEquals(1L, table.getUpdated());
        assertEquals(1L, table.getDeleted());
        assertEquals(1L, table.getUnchanged());
        assertEquals(3L, table.totalDiffs());
        assertFalse(table.isTruncated());
        assertNull(table.getError());
        assertEquals(3, table.getPreviewRows().size(), "预览行应包含全部 3 条差异行");

        // INSERT：源行在 oldRow（SQL 生成用旧库值 INSERT）
        List<RowDiff> inserts = rowStore.read(diff.getId(), "dbo.T_MAIN", RowChangeType.INSERT, 0, 10);
        assertEquals(1, inserts.size());
        RowDiff insert = inserts.get(0);
        assertEquals(RowChangeType.INSERT, insert.getChange());
        assertEquals(List.of("1"), insert.getKeyValues());
        assertEquals("a", insert.getOldRow().get("V"));
        assertTrue(insert.isSelected());
        assertTrue(insert.getChanges().isEmpty());

        // UPDATE：oldValue=新库当前值(x)，newValue=旧库期望值(c)
        List<RowDiff> updates = rowStore.read(diff.getId(), "dbo.T_MAIN", RowChangeType.UPDATE, 0, 10);
        assertEquals(1, updates.size());
        RowDiff update = updates.get(0);
        assertEquals(RowChangeType.UPDATE, update.getChange());
        assertEquals(List.of("3"), update.getKeyValues());
        assertEquals(1, update.getChanges().size());
        ColumnValueChange change = update.getChanges().get(0);
        assertEquals("V", change.getColumn());
        assertEquals("x", change.getOldValue());
        assertEquals("c", change.getNewValue());
        assertFalse(change.isTruncated());
        assertEquals("c", update.getOldRow().get("V"));
        assertEquals("x", update.getNewRow().get("V"));

        // DELETE：新库多出的行在 newRow，默认 selected=false
        List<RowDiff> deletes = rowStore.read(diff.getId(), "dbo.T_MAIN", RowChangeType.DELETE, 0, 10);
        assertEquals(1, deletes.size());
        RowDiff delete = deletes.get(0);
        assertEquals(RowChangeType.DELETE, delete.getChange());
        assertEquals(List.of("4"), delete.getKeyValues());
        assertEquals("d", delete.getNewRow().get("V"));
        assertFalse(delete.isSelected());

        // UNCHANGED 只计数、不落盘
        assertEquals(0L, rowStore.count(diff.getId(), "dbo.T_MAIN", RowChangeType.UNCHANGED));
        assertTrue(rowStore.read(diff.getId(), "dbo.T_MAIN", RowChangeType.UNCHANGED, 0, 10).isEmpty());
    }

    @Test
    @DisplayName("无键表退化为全行哈希：keySource=HASH、每次差异行带完整行镜像")
    void keylessTableFallsBackToRowHash() throws Exception {
        TableDef oldTable = table("T_HASH",
                List.of(col("A", "int", false), col("B", "varchar(20)", true)));
        TableDef newTable = table("T_HASH",
                List.of(col("A", "int", false), col("B", "varchar(20)", true)));
        stubTables(oldTable, newTable);

        stubOpen("T_HASH",
                cursor(row("1", "a"), row("2", "b")),
                cursor(row("1", "a"), row("2", "z")));

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_HASH"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_HASH");
        assertNotNull(table);
        assertFalse(table.isHasKey());
        assertEquals("HASH", table.getKeySource());
        assertTrue(table.getKeyColumns().isEmpty());
        assertEquals(2L, table.getOldRowCount());
        assertEquals(2L, table.getNewRowCount());
        assertEquals(1L, table.getInserted());
        assertEquals(1L, table.getDeleted());
        assertEquals(1L, table.getUnchanged());
        assertEquals(0L, table.getUpdated());
        assertTrue(diff.getWarnings().stream().anyMatch(w -> w.contains("全行哈希")),
                "无键表应产生 HASH 退化警告: " + diff.getWarnings());

        List<RowDiff> inserts = rowStore.read(diff.getId(), "dbo.T_HASH", RowChangeType.INSERT, 0, 10);
        assertEquals(1, inserts.size());
        assertEquals("b", inserts.get(0).getOldRow().get("B"));
        assertTrue(inserts.get(0).getKeyColumns().isEmpty());

        List<RowDiff> deletes = rowStore.read(diff.getId(), "dbo.T_HASH", RowChangeType.DELETE, 0, 10);
        assertEquals(1, deletes.size());
        assertEquals("z", deletes.get(0).getNewRow().get("B"));
        assertFalse(deletes.get(0).isSelected());
    }

    @Test
    @DisplayName("只比对两库共有列：单侧独有列被忽略，行镜像只含共有列")
    void onlyCommonColumnsAreCompared() throws Exception {
        TableDef oldTable = table("T_COLS",
                List.of(col("PK", "int", false), col("ONLY_OLD", "varchar(10)", true),
                        col("B", "varchar(20)", true)),
                pkConstraint("T_COLS", "PK"));
        TableDef newTable = table("T_COLS",
                List.of(col("PK", "int", false), col("B", "varchar(20)", true),
                        col("ONLY_NEW", "varchar(10)", true)),
                pkConstraint("T_COLS", "PK"));
        stubTables(oldTable, newTable);

        // 两库游标都按「旧表列顺序中的共有列」[PK, B] 打开
        stubOpen("T_COLS", cursor(row("1", "b1")), cursor(row("1", "b2")));

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_COLS"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_COLS");
        assertNotNull(table);
        assertEquals(1L, table.getUpdated());

        List<RowDiff> updates = rowStore.read(diff.getId(), "dbo.T_COLS", RowChangeType.UPDATE, 0, 10);
        assertEquals(1, updates.size());
        RowDiff update = updates.get(0);
        assertEquals(1, update.getChanges().size());
        assertEquals("B", update.getChanges().get(0).getColumn());
        assertEquals(List.of("PK", "B"), new ArrayList<>(update.getOldRow().keySet()),
                "行镜像只能包含共有列且保持旧表列顺序");
        assertFalse(update.getOldRow().containsKey("ONLY_OLD"));
        assertFalse(update.getNewRow().containsKey("ONLY_NEW"));
    }

    @Test
    @DisplayName("长字段截断：单列值截断到 1000 标记 truncated，行镜像截断到 2000")
    void longValuesAreTruncated() throws Exception {
        TableDef oldTable = table("T_LONG",
                List.of(col("PK", "int", false), col("TXT", "varchar(max)", true)), pkConstraint("T_LONG", "PK"));
        TableDef newTable = table("T_LONG",
                List.of(col("PK", "int", false), col("TXT", "varchar(max)", true)), pkConstraint("T_LONG", "PK"));
        stubTables(oldTable, newTable);

        String oldValue = "X".repeat(3000);
        String newValue = "Y".repeat(3000);
        stubOpen("T_LONG", cursor(row("1", oldValue)), cursor(row("1", newValue)));

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_LONG"), ProgressSink.NOOP);
        List<RowDiff> updates = rowStore.read(diff.getId(), "dbo.T_LONG", RowChangeType.UPDATE, 0, 10);
        assertEquals(1, updates.size());
        ColumnValueChange change = updates.get(0).getChanges().get(0);
        assertTrue(change.isTruncated());
        assertEquals(1000, change.getOldValue().length());
        assertEquals(1000, change.getNewValue().length());
        assertEquals(2000, updates.get(0).getOldRow().get("TXT").length());
        assertEquals(2000, updates.get(0).getNewRow().get("TXT").length());
    }

    @Test
    @DisplayName("单表读取异常：记录 error 并继续比对其他表")
    void tableReadErrorIsRecordedAndOthersContinue() throws Exception {
        TableDef okOld = table("T_OK",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_OK", "PK"));
        TableDef okNew = table("T_OK",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_OK", "PK"));
        TableDef errOld = table("T_ERR",
                List.of(col("PK", "int", false)), pkConstraint("T_ERR", "PK"));
        TableDef errNew = table("T_ERR",
                List.of(col("PK", "int", false)), pkConstraint("T_ERR", "PK"));
        stubTables(okOld, okNew);
        stubTables(errOld, errNew);
        // stubTables 第二次调用会覆盖 listTables，这里显式让两库都列出两张表
        List<TableName> both = new ArrayList<>(List.of(
                new TableName("dbo", "T_OK", "TABLE"),
                new TableName("dbo", "T_ERR", "TABLE")));
        when(reader.listTables(oldConn)).thenReturn(new ArrayList<>(both));
        when(reader.listTables(newConn)).thenReturn(new ArrayList<>(both));
        when(reader.readTable(oldConn, "dbo", "T_ERR")).thenThrow(new SQLException("模拟读取失败"));

        stubOpen("T_OK", cursor(row("1", "a")), cursor(row("1", "b")));

        DataDiff diff = service.compare(oldProfile, newProfile,
                List.of("dbo.T_OK", "dbo.T_ERR"), ProgressSink.NOOP);

        assertEquals(2, diff.getTablesCompared());
        TableDataDiff ok = diff.table("dbo.T_OK");
        TableDataDiff err = diff.table("dbo.T_ERR");
        assertNotNull(ok);
        assertNotNull(err);
        assertEquals(1L, ok.getUpdated());
        assertNull(ok.getError());
        assertNotNull(err.getError());
        assertTrue(err.getError().contains("模拟读取失败"), "error 应包含原始异常信息: " + err.getError());
        assertEquals(0L, err.getInserted() + err.getUpdated() + err.getDeleted());
    }

    @Test
    @DisplayName("取消：checkCancelled 抛出 InterruptedException（不是 CancellationException）")
    void cancellationThrowsInterruptedException() throws Exception {
        TableDef oldTable = table("T_CANCEL",
                List.of(col("PK", "int", false)), pkConstraint("T_CANCEL", "PK"));
        TableDef newTable = table("T_CANCEL",
                List.of(col("PK", "int", false)), pkConstraint("T_CANCEL", "PK"));
        stubTables(oldTable, newTable);
        stubOpen("T_CANCEL", cursor(row("1")), cursor(row("1")));

        ProgressSink cancelled = new ProgressSink() {
            @Override
            public void progress(int current, int total, String message) {
                // 不关心进度输出
            }

            @Override
            public void log(String message) {
                // 不关心日志
            }

            @Override
            public boolean isCancelled() {
                return true;
            }

            @Override
            public void checkCancelled() {
                throw new java.util.concurrent.CancellationException("操作已被用户取消");
            }
        };

        InterruptedException error = assertThrows(InterruptedException.class,
                () -> service.compare(oldProfile, newProfile, List.of("dbo.T_CANCEL"), cancelled));
        assertEquals("数据比对已被取消", error.getMessage());
    }

    @Test
    @DisplayName("流式比对中途取消：行循环内 checkCancelled 立即抛 InterruptedException")
    void midTableCancellationThrowsInterruptedException() throws Exception {
        TableDef oldTable = table("T_CANCEL2",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)),
                pkConstraint("T_CANCEL2", "PK"));
        TableDef newTable = table("T_CANCEL2",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)),
                pkConstraint("T_CANCEL2", "PK"));
        stubTables(oldTable, newTable);
        stubOpen("T_CANCEL2", cursor(row("1", "a"), row("2", "b")), cursor(row("1", "a"), row("2", "b")));

        // 前两次 checkCancelled 放行（compare 入口 + 表循环入口），第三次（行循环内）取消
        AtomicInteger calls = new AtomicInteger();
        ProgressSink cancelOnThird = new ProgressSink() {
            @Override
            public void progress(int current, int total, String message) {
                // 不关心进度输出
            }

            @Override
            public void log(String message) {
                // 不关心日志
            }

            @Override
            public boolean isCancelled() {
                return calls.get() >= 2;
            }

            @Override
            public void checkCancelled() {
                if (calls.incrementAndGet() > 2) {
                    throw new java.util.concurrent.CancellationException("操作已被用户取消");
                }
            }
        };

        InterruptedException error = assertThrows(InterruptedException.class,
                () -> service.compare(oldProfile, newProfile, List.of("dbo.T_CANCEL2"), cancelOnThird));
        assertEquals("数据比对已被取消", error.getMessage());
        assertTrue(calls.get() >= 3, "取消应在行循环内被检查到");
    }

    @Test
    @DisplayName("空表：两侧都没有数据时计数全 0 且无落盘文件")
    void emptyTablesProduceNoDiffs() throws Exception {
        TableDef oldTable = table("T_EMPTY",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_EMPTY", "PK"));
        TableDef newTable = table("T_EMPTY",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_EMPTY", "PK"));
        stubTables(oldTable, newTable);
        stubOpen("T_EMPTY", cursor(), cursor());

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_EMPTY"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_EMPTY");
        assertNotNull(table);
        assertEquals(0L, table.getOldRowCount());
        assertEquals(0L, table.getNewRowCount());
        assertEquals(0L, table.totalDiffs());
        assertFalse(table.hasDiff());
        assertEquals(0L, rowStore.count(diff.getId(), "dbo.T_EMPTY", RowChangeType.INSERT));
        assertEquals(0L, rowStore.count(diff.getId(), "dbo.T_EMPTY", RowChangeType.UPDATE));
        assertEquals(0L, rowStore.count(diff.getId(), "dbo.T_EMPTY", RowChangeType.DELETE));
    }

    @Test
    @DisplayName("超过 dataDiffMaxRowsPerTable：置 truncated 并告警，停止继续读取该表")
    void rowCapTruncatesTable() throws Exception {
        TableDef oldTable = table("T_CAP",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_CAP", "PK"));
        TableDef newTable = table("T_CAP",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_CAP", "PK"));
        stubTables(oldTable, newTable);
        stubOpen("T_CAP",
                cursor(row("1", "a"), row("2", "b"), row("3", "c"), row("4", "d"), row("5", "e")),
                cursor(row("1", "a"), row("2", "b"), row("3", "c"), row("4", "d"), row("5", "e")));

        DbMergeProperties smallCap = new DbMergeProperties();
        smallCap.setDataDir(tempDir.toString());
        smallCap.setPreviewRowLimit(200);
        smallCap.setDataBatchSize(100);
        smallCap.setDataDiffMaxRowsPerTable(2L);
        DataDiffService capped = new DataDiffService(connectionFactory,
                new DialectReaderRegistry(List.of(reader)), tableDataReader, rowStore, smallCap);

        DataDiff diff = capped.compare(oldProfile, newProfile, List.of("dbo.T_CAP"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_CAP");
        assertNotNull(table);
        assertTrue(table.isTruncated(), "超过行数上限应置 truncated=true");
        assertEquals(2L, table.getOldRowCount());
        assertEquals(2L, table.getNewRowCount());
        assertEquals(1L, table.getUnchanged());
        assertEquals(0L, table.totalDiffs());
        assertTrue(diff.getWarnings().stream().anyMatch(w -> w.contains("超过最大行数限制")),
                "应产生截断告警: " + diff.getWarnings());
    }

    @Test
    @DisplayName("只存在于旧库的表：告警跳过，不参与比对也不抛异常")
    void oneSideTableIsSkippedWithWarning() throws Exception {
        when(reader.listTables(oldConn)).thenReturn(new ArrayList<>(
                List.of(new TableName("dbo", "T_ONLY_OLD", "TABLE"))));
        when(reader.listTables(newConn)).thenReturn(new ArrayList<>());

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_ONLY_OLD"), ProgressSink.NOOP);
        assertEquals(0, diff.getTablesCompared());
        assertTrue(diff.getTables().isEmpty());
        assertTrue(diff.getWarnings().stream().anyMatch(w -> w.contains("T_ONLY_OLD") && w.contains("旧库")),
                "应告警只存在于旧库: " + diff.getWarnings());
        assertFalse(diff.hasChanges());
    }

    @Test
    @DisplayName("两库都不存在的表：跳过并告警，不抛异常")
    void missingTableIsSkippedWithWarning() throws Exception {
        TableDef oldTable = table("T_EXIST",
                List.of(col("PK", "int", false)), pkConstraint("T_EXIST", "PK"));
        TableDef newTable = table("T_EXIST",
                List.of(col("PK", "int", false)), pkConstraint("T_EXIST", "PK"));
        stubTables(oldTable, newTable);
        stubOpen("T_EXIST", cursor(row("1")), cursor(row("1")));

        DataDiff diff = service.compare(oldProfile, newProfile,
                List.of("dbo.T_EXIST", "dbo.T_MISSING"), ProgressSink.NOOP);
        assertEquals(1, diff.getTablesCompared());
        assertNotNull(diff.table("dbo.T_EXIST"));
        assertNull(diff.table("dbo.T_MISSING"));
        assertTrue(diff.getWarnings().stream().anyMatch(w -> w.contains("T_MISSING") && w.contains("不存在")),
                "缺少不存在的表告警: " + diff.getWarnings());
    }

    @Test
    @DisplayName("业务唯一键配对：IDENTITY 主键重排但业务键相同 → 不产生任何差异")
    void businessKeyPairingIgnoresIdentityPrimaryKeyReordering() throws Exception {
        TableDef oldTable = tableWithIndexes("T_BIZ",
                List.of(col("ID", "int", false, true), col("CODE", "varchar(32)", false),
                        col("V", "varchar(20)", true)),
                List.of(primaryIndex("PK_T_BIZ", "ID"), uniqueIndex("UQ_T_BIZ_CODE", "CODE")));
        TableDef newTable = tableWithIndexes("T_BIZ",
                List.of(col("ID", "int", false, true), col("CODE", "varchar(32)", false),
                        col("V", "varchar(20)", true)),
                List.of(primaryIndex("PK_T_BIZ", "ID"), uniqueIndex("UQ_T_BIZ_CODE", "CODE")));
        stubTables(oldTable, newTable);
        stubOpen("T_BIZ",
                cursor(row("1", "A", "x"), row("2", "B", "y")),
                cursor(row("10", "A", "x"), row("20", "B", "y")));

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_BIZ"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_BIZ");
        assertNotNull(table);
        assertEquals(MatchKeyResolver.MODE_BUSINESS_KEY, table.getMatchMode());
        assertEquals("UQ_T_BIZ_CODE", table.getMatchIndexName());
        assertEquals(List.of("CODE"), table.getMatchColumns());
        assertEquals(List.of("CODE"), table.getKeyColumns(), "keyColumns 展示匹配键（业务键）");
        assertEquals(List.of("ID"), table.getPrimaryKeyColumns());
        assertTrue(table.isIdentityPk(), "ID 为 IDENTITY 主键");
        assertEquals("UNIQUE KEY", table.getKeySource());
        assertEquals(MatchKeyResolver.MODE_BUSINESS_KEY, diff.getMatchMode());
        assertEquals(0L, table.getInserted());
        assertEquals(0L, table.getUpdated(), "IDENTITY 主键重排不应误判为 UPDATE");
        assertEquals(0L, table.getDeleted());
        assertEquals(2L, table.getUnchanged());
        assertEquals(0, table.getPreviewRows().size());
        assertFalse(diff.hasChanges());
    }

    @Test
    @DisplayName("业务唯一键配对：UPDATE 只含差异列，targetKey 指向目标库当前主键")
    void businessKeyUpdateUsesTargetPrimaryKey() throws Exception {
        TableDef oldTable = tableWithIndexes("T_BIZ_UPD",
                List.of(col("ID", "int", false, true), col("CODE", "varchar(32)", false),
                        col("V", "varchar(20)", true)),
                List.of(primaryIndex("PK_T_BIZ_UPD", "ID"), uniqueIndex("UQ_T_BIZ_UPD_CODE", "CODE")));
        TableDef newTable = tableWithIndexes("T_BIZ_UPD",
                List.of(col("ID", "int", false, true), col("CODE", "varchar(32)", false),
                        col("V", "varchar(20)", true)),
                List.of(primaryIndex("PK_T_BIZ_UPD", "ID"), uniqueIndex("UQ_T_BIZ_UPD_CODE", "CODE")));
        stubTables(oldTable, newTable);
        stubOpen("T_BIZ_UPD",
                cursor(row("1", "A", "x")),
                cursor(row("10", "A", "z")));

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_BIZ_UPD"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_BIZ_UPD");
        assertNotNull(table);
        assertEquals(1L, table.getUpdated());
        assertEquals(List.of("ID"), table.getPrimaryKeyColumns());

        List<RowDiff> updates = rowStore.read(diff.getId(), "dbo.T_BIZ_UPD", RowChangeType.UPDATE, 0, 10);
        assertEquals(1, updates.size());
        RowDiff update = updates.get(0);
        assertEquals(List.of("CODE"), update.getKeyColumns());
        assertEquals(List.of("A"), update.getKeyValues());
        assertEquals(List.of("ID"), update.getTargetKeyColumns(), "UPDATE 用目标库主键定位");
        assertEquals(List.of("10"), update.getTargetKeyValues());
        assertEquals(1, update.getChanges().size(), "主键列不参与 UPDATE 值比较");
        assertEquals("V", update.getChanges().get(0).getColumn());
        assertEquals("z", update.getChanges().get(0).getOldValue());
        assertEquals("x", update.getChanges().get(0).getNewValue());
    }

    @Test
    @DisplayName("业务唯一键配对：IDENTITY 主键的 INSERT 不写 targetKey")
    void businessKeyInsertWithIdentityPrimaryKeyHasNoTargetKey() throws Exception {
        TableDef oldTable = tableWithIndexes("T_BIZ_INS",
                List.of(col("ID", "int", false, true), col("CODE", "varchar(32)", false),
                        col("V", "varchar(20)", true)),
                List.of(primaryIndex("PK_T_BIZ_INS", "ID"), uniqueIndex("UQ_T_BIZ_INS_CODE", "CODE")));
        TableDef newTable = tableWithIndexes("T_BIZ_INS",
                List.of(col("ID", "int", false, true), col("CODE", "varchar(32)", false),
                        col("V", "varchar(20)", true)),
                List.of(primaryIndex("PK_T_BIZ_INS", "ID"), uniqueIndex("UQ_T_BIZ_INS_CODE", "CODE")));
        stubTables(oldTable, newTable);
        stubOpen("T_BIZ_INS", cursor(row("3", "C", "v")), cursor());

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_BIZ_INS"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_BIZ_INS");
        assertNotNull(table);
        assertTrue(table.isIdentityPk());
        assertEquals(1L, table.getInserted());

        List<RowDiff> inserts = rowStore.read(diff.getId(), "dbo.T_BIZ_INS", RowChangeType.INSERT, 0, 10);
        assertEquals(1, inserts.size());
        assertTrue(inserts.get(0).getTargetKeyColumns().isEmpty(), "IDENTITY 主键由目标库生成");
        assertTrue(inserts.get(0).getTargetKeyValues().isEmpty());
        assertEquals("v", inserts.get(0).getOldRow().get("V"));
    }

    @Test
    @DisplayName("无合格业务唯一索引：回退主键，matchMode=PRIMARY_KEY")
    void fallsBackToPrimaryKeyMatchMode() throws Exception {
        TableDef oldTable = table("T_PK_ONLY",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_PK_ONLY", "PK"));
        TableDef newTable = table("T_PK_ONLY",
                List.of(col("PK", "int", false), col("V", "varchar(20)", true)), pkConstraint("T_PK_ONLY", "PK"));
        stubTables(oldTable, newTable);
        stubOpen("T_PK_ONLY", cursor(row("1", "a")), cursor(row("1", "a")));

        DataDiff diff = service.compare(oldProfile, newProfile, List.of("dbo.T_PK_ONLY"), ProgressSink.NOOP);
        TableDataDiff table = diff.table("dbo.T_PK_ONLY");
        assertNotNull(table);
        assertEquals(MatchKeyResolver.MODE_PRIMARY_KEY, table.getMatchMode());
        assertNull(table.getMatchIndexName());
        assertEquals(List.of("PK"), table.getMatchColumns());
        assertEquals(MatchKeyResolver.MODE_PRIMARY_KEY, diff.getMatchMode());
    }

    // ------------------------------------------------------------------ mock 辅助

    private static Profile profile(String name, String db, Role role) {
        return Profile.builder()
                .id("p-" + name)
                .name(name)
                .role(role)
                .dbType(DbType.SQLSERVER)
                .host("localhost")
                .port(1433)
                .database(db)
                .username("u")
                .passwordEnc("p")
                .readOnly(true)
                .jdbcUrl("jdbc:sqlserver://localhost:1433;databaseName=" + db)
                .createdAt(Instant.now())
                .build();
    }

    private static TableDef table(String name, List<ColumnDef> columns, ConstraintDef... constraints) {
        return TableDef.builder()
                .schema("dbo")
                .name(name)
                .tableType("TABLE")
                .columns(new ArrayList<>(columns))
                .indexes(new ArrayList<>())
                .constraints(new ArrayList<>(List.of(constraints)))
                .build();
    }

    private static ColumnDef col(String name, String rawType, boolean nullable) {
        return ColumnDef.builder()
                .name(name)
                .dataType(rawType.startsWith("varchar") ? "VARCHAR" : "INTEGER")
                .rawType(rawType)
                .nullable(nullable)
                .build();
    }

    private static ColumnDef col(String name, String rawType, boolean nullable, boolean identity) {
        return ColumnDef.builder()
                .name(name)
                .dataType(rawType.startsWith("varchar") ? "VARCHAR" : "INTEGER")
                .rawType(rawType)
                .nullable(nullable)
                .identity(identity)
                .build();
    }

    private static TableDef tableWithIndexes(String name, List<ColumnDef> columns, List<IndexDef> indexes,
                                             ConstraintDef... constraints) {
        TableDef table = table(name, columns, constraints);
        table.setIndexes(new ArrayList<>(indexes));
        return table;
    }

    private static IndexDef primaryIndex(String name, String... columns) {
        List<IndexColumn> indexColumns = new ArrayList<>();
        for (String column : columns) {
            indexColumns.add(IndexColumn.builder().name(column).build());
        }
        return IndexDef.builder().name(name).primary(true).unique(true).columns(indexColumns).build();
    }

    private static IndexDef uniqueIndex(String name, String... columns) {
        List<IndexColumn> indexColumns = new ArrayList<>();
        for (String column : columns) {
            indexColumns.add(IndexColumn.builder().name(column).build());
        }
        return IndexDef.builder().name(name).unique(true).columns(indexColumns).build();
    }

    private static ConstraintDef pkConstraint(String table, String name) {
        return ConstraintDef.builder()
                .name("PK_" + name + "_" + table)
                .type(ConstraintType.PRIMARY_KEY)
                .columns(new ArrayList<>(List.of("PK")))
                .build();
    }

    /** 两库都只包含同一张表（结构相同）。 */
    private void stubTables(TableDef oldTable, TableDef newTable) throws SQLException {
        TableName name = new TableName("dbo", oldTable.getName(), "TABLE");
        when(reader.listTables(oldConn)).thenReturn(new ArrayList<>(List.of(name)));
        when(reader.listTables(newConn)).thenReturn(new ArrayList<>(List.of(name)));
        when(reader.readTable(oldConn, "dbo", oldTable.getName())).thenReturn(oldTable);
        when(reader.readTable(newConn, "dbo", newTable.getName())).thenReturn(newTable);
    }

    private void stubOpen(String table, RowCursor oldCursor, RowCursor newCursor) throws SQLException {
        // 有键表：带 orderExpressions 的重载（SQL Server 会追加 COLLATE 表达式）
        when(tableDataReader.open(any(Connection.class), any(DbType.class), eq("dbo"), eq(table),
                anyList(), anyList(), anyList(), anyInt())).thenReturn(oldCursor, newCursor);
        // 无键表 / 跨方言：退化为普通排序的重载
        when(tableDataReader.open(any(Connection.class), any(DbType.class), eq("dbo"), eq(table),
                anyList(), anyList(), anyInt())).thenReturn(oldCursor, newCursor);
    }

    private static String[] row(String... values) {
        return values;
    }

    /** 用 next()/values() 的 Answer 模拟游标：先 next 后 values，行数由参数决定。 */
    private static RowCursor cursor(String[]... rows) {
        RowCursor cursor = mock(RowCursor.class);
        AtomicInteger index = new AtomicInteger(-1);
        try {
            when(cursor.next()).thenAnswer(invocation -> index.incrementAndGet() < rows.length);
            when(cursor.values()).thenAnswer(invocation -> {
                int current = index.get();
                if (current < 0 || current >= rows.length) {
                    fail("values() 在 next() 返回 false 之后被调用");
                }
                return rows[current];
            });
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        return cursor;
    }
}
