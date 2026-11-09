package com.dbm.diff;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.dbm.domain.DataDiff;
import com.dbm.domain.TableDataDiff;

/** 旧版按主键生成的比对结果必须被明确拦截，而不是静默兼容。 */
class DataDiffLegacyGuardTest {

    @Test
    void legacyDiffWithoutMatchModeIsRejected() {
        TableDataDiff table = TableDataDiff.builder().schema("dbo").name("T").tableType("TABLE")
                .inserted(1).selected(true).build();
        DataDiff diff = DataDiff.builder().id("legacy").tables(List.of(table)).build();

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DataDiffLegacyGuard.requireCurrent(diff));
        assertEquals(DataDiffLegacyGuard.MESSAGE, error.getMessage());
    }

    @Test
    void legacyTableInsideCurrentDiffIsRejected() {
        TableDataDiff legacyTable = TableDataDiff.builder().schema("dbo").name("T_OLD").tableType("TABLE")
                .inserted(1).selected(true).build();
        TableDataDiff currentTable = TableDataDiff.builder().schema("dbo").name("T_NEW").tableType("TABLE")
                .matchMode("PRIMARY_KEY").inserted(1).selected(true).build();
        DataDiff diff = DataDiff.builder().id("mixed").matchMode("PRIMARY_KEY")
                .tables(List.of(currentTable, legacyTable)).build();

        assertEquals(DataDiffLegacyGuard.MESSAGE,
                assertThrows(IllegalArgumentException.class, () -> DataDiffLegacyGuard.requireCurrent(diff))
                        .getMessage());
    }

    @Test
    void tableWithoutDiffDoesNotBlockLegacyCheck() {
        TableDataDiff viewTable = TableDataDiff.builder().schema("dbo").name("V").tableType("VIEW")
                .error("视图不支持数据比对").selected(true).build();
        DataDiff diff = DataDiff.builder().id("current").matchMode("PRIMARY_KEY")
                .tables(List.of(viewTable)).build();

        assertDoesNotThrow(() -> DataDiffLegacyGuard.requireCurrent(diff));
    }

    @Test
    void currentDiffPasses() {
        TableDataDiff table = TableDataDiff.builder().schema("dbo").name("T").tableType("TABLE")
                .matchMode("BUSINESS_KEY").inserted(2).selected(true).build();
        DataDiff diff = DataDiff.builder().id("current").matchMode("BUSINESS_KEY")
                .tables(List.of(table)).build();

        assertDoesNotThrow(() -> DataDiffLegacyGuard.requireCurrent(diff));
    }

    @Test
    void nullDiffIsRejectedWithFriendlyMessage() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DataDiffLegacyGuard.requireCurrent(null));
        assertEquals("数据差异不能为空，请先执行数据比对", error.getMessage());
    }
}
