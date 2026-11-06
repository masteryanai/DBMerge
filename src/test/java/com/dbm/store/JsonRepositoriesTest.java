package com.dbm.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.ChangeType;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DiffSummary;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.TableDiff;

/**
 * 结构 / 数据比对结果 JSON 持久化仓库的单元测试：保存、读取、必填查找、
 * 列表按创建时间倒序、非法或未知 id 的异常行为。
 */
class JsonRepositoriesTest {

    @TempDir
    Path tempDir;

    private JsonStore store;
    private JsonSchemaDiffRepository schemaRepository;
    private JsonDataDiffRepository dataRepository;

    @BeforeEach
    void setUp() {
        DbMergeProperties properties = new DbMergeProperties();
        properties.setDataDir(tempDir.toString());
        store = new JsonStore(properties);
        schemaRepository = new JsonSchemaDiffRepository(store);
        dataRepository = new JsonDataDiffRepository(store);
    }

    @Test
    @DisplayName("结构比对结果：save / find / findRequired / 落盘路径")
    void schemaDiffRoundTrip() {
        SchemaDiff diff = schemaDiff("sd0000000000000001", Instant.parse("2026-01-01T00:00:00Z"));
        schemaRepository.save(diff);

        assertTrue(store.exists("diffs/sd0000000000000001.json"));
        SchemaDiff found = schemaRepository.findRequired("sd0000000000000001");
        assertEquals(diff.getId(), found.getId());
        assertEquals(diff.getCreatedAt(), found.getCreatedAt());
        assertEquals(1, found.getTables().size());
        assertEquals("dbo.T", found.getTables().get(0).key());
        assertEquals(3, found.getSummary().getTablesCompared());
        assertEquals(1, found.getSummary().getColumnsAdded());

        assertTrue(schemaRepository.find("sd00000000000000ff").isEmpty());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> schemaRepository.findRequired("sd00000000000000ff"));
        assertEquals("比对结果不存在: sd00000000000000ff", e.getMessage());
    }

    @Test
    @DisplayName("结构比对结果 list：按 createdAt 倒序")
    void schemaDiffListOrder() {
        schemaRepository.save(schemaDiff("sd0000000000000001", Instant.parse("2026-01-01T00:00:00Z")));
        schemaRepository.save(schemaDiff("sd0000000000000003", Instant.parse("2026-01-03T00:00:00Z")));
        schemaRepository.save(schemaDiff("sd0000000000000002", Instant.parse("2026-01-02T00:00:00Z")));

        List<SchemaDiff> list = schemaRepository.list();
        assertEquals(3, list.size());
        assertEquals(List.of("sd0000000000000003", "sd0000000000000002", "sd0000000000000001"),
                list.stream().map(SchemaDiff::getId).toList());
    }

    @Test
    @DisplayName("数据比对结果：save / find / findRequired / 落盘路径")
    void dataDiffRoundTrip() {
        DataDiff diff = dataDiff("dd0000000000000001", Instant.parse("2026-01-01T00:00:00Z"));
        dataRepository.save(diff);

        assertTrue(store.exists("datadiffs/dd0000000000000001/diff.json"));
        DataDiff found = dataRepository.findRequired("dd0000000000000001");
        assertEquals(diff.getId(), found.getId());
        assertEquals(diff.getStorageDir(), found.getStorageDir());
        assertEquals(101L, found.getTotalInserted());
        assertEquals(2L, found.getTotalUpdated());
        assertEquals(1, found.getTables().size());
        assertEquals(104L, found.getTables().get(0).totalDiffs());

        assertTrue(dataRepository.find("dd00000000000000ff").isEmpty());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> dataRepository.findRequired("dd00000000000000ff"));
        assertEquals("比对结果不存在: dd00000000000000ff", e.getMessage());
    }

    @Test
    @DisplayName("数据比对结果 list：按 createdAt 倒序，忽略缺少 diff.json 的目录")
    void dataDiffListOrder() throws Exception {
        dataRepository.save(dataDiff("dd0000000000000001", Instant.parse("2026-01-01T00:00:00Z")));
        dataRepository.save(dataDiff("dd0000000000000002", Instant.parse("2026-01-02T00:00:00Z")));
        dataRepository.save(dataDiff("dd0000000000000003", Instant.parse("2026-01-03T00:00:00Z")));
        // 无 diff.json 的残留目录不应导致 list 失败
        Files.createDirectories(tempDir.resolve("datadiffs/dd00000000000000aa"));

        List<DataDiff> list = dataRepository.list();
        assertEquals(3, list.size());
        assertEquals(List.of("dd0000000000000003", "dd0000000000000002", "dd0000000000000001"),
                list.stream().map(DataDiff::getId).toList());
    }

    @Test
    @DisplayName("非法 id / 空对象：拒绝保存和查找")
    void invalidArguments() {
        assertThrows(IllegalArgumentException.class, () -> schemaRepository.save(null));
        assertThrows(IllegalArgumentException.class, () -> dataRepository.save(null));
        assertThrows(IllegalArgumentException.class,
                () -> schemaRepository.save(schemaDiff("bad/id", Instant.now())));
        assertThrows(IllegalArgumentException.class,
                () -> dataRepository.save(dataDiff("../escape", Instant.now())));
        assertFalse(schemaRepository.find(null).isPresent());
        assertFalse(dataRepository.find("").isPresent());
    }

    // ------------------------------------------------------------------ 假数据

    private static SchemaDiff schemaDiff(String id, Instant createdAt) {
        TableDiff table = TableDiff.builder()
                .schema("dbo").name("T").tableType("TABLE")
                .change(ChangeType.MODIFIED)
                .columns(new ArrayList<>())
                .indexes(new ArrayList<>())
                .constraints(new ArrayList<>())
                .tableChanges(new ArrayList<>())
                .build();
        DiffSummary summary = DiffSummary.builder()
                .tablesCompared(3).tablesAdded(1).tablesModified(1).tablesUnchanged(1)
                .columnsAdded(1).build();
        return SchemaDiff.builder()
                .id(id).createdAt(createdAt).durationMs(12L)
                .oldProfileId("p-old").oldProfileName("旧库")
                .newProfileId("p-new").newProfileName("新库")
                .summary(summary)
                .tables(new ArrayList<>(List.of(table)))
                .warnings(new ArrayList<>(List.of("测试警告")))
                .build();
    }

    private static DataDiff dataDiff(String id, Instant createdAt) {
        TableDataDiff table = TableDataDiff.builder()
                .schema("dbo").name("T").tableType("TABLE")
                .keyColumns(new ArrayList<>(List.of("PK")))
                .keySource("PRIMARY KEY").hasKey(true)
                .inserted(101L).updated(2L).deleted(1L).unchanged(50L)
                .oldRowCount(153L).newRowCount(53L)
                .previewRows(new ArrayList<>())
                .build();
        return DataDiff.builder()
                .id(id).createdAt(createdAt).durationMs(34L)
                .oldProfileId("p-old").oldProfileName("旧库")
                .newProfileId("p-new").newProfileName("新库")
                .tablesCompared(1).tablesWithDiff(1)
                .totalInserted(101L).totalUpdated(2L).totalDeleted(1L)
                .tables(new ArrayList<>(List.of(table)))
                .warnings(new ArrayList<>())
                .storageDir("C:/data/datadiffs/" + id)
                .build();
    }
}
