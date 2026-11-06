package com.dbm.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DiffSummary;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.safety.AuditService;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.JsonDataDiffRepository;
import com.dbm.store.JsonSchemaDiffRepository;
import com.dbm.store.JsonStore;
import com.dbm.store.MergeBatchRepository;
import com.dbm.store.MergeGuideRepository;
import com.dbm.store.MergeRunRepository;
import com.dbm.store.SchemaDiffRepository;

/**
 * 数据清理服务的单元测试：分类统计、按条目删除、清空分类、脚本索引重写与参数校验。
 */
class DataCleanupServiceTest {

    @TempDir
    Path tempDir;

    private JsonStore store;
    private SchemaDiffRepository schemaDiffs;
    private DataDiffRepository dataDiffs;
    private ScriptLibrary scripts;
    private DataCleanupService service;

    @BeforeEach
    void setUp() throws Exception {
        DbMergeProperties properties = new DbMergeProperties();
        properties.setDataDir(tempDir.toString());
        Files.createDirectories(tempDir.resolve("audit"));
        store = new JsonStore(properties);
        schemaDiffs = new JsonSchemaDiffRepository(store);
        dataDiffs = new JsonDataDiffRepository(store);
        scripts = new ScriptLibrary(store);
        service = new DataCleanupService(
                store,
                schemaDiffs,
                dataDiffs,
                new MergeRunRepository(store),
                new MergeBatchRepository(store),
                new MergeGuideRepository(store),
                scripts,
                new JobManager(store),
                new AuditService(properties));
    }

    @Test
    @DisplayName("汇总按分类统计数量与占用，可清理空间不含审计日志")
    void summaryCountsCategories() {
        saveSchemaDiff("sd0000000001");
        saveSchemaDiff("sd0000000002");
        saveDataDiff("dd0000000001");
        scripts.save(script("sc0000000001"));

        Map<String, Object> summary = service.summary();
        assertNotNull(summary.get("dataDir"));
        assertTrue(num(summary.get("totalBytes")) > 0);
        assertTrue(num(summary.get("reclaimableBytes")) > 0);

        Map<String, Object> schema = category(summary, "schemaDiffs");
        assertEquals(2, num(schema.get("count")));

        Map<String, Object> data = category(summary, "dataDiffs");
        assertEquals(1, num(data.get("count")));

        Map<String, Object> script = category(summary, "scripts");
        assertEquals(1, num(script.get("count")));

        Map<String, Object> audit = category(summary, "audit");
        assertTrue((Boolean) audit.get("protected"));
    }

    @Test
    @DisplayName("按条目删除结构/数据比对结果，删除后统计归零")
    void deleteSelectedEntries() throws Exception {
        saveSchemaDiff("sd0000000011");
        saveDataDiff("dd0000000011");

        Map<String, Object> r1 = service.delete("schemaDiffs", List.of("sd0000000011"), false);
        assertEquals(1, num(r1.get("deleted")));
        assertTrue(num(r1.get("freedBytes")) > 0);
        assertTrue(schemaDiffs.find("sd0000000011").isEmpty());

        Map<String, Object> r2 = service.delete("dataDiffs", List.of("dd0000000011"), false);
        assertEquals(1, num(r2.get("deleted")));
        assertTrue(dataDiffs.find("dd0000000011").isEmpty());
        assertTrue(Files.notExists(store.path("datadiffs/dd0000000011")));

        assertEquals(0, num(category(service.summary(), "schemaDiffs").get("count")));
        assertEquals(0, num(category(service.summary(), "dataDiffs").get("count")));
    }

    @Test
    @DisplayName("删除脚本时同步重写索引，列表不再返回已删项")
    void deleteScriptRewritesIndex() {
        scripts.save(script("sc0000000021"));
        scripts.save(script("sc0000000022"));
        assertEquals(2, scripts.list().size());

        Map<String, Object> result = service.delete("scripts", List.of("sc0000000021"), false);
        assertEquals(1, num(result.get("deleted")));

        List<Map<String, Object>> latest = scripts.list();
        assertEquals(1, latest.size());
        assertEquals("sc0000000022", String.valueOf(latest.get(0).get("id")));
    }

    @Test
    @DisplayName("清空分类与一键清理可用；非法分类与非法 id 被拒绝/忽略")
    void clearCategoryAndGuards() {
        saveSchemaDiff("sd0000000031");
        saveSchemaDiff("sd0000000032");

        Map<String, Object> cleared = service.delete("schemaDiffs", List.of(), true);
        assertEquals(2, num(cleared.get("deleted")));
        assertEquals(0, num(category(service.summary(), "schemaDiffs").get("count")));

        // 非法 id 被过滤掉，不抛异常
        Map<String, Object> ignored = service.delete("schemaDiffs", List.of("../evil"), false);
        assertEquals(0, num(ignored.get("deleted")));

        // 未知分类直接报错
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.delete("profiles", List.of(), true));
        assertNotNull(ex.getMessage());

        // purge 清理所有可清理分类
        saveSchemaDiff("sd0000000033");
        saveDataDiff("dd0000000033");
        scripts.save(script("sc0000000033"));
        Map<String, Object> purged = service.purge(false);
        assertTrue(num(purged.get("deleted")) >= 3);
        assertEquals(0, num(category(service.summary(), "schemaDiffs").get("count")));
        assertEquals(0, num(category(service.summary(), "dataDiffs").get("count")));
        assertEquals(0, num(category(service.summary(), "scripts").get("count")));
    }

    // ------------------------------------------------------------- helpers

    private void saveSchemaDiff(String id) {
        schemaDiffs.save(SchemaDiff.builder()
                .id(id)
                .createdAt(Instant.now())
                .durationMs(1200)
                .oldProfileName("scc_2（基准）")
                .newProfileName("scc_merge_test（副本）")
                .summary(DiffSummary.builder().tablesCompared(100).tablesModified(2).build())
                .build());
    }

    private void saveDataDiff(String id) {
        dataDiffs.save(DataDiff.builder()
                .id(id)
                .createdAt(Instant.now())
                .oldProfileName("scc_2（基准）")
                .newProfileName("scc_merge_test（副本）")
                .tablesCompared(10)
                .tablesWithDiff(2)
                .tables(new java.util.ArrayList<>())
                .build());
    }

    private SqlScript script(String id) {
        return SqlScript.builder()
                .id(id)
                .kind(SqlScript.Kind.SCHEMA)
                .dialect(SqlScript.Dialect.SQLSERVER)
                .title("测试脚本 " + id)
                .targetDatabase("scc_merge_test")
                .statements(List.of(SqlStatement.builder()
                        .kind(SqlStatement.Kind.ALTER)
                        .risk(SqlStatement.Risk.LOW)
                        .description("测试语句")
                        .sql("SELECT 1")
                        .build()))
                .build();
    }

    private static Map<String, Object> category(Map<String, Object> summary, String key) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> categories = (List<Map<String, Object>>) summary.get("categories");
        for (Map<String, Object> category : categories) {
            if (key.equals(category.get("key"))) {
                return category;
            }
        }
        throw new IllegalStateException("缺少分类: " + key);
    }

    private static long num(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
