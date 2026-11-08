package com.dbm.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.dbm.domain.ConflictDecision;

/**
 * 预检结果按人工裁决扣减的单元测试（issue #14）。
 *
 * <p>已裁决的冲突不应再被当成「未处理冲突」列进执行前弹窗，但弹窗需要拿到
 * 已裁决组数/行数与剩余冲突，才能区分「将按裁决执行」和「仍有未裁决冲突」。</p>
 */
class UniqueKeyPrecheckResponseDecisionTest {

    private static UniqueKeyPrecheckService.Conflict conflict(String table, String index, long rows,
                                                              List<String> sampleKeys) {
        return new UniqueKeyPrecheckService.Conflict(table, index, List.of("K1", "K2"),
                sampleKeys.isEmpty() ? null : sampleKeys.get(0), rows, sampleKeys, null);
    }

    private static ConflictDecision decision(String table, String index, String keyValue, String mode) {
        return ConflictDecision.builder()
                .table(table)
                .indexName(index)
                .columns(List.of("K1", "K2"))
                .keyValue(keyValue)
                .mode(mode)
                .build();
    }

    private static UniqueKeyPrecheckService.Report report(UniqueKeyPrecheckService.Conflict... conflicts) {
        return new UniqueKeyPrecheckService.Report(2, 2, List.of(), List.of(conflicts), false);
    }

    @Test
    void batchDecisionCoversGroupAndKeyDecisionsCountTowardRemaining() {
        UniqueKeyPrecheckService.Report report = report(
                conflict("dbo.T", "UK_T", 236, List.of("A", "B")),
                conflict("dbo.G", "IDX_G", 18, List.of("X", "Y")));
        List<ConflictDecision> decisions = List.of(
                decision("dbo.T", "UK_T", ConflictDecision.KEY_ANY, ConflictDecision.MODE_UPDATE_BY_UK),
                decision("dbo.G", "IDX_G", "X", ConflictDecision.MODE_REMAP_PK),
                decision("dbo.G", "IDX_G", "Y", ConflictDecision.MODE_REMAP_PK),
                // 干扰项：不同索引的同名键值不应被计入
                decision("dbo.G", "IDX_OTHER", "X", ConflictDecision.MODE_REMAP_PK));

        UniqueKeyPrecheckResponse.Adjusted adjusted = UniqueKeyPrecheckResponse.applyDecisions(report, decisions);

        assertEquals(236 + 18, adjusted.totalRows());
        assertEquals(2, adjusted.totalGroups());
        // 第一组被整组裁决覆盖；第二组只裁决了 2 个样例键值，仍有 16 行未覆盖，因此不算整组已裁决。
        assertEquals(1, adjusted.decidedGroups());
        assertEquals(236 + 2, adjusted.decidedRows());
        assertEquals(16, adjusted.remainingRows());
        assertEquals(1, adjusted.remaining().size());
        assertEquals(16, adjusted.remaining().get(0).conflictRows());
        assertEquals(236L, adjusted.decidedRowsByMode().get(ConflictDecision.MODE_UPDATE_BY_UK));
        assertEquals(2L, adjusted.decidedRowsByMode().get(ConflictDecision.MODE_REMAP_PK));
    }

    @Test
    void partiallyDecidedGroupKeepsRemainingRows() {
        UniqueKeyPrecheckService.Report report = report(
                conflict("dbo.T", "UK_T", 236, List.of("A", "B")),
                conflict("dbo.G", "IDX_G", 18, List.of("X", "Y")));
        List<ConflictDecision> decisions = List.of(
                decision("dbo.T", "UK_T", ConflictDecision.KEY_ANY, ConflictDecision.MODE_UPDATE_BY_UK),
                decision("dbo.G", "IDX_G", "X", ConflictDecision.MODE_UPDATE_BY_UK));

        UniqueKeyPrecheckResponse.Adjusted adjusted = UniqueKeyPrecheckResponse.applyDecisions(report, decisions);
        assertEquals(1, adjusted.decidedGroups());
        assertEquals(237, adjusted.decidedRows());
        assertEquals(17, adjusted.remainingRows());
        assertEquals(1, adjusted.remaining().size());
        assertEquals(17, adjusted.remaining().get(0).conflictRows());
    }

    @Test
    void guideMapExposesRemainingAndDecidedStats() {
        UniqueKeyPrecheckService.Report report = report(
                conflict("dbo.T", "UK_T", 236, List.of("A", "B")));
        List<ConflictDecision> decisions = List.of(
                decision("dbo.T", "UK_T", ConflictDecision.KEY_ANY, ConflictDecision.MODE_UPDATE_BY_UK));

        Map<String, Object> map = UniqueKeyPrecheckResponse.toGuideMap(report, decisions);

        assertEquals(true, map.get("ok"));
        assertEquals(1, map.get("totalGroups"));
        assertEquals(236L, map.get("totalRows"));
        assertEquals(1, map.get("decidedGroups"));
        assertEquals(236L, map.get("decidedRows"));
        assertEquals(0, map.get("remainingGroups"));
        assertEquals(0L, map.get("remainingRows"));
        assertEquals(0L, map.get("conflictRows"));
        assertTrue(((List<?>) map.get("conflicts")).isEmpty());
    }

    @Test
    void noDecisionsKeepsOriginalReport() {
        UniqueKeyPrecheckService.Report report = report(
                conflict("dbo.T", "UK_T", 236, List.of("A", "B")));

        Map<String, Object> map = UniqueKeyPrecheckResponse.toGuideMap(report, null);

        assertEquals(0, map.get("decidedGroups"));
        assertEquals(0L, map.get("decidedRows"));
        assertEquals(1, map.get("remainingGroups"));
        assertEquals(236L, map.get("remainingRows"));
        assertEquals(1, ((List<?>) map.get("conflicts")).size());
    }
}
