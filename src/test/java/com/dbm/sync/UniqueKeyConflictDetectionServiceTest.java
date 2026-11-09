package com.dbm.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dbm.domain.DataDiff;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.UniqueKeyConflict;

/**
 * #7：把唯一键预检的冲突聚合写回数据比对结果。
 *
 * <p>关键契约：</p>
 * <ol>
 *   <li>按表聚合（同一张表多条唯一索引 → 多条冲突记录 + 行数求和）；</li>
 *   <li>重复检测先清空旧值，避免多次检测后数字累加；</li>
 *   <li>预检返回但 diff 中不存在的表直接忽略；空 Report 只清空不报错。</li>
 * </ol>
 */
class UniqueKeyConflictDetectionServiceTest {

    private static TableDataDiff table(String name) {
        return TableDataDiff.builder().schema("dbo").name(name).inserted(10).build();
    }

    private static UniqueKeyPrecheckService.Conflict conflict(String table, String index,
                                                             long rows, String sample) {
        return new UniqueKeyPrecheckService.Conflict(table, index, List.of("C1"), sample, rows);
    }

    private static UniqueKeyPrecheckService.Report report(
            List<UniqueKeyPrecheckService.Conflict> conflicts) {
        return new UniqueKeyPrecheckService.Report(2, 2, List.of(), conflicts, false);
    }

    @Test
    void aggregatesConflictsPerTableAndSumsRows() {
        DataDiff diff = DataDiff.builder()
                .tables(new ArrayList<>(List.of(table("T_ONE"), table("T_TWO"))))
                .build();

        UniqueKeyConflictDetectionService.apply(diff, report(List.of(
                conflict("dbo.T_ONE", "UC_ONE_A", 3, "k1"),
                conflict("dbo.T_ONE", "UC_ONE_B", 5, "k2"),
                conflict("dbo.T_TWO", "UC_TWO", 2, "k3"))));

        TableDataDiff one = diff.getTables().get(0);
        assertEquals(8, one.getConflictRows());
        assertEquals(2, one.getConflicts().size());
        UniqueKeyConflict first = one.getConflicts().get(0);
        assertEquals("UC_ONE_A", first.getIndexName());
        assertEquals(3, first.getConflictRows());
        assertEquals("k1", first.getSampleKey());
        assertEquals(List.of("C1"), first.getColumns());

        assertEquals(2, diff.getTables().get(1).getConflictRows());
        assertEquals(1, diff.getTables().get(1).getConflicts().size());
    }

    @Test
    void reapplyingDetectionClearsPreviousValues() {
        DataDiff diff = DataDiff.builder()
                .tables(new ArrayList<>(List.of(table("T_ONE"))))
                .build();
        UniqueKeyConflictDetectionService.apply(diff, report(List.of(
                conflict("dbo.T_ONE", "UC_ONE", 4, "k"))));
        assertEquals(4, diff.getTables().get(0).getConflictRows());

        UniqueKeyConflictDetectionService.apply(diff, new UniqueKeyPrecheckService.Report(
                0, 0, List.of(), List.of(), false));

        assertEquals(0, diff.getTables().get(0).getConflictRows());
        assertTrue(diff.getTables().get(0).getConflicts().isEmpty());
    }

    @Test
    void ignoresTablesMissingFromDiff() {
        DataDiff diff = DataDiff.builder()
                .tables(new ArrayList<>(List.of(table("T_ONE"))))
                .build();
        UniqueKeyConflictDetectionService.apply(diff, report(List.of(
                conflict("dbo.NOT_IN_DIFF", "UC_X", 9, "kx"))));

        assertEquals(0, diff.getTables().get(0).getConflictRows());
        assertTrue(diff.getTables().get(0).getConflicts().isEmpty());
    }

    @Test
    void nullReportOnlyResets() {
        DataDiff diff = DataDiff.builder()
                .tables(new ArrayList<>(List.of(table("T_ONE"))))
                .build();
        UniqueKeyConflictDetectionService.apply(diff, report(List.of(
                conflict("dbo.T_ONE", "UC_ONE", 1, "k"))));

        UniqueKeyConflictDetectionService.apply(diff, null);

        assertNotNull(diff.getTables().get(0).getConflicts());
        assertTrue(diff.getTables().get(0).getConflicts().isEmpty());
        assertEquals(0, diff.getTables().get(0).getConflictRows());
    }

    /** issue #15：只刷新本次参与合并的表，其它表保留原有冲突，避免面板数据被误清空。 */
    @Test
    void scopedRefreshKeepsConflictsOfTablesOutsideScope() {
        TableDataDiff inScope = table("T_IN");
        TableDataDiff outScope = table("T_OUT");
        DataDiff diff = DataDiff.builder()
                .tables(new ArrayList<>(List.of(inScope, outScope)))
                .build();
        UniqueKeyConflictDetectionService.applyScoped(diff, report(List.of(
                        conflict("dbo.T_IN", "UC_OLD", 9, "old"),
                        conflict("dbo.T_OUT", "UC_OUT", 7, "out"))),
                java.util.Set.of("dbo.T_IN", "dbo.T_OUT"));
        assertEquals(9, inScope.getConflictRows());
        assertEquals(7, outScope.getConflictRows());

        // 只刷新 T_IN：T_IN 换成新结果，T_OUT 原冲突保留。
        UniqueKeyConflictDetectionService.applyScoped(diff, report(List.of(
                        conflict("dbo.T_IN", "UC_NEW", 2, "new"))),
                java.util.Set.of("dbo.T_IN"));

        assertEquals(2, inScope.getConflictRows());
        assertEquals("UC_NEW", inScope.getConflicts().get(0).getIndexName());
        assertEquals(7, outScope.getConflictRows());
        assertEquals(1, outScope.getConflicts().size());
    }
}
