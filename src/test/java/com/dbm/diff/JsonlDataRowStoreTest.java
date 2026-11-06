package com.dbm.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.store.JsonStore;

/**
 * {@link JsonlDataRowStore} 的单元测试：JSONL 追加、计数、分页读取、
 * 取消持久化（finish 后仍可读）、文件名安全化以及空 / 未知结果处理。
 */
class JsonlDataRowStoreTest {

    @TempDir
    Path tempDir;

    private JsonlDataRowStore store;

    @BeforeEach
    void setUp() {
        DbMergeProperties properties = new DbMergeProperties();
        properties.setDataDir(tempDir.toString());
        store = new JsonlDataRowStore(new JsonStore(properties));
    }

    /**
     * 每个用例结束后释放所有文件句柄：Windows 上仍被打开的 jsonl 文件无法被
     * JUnit 的 {@code @TempDir} 清理删除。
     */
    @AfterEach
    void tearDown() {
        for (String id : List.of("dd0000000000000001", "dd0000000000000002",
                "dd0000000000000003", "dd0000000000000005")) {
            try {
                store.finish(id);
            } catch (RuntimeException ignored) {
                // finish 是尽力而为的清理，测试收尾不再抛出
            }
        }
    }

    @Test
    @DisplayName("append / count / read：只落盘差异行，UNCHANGED 不落盘")
    void appendCountRead() {
        String id = "dd0000000000000001";
        String tableKey = "dbo.SCC_TASK";
        // 结果目录还不存在时 count 返回 -1（未知）
        assertEquals(-1, store.count(id, tableKey, RowChangeType.INSERT));

        String storageDir = store.begin(id);
        assertNotNull(storageDir);
        assertTrue(Files.isDirectory(Path.of(storageDir)), "begin 应创建结果目录");
        // 目录已存在但没有该类型文件时 count 返回 0
        assertEquals(0, store.count(id, tableKey, RowChangeType.INSERT));

        for (int i = 1; i <= 3; i++) {
            store.append(id, tableKey, insertRow(i));
        }
        store.append(id, tableKey, updateRow(4));
        store.append(id, tableKey, updateRow(5));
        store.append(id, tableKey, unchangedRow(6));

        assertEquals(3, store.count(id, tableKey, RowChangeType.INSERT));
        assertEquals(2, store.count(id, tableKey, RowChangeType.UPDATE));
        assertEquals(0, store.count(id, tableKey, RowChangeType.DELETE));
        assertEquals(0, store.count(id, tableKey, RowChangeType.UNCHANGED));

        List<RowDiff> all = store.read(id, tableKey, RowChangeType.INSERT, 0, 100);
        assertEquals(3, all.size());
        RowDiff first = all.get(0);
        assertEquals(RowChangeType.INSERT, first.getChange());
        assertEquals(List.of("PK"), first.getKeyColumns());
        assertEquals(List.of("1"), first.getKeyValues());
        assertEquals("v1", first.getOldRow().get("V"));
        assertTrue(first.getNewRow().isEmpty());

        // UPDATE 的方向约定：oldValue=新库当前值，newValue=旧库期望值
        RowDiff update = store.read(id, tableKey, RowChangeType.UPDATE, 0, 1).get(0);
        assertEquals("当前值4", update.getChanges().get(0).getOldValue());
        assertEquals("期望值4", update.getChanges().get(0).getNewValue());

        // 分页：偏移 + 限制
        assertEquals(List.of("1", "2"), store.read(id, tableKey, RowChangeType.INSERT, 0, 2).stream()
                .map(r -> r.getKeyValues().get(0)).toList());
        assertEquals(List.of("3"), store.read(id, tableKey, RowChangeType.INSERT, 2, 2).stream()
                .map(r -> r.getKeyValues().get(0)).toList());
        assertTrue(store.read(id, tableKey, RowChangeType.INSERT, 3, 5).isEmpty());
        assertTrue(store.read(id, tableKey, RowChangeType.INSERT, 99, 5).isEmpty());
        assertTrue(store.read(id, tableKey, RowChangeType.DELETE, 0, 10).isEmpty());
    }

    @Test
    @DisplayName("finish 后仍可读取与计数，且可继续 append")
    void finishAndReopen() {
        String id = "dd0000000000000002";
        String tableKey = "dbo.T";
        store.begin(id);
        store.append(id, tableKey, insertRow(1));
        store.append(id, tableKey, insertRow(2));
        store.finish(id);

        assertEquals(2, store.count(id, tableKey, RowChangeType.INSERT));
        assertEquals(2, store.read(id, tableKey, RowChangeType.INSERT, 0, 10).size());

        // 追加式日志：finish 后再次 append 应继续追加
        store.append(id, tableKey, insertRow(3));
        assertEquals(3, store.count(id, tableKey, RowChangeType.INSERT));
        assertEquals(3, store.read(id, tableKey, RowChangeType.INSERT, 0, 10).size());
        store.finish(id);
    }

    @Test
    @DisplayName("文件名：safeTableKey 小写、非字母数字转下划线、每种变更一个文件")
    void fileNaming() throws Exception {
        String id = "dd0000000000000003";
        String tableKey = "dbo.SCC TASK-2";
        store.begin(id);
        store.append(id, tableKey, insertRow(1));
        store.append(id, tableKey, deleteRow(2));
        store.finish(id);

        Path dir = tempDir.resolve("datadiffs").resolve(id);
        try (Stream<Path> files = Files.list(dir)) {
            List<String> names = files.map(p -> p.getFileName().toString()).sorted().toList();
            assertEquals(List.of(
                    "rows-dbo_scc_task_2-DELETE.jsonl",
                    "rows-dbo_scc_task_2-INSERT.jsonl"), names);
        }
        String content = Files.readString(dir.resolve("rows-dbo_scc_task_2-DELETE.jsonl"),
                StandardCharsets.UTF_8);
        assertTrue(content.contains("\"change\":\"DELETE\""), "JSON 行应为单行紧凑格式: " + content);
        assertEquals(1, content.lines().filter(l -> !l.isBlank()).count());
    }

