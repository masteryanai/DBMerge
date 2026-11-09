package com.dbm.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;

/**
 * Unique-key swap detection used before UPDATE rows are executed.
 */
class DataSyncServiceUpdateSwapTest {

    private static RowDiff updateRow(String id, String currentKey, String desiredKey) {
        RowDiff row = new RowDiff();
        row.setChange(RowChangeType.UPDATE);
        row.setSelected(true);
        row.setKeyColumns(new ArrayList<>(List.of("ID")));
        row.setKeyValues(new ArrayList<>(List.of(id)));
        ColumnValueChange change = new ColumnValueChange();
        change.setColumn("UK");
        change.setOldValue(currentKey);
        change.setNewValue(desiredKey);
        row.setChanges(new ArrayList<>(List.of(change)));
        return row;
    }

    @Test
    void detectsPairSwap() {
        List<RowDiff> rows = List.of(
                updateRow("86", "A", "B"),
                updateRow("87", "B", "A"));

        List<DataSyncServiceImpl.UpdateSwap> swaps =
                DataSyncServiceImpl.findUpdateSwaps(rows, List.of("UK"));

        assertEquals(1, swaps.size());
        assertEquals("86", swaps.get(0).first().getKeyValues().get(0));
        assertEquals("87", swaps.get(0).second().getKeyValues().get(0));
    }

    @Test
    void ignoresSingleRowKeyChange() {
        List<RowDiff> rows = List.of(updateRow("86", "A", "B"));

        assertTrue(DataSyncServiceImpl.findUpdateSwaps(rows, List.of("UK")).isEmpty());
    }

    @Test
    void ignoresThreeWayCycle() {
        List<RowDiff> rows = List.of(
                updateRow("1", "A", "B"),
                updateRow("2", "B", "C"),
                updateRow("3", "C", "A"));

        assertTrue(DataSyncServiceImpl.findUpdateSwaps(rows, List.of("UK")).isEmpty());
    }

    @Test
    void ignoresUnselectedRows() {
        RowDiff first = updateRow("86", "A", "B");
        RowDiff second = updateRow("87", "B", "A");
        second.setSelected(false);

        assertTrue(DataSyncServiceImpl.findUpdateSwaps(List.of(first, second), List.of("UK")).isEmpty());
    }
}
