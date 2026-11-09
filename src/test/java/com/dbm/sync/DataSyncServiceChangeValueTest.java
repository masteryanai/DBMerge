package com.dbm.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;

/**
 * Direction of {@code changeValue}: desired values come from the baseline (old> database),
 * current values from the target (new) database. Column changes carry the opposite order:
 * {@code oldValue} is the current target value and {@code newValue} is the desired baseline value.
 */
class DataSyncServiceChangeValueTest {

    private static RowDiff row(Map<String, String> oldRow, Map<String, String> newRow,
            List<ColumnValueChange> changes) {
        RowDiff row = new RowDiff();
        row.setChange(RowChangeType.UPDATE);
        row.setKeyColumns(new ArrayList<>(List.of("ID")));
        row.setKeyValues(new ArrayList<>(List.of("1")));
        row.setOldRow(new LinkedHashMap<>(oldRow));
        row.setNewRow(new LinkedHashMap<>(newRow));
        row.setChanges(new ArrayList<>(changes));
        return row;
    }

    @Test
    void changeEntryUsesOppositeDirection() {
        ColumnValueChange change = new ColumnValueChange();
        change.setColumn("UK");
        change.setOldValue("current-target");
        change.setNewValue("desired-baseline");
        RowDiff row = row(
                Map.of("UK", "desired-baseline"),
                Map.of("UK", "current-target"),
                List.of(change));

        assertEquals("desired-baseline", DataSyncServiceImpl.changeValue(row, "UK", true));
        assertEquals("current-target", DataSyncServiceImpl.changeValue(row, "UK", false));
    }

    @Test
    void unchangedColumnFallsBackToRowImages() {
        RowDiff row = row(
                Map.of("UK", "baseline"),
                Map.of("UK", "target"),
                List.of());

        assertEquals("baseline", DataSyncServiceImpl.changeValue(row, "UK", true));
        assertEquals("target", DataSyncServiceImpl.changeValue(row, "UK", false));
    }

    @Test
    void deleteRowFallsBackToNewRowWhenOldRowMissing() {
        RowDiff row = row(Map.of(), Map.of("UK", "only-current"), List.of());
        row.setChange(RowChangeType.DELETE);

        assertEquals("only-current", DataSyncServiceImpl.changeValue(row, "UK", true));
        assertEquals("only-current", DataSyncServiceImpl.changeValue(row, "UK", false));
    }
}