    @Test
    @DisplayName("未知 / 非法 id 与空参数")
    void unknownAndInvalidId() {
        assertEquals(-1, store.count("dd00000000000000ff", "dbo.T", RowChangeType.INSERT));
        assertTrue(store.read("dd00000000000000ff", "dbo.T", RowChangeType.INSERT, 0, 10).isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> store.begin("bad/id"));
        assertThrows(IllegalArgumentException.class,
                () -> store.append(null, "dbo.T", insertRow(1)));
        assertThrows(IllegalArgumentException.class,
                () -> store.append("dd0000000000000004", "dbo.T", null));
    }

    @Test
    @DisplayName("JSONL 行可完整往返 RowDiff 字段")
    void roundTripAllFields() {
        String id = "dd0000000000000005";
        String tableKey = "dbo.T";
        store.begin(id);
        RowDiff row = RowDiff.builder()
                .change(RowChangeType.UPDATE)
                .keyColumns(new java.util.ArrayList<>(List.of("PK", "K2")))
                .keyValues(new java.util.ArrayList<>(List.of("1", "a")))
                .changes(new java.util.ArrayList<>(List.of(
                        ColumnValueChange.builder().column("V").oldValue("新库").newValue("旧库")
                                .truncated(true).build())))
                .oldRow(new LinkedHashMap<>(Map.of("PK", "1", "V", "旧库")))
                .newRow(new LinkedHashMap<>(Map.of("PK", "1", "V", "新库")))
                .selected(false)
                .build();
        store.append(id, tableKey, row);
        store.finish(id);

        RowDiff read = store.read(id, tableKey, RowChangeType.UPDATE, 0, 1).get(0);
        assertEquals(RowChangeType.UPDATE, read.getChange());
        assertEquals(List.of("PK", "K2"), read.getKeyColumns());
        assertEquals(List.of("1", "a"), read.getKeyValues());
        assertEquals(1, read.getChanges().size());
        assertEquals("V", read.getChanges().get(0).getColumn());
        assertEquals("新库", read.getChanges().get(0).getOldValue());
        assertEquals("旧库", read.getChanges().get(0).getNewValue());
        assertTrue(read.getChanges().get(0).isTruncated());
        assertEquals("旧库", read.getOldRow().get("V"));
        assertEquals("新库", read.getNewRow().get("V"));
        assertFalse(read.isSelected());
    }

    // ------------------------------------------------------------------ 行构造辅助

    private static RowDiff insertRow(int pk) {
        Map<String, String> oldRow = new LinkedHashMap<>();
        oldRow.put("PK", String.valueOf(pk));
        oldRow.put("V", "v" + pk);
        return RowDiff.builder()
                .change(RowChangeType.INSERT)
                .keyColumns(new java.util.ArrayList<>(List.of("PK")))
                .keyValues(new java.util.ArrayList<>(List.of(String.valueOf(pk))))
                .changes(new java.util.ArrayList<>())
                .oldRow(new LinkedHashMap<>(oldRow))
                .newRow(new LinkedHashMap<>())
                .selected(true)
                .build();
    }

    private static RowDiff updateRow(int pk) {
        Map<String, String> oldRow = new LinkedHashMap<>();
        oldRow.put("PK", String.valueOf(pk));
        oldRow.put("V", "期望值" + pk);
        Map<String, String> newRow = new LinkedHashMap<>();
        newRow.put("PK", String.valueOf(pk));
        newRow.put("V", "当前值" + pk);
        return RowDiff.builder()
                .change(RowChangeType.UPDATE)
                .keyColumns(new java.util.ArrayList<>(List.of("PK")))
                .keyValues(new java.util.ArrayList<>(List.of(String.valueOf(pk))))
                .changes(new java.util.ArrayList<>(List.of(
                        ColumnValueChange.builder().column("V")
                                .oldValue("当前值" + pk).newValue("期望值" + pk).truncated(false).build())))
                .oldRow(new LinkedHashMap<>(oldRow))
                .newRow(new LinkedHashMap<>(newRow))
                .selected(true)
                .build();
    }

    private static RowDiff unchangedRow(int pk) {
        return RowDiff.builder()
                .change(RowChangeType.UNCHANGED)
                .keyColumns(new java.util.ArrayList<>(List.of("PK")))
                .keyValues(new java.util.ArrayList<>(List.of(String.valueOf(pk))))
                .changes(new java.util.ArrayList<>())
                .oldRow(new LinkedHashMap<>())
                .newRow(new LinkedHashMap<>())
                .build();
    }

    private static RowDiff deleteRow(int pk) {
        Map<String, String> newRow = new LinkedHashMap<>();
        newRow.put("PK", String.valueOf(pk));
        return RowDiff.builder()
                .change(RowChangeType.DELETE)
                .keyColumns(new java.util.ArrayList<>(List.of("PK")))
                .keyValues(new java.util.ArrayList<>(List.of(String.valueOf(pk))))
                .changes(new java.util.ArrayList<>())
                .oldRow(new LinkedHashMap<>())
                .newRow(new LinkedHashMap<>(newRow))
                .selected(false)
                .build();
    }
}
