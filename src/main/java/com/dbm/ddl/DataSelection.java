package com.dbm.ddl;

import java.util.ArrayList;
import java.util.List;

import lombok.Data;

/**
 * What the user selected in the data-diff screen for "sync" / "generate script".
 */
@Data
public class DataSelection {

    /** Tables ({@code schema.table}) to synchronise; empty/null = every table with a diff. */
    private List<String> tableKeys = new ArrayList<>();

    private boolean includeInserts = true;
    private boolean includeUpdates = true;
    /** Deletes are destructive — the UI keeps this off by default. */
    private boolean includeDeletes = false;

    /** 0 = unlimited; otherwise generated/executed rows per table are capped. */
    private int maxRowsPerTable = 0;

    /**
     * 整库单事务模式：为 true 时数据同步 / 合并把全部表放进一个事务，任意表失败则整体回滚；
     * 默认 false（每张表一个事务，失败只回滚该表）。大库开启会长时间锁表，仅供演练或小数据量使用。
     */
    private boolean singleTransaction;

    public boolean tableSelected(String tableKey) {
        if (tableKeys == null || tableKeys.isEmpty()) {
            return true;
        }
        return tableKeys.stream().anyMatch(k -> k != null && k.equalsIgnoreCase(tableKey));
    }
}
