package com.dbm.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 唯一键预检响应的统一映射：两种契约必须各自稳定。
 *
 * <p>数据比对页需要 columns / skippedTables / conflictTables；
 * 合并引导只需要最小字段集合，不能因为重构多出字段。</p>
 */
class UniqueKeyPrecheckResponseTest {

    private static UniqueKeyPrecheckService.Report report() {
        UniqueKeyPrecheckService.Conflict first =
                new UniqueKeyPrecheckService.Conflict("dbo.T_ONE", "UC_T_ONE", List.of("A", "B"), "k1", 3);
        UniqueKeyPrecheckService.Conflict second =
                new UniqueKeyPrecheckService.Conflict("dbo.T_TWO", "UC_T_TWO", List.of("C"), "k2", 5);
        return new UniqueKeyPrecheckService.Report(2, 2, List.of("dbo.SKIPPED"),
                List.of(first, second), true);
    }

    @Test
    void includesDetailFieldsForDataPageContract() {
        Map<String, Object> map = UniqueKeyPrecheckResponse.toMap(report(), true);

        assertEquals(Boolean.TRUE, map.get("ok"));
        assertEquals(2, map.get("candidateTables"));
        assertEquals(2, map.get("checkedTables"));
        assertEquals(8L, map.get("conflictRows"));
        assertEquals(Boolean.TRUE, map.get("truncated"));
        assertEquals(2, map.get("conflictTables"));
        assertEquals(List.of("dbo.SKIPPED"), map.get("skippedTables"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> conflicts = (List<Map<String, Object>>) map.get("conflicts");
        assertNotNull(conflicts);
        assertEquals(2, conflicts.size());
        assertEquals(List.of("A", "B"), conflicts.get(0).get("columns"));
        assertEquals("k1", conflicts.get(0).get("sampleKey"));
        assertTrue(conflicts.get(0).containsKey("columns"));
    }

    @Test
    void omitsDetailFieldsForGuideContract() {
        Map<String, Object> map = UniqueKeyPrecheckResponse.toMap(report(), false);

        assertEquals(Boolean.TRUE, map.get("ok"));
        assertEquals(2, map.get("candidateTables"));
        assertEquals(2, map.get("checkedTables"));
        assertEquals(8L, map.get("conflictRows"));
        assertEquals(Boolean.TRUE, map.get("truncated"));
        assertFalse(map.containsKey("skippedTables"));
        assertFalse(map.containsKey("conflictTables"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> conflicts = (List<Map<String, Object>>) map.get("conflicts");
        assertNotNull(conflicts);
        assertEquals(2, conflicts.size());
        assertFalse(conflicts.get(0).containsKey("columns"));
        assertEquals("dbo.T_ONE", conflicts.get(0).get("table"));
        assertEquals("UC_T_ONE", conflicts.get(0).get("indexName"));
        assertEquals("k1", conflicts.get(0).get("sampleKey"));
        assertEquals(3L, conflicts.get(0).get("conflictRows"));
    }
}
