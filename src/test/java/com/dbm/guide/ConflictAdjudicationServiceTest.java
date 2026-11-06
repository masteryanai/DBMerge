package com.dbm.guide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dbm.domain.ConflictDecision;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.UniqueKeyConflict;

/**
 * #8：唯一键冲突裁决的覆盖判定。
 *
 * <p>契约：单行裁决只覆盖该键值；超出样例上限的冲突行必须整组裁决（keyValue="*"）才算覆盖。</p>
 */
class ConflictAdjudicationServiceTest {

    private static TableDataDiff table() {
        return TableDataDiff.builder().schema("dbo").name("T_ONE").inserted(10).build();
    }

    private static UniqueKeyConflict conflict(long rows, String... keys) {
        return UniqueKeyConflict.builder()
                .indexName("UC_ONE")
                .columns(List.of("C1"))
                .conflictRows(rows)
                .keys(new ArrayList<>(List.of(keys)))
                .build();
    }

    private static ConflictDecision decision(String key) {
        return ConflictDecision.builder()
                .table("dbo.T_ONE")
                .indexName("UC_ONE")
                .keyValue(key)
                .mode(ConflictDecision.MODE_UPDATE_BY_UK)
                .build();
    }

    @Test
    void noDecisionIsNotCovered() {
        assertFalse(ConflictAdjudicationService.groupCovered(table(), conflict(2, "k1", "k2"), List.of()));
    }

    @Test
    void everySampledKeyMustBeDecided() {
        UniqueKeyConflict conflict = conflict(2, "k1", "k2");
        assertFalse(ConflictAdjudicationService.groupCovered(table(), conflict, List.of(decision("k1"))));
        assertTrue(ConflictAdjudicationService.groupCovered(table(), conflict,
                List.of(decision("k1"), decision("k2"))));
    }

    @Test
    void remainingRowsBeyondSamplesNeedBatchDecision() {
        UniqueKeyConflict conflict = conflict(3, "k1", "k2");
        assertFalse(ConflictAdjudicationService.groupCovered(table(), conflict,
                List.of(decision("k1"), decision("k2"))));
        assertTrue(ConflictAdjudicationService.groupCovered(table(), conflict,
                List.of(decision(ConflictDecision.KEY_ANY))));
    }

    @Test
    void batchDecisionCoversEverything() {
        assertTrue(ConflictAdjudicationService.groupCovered(table(), conflict(500, "k1"),
                List.of(decision(ConflictDecision.KEY_ANY))));
    }

    @Test
    void zeroConflictGroupIsAlwaysCovered() {
        assertTrue(ConflictAdjudicationService.groupCovered(table(), conflict(0), List.of()));
    }

    @Test
    void fingerprintIsStableAndCaseInsensitiveOnTableAndIndex() {
        assertEquals("dbo.t_one|uc_one|K1",
                ConflictAdjudicationService.fingerprint("DBO.T_ONE", "UC_ONE", "K1"));
    }
}
