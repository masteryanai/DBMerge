package com.dbm.sync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 唯一键预检结果到 HTTP 响应的统一映射。
 *
 * <p>数据比对页与合并引导共用同一份实现，避免两处各写一遍导致字段漂移
 * （历史上曾出现 partial/truncated 命名不一致、columns 只有一边有）。</p>
 */
public final class UniqueKeyPrecheckResponse {

    private UniqueKeyPrecheckResponse() {
    }

    /**
     * 构造响应体。
     *
     * @param report        预检结果
     * @param includeDetail true 输出完整契约（数据比对页）：columns / skippedTables / conflictTables；
     *                      false 仅输出合并引导所需的最小集合（保持既有字段不变）。
     */
    public static Map<String, Object> toMap(UniqueKeyPrecheckService.Report report, boolean includeDetail) {
        List<Map<String, Object>> conflicts = new ArrayList<>();
        for (UniqueKeyPrecheckService.Conflict conflict : report.conflicts()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("table", conflict.table());
            item.put("indexName", conflict.indexName());
            if (includeDetail) {
                item.put("columns", conflict.columns());
            }
            item.put("sampleKey", conflict.sampleKey());
            item.put("conflictRows", conflict.conflictRows());
            conflicts.add(item);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("candidateTables", report.candidateTables());
        result.put("checkedTables", report.checkedTables());
        if (includeDetail) {
            result.put("skippedTables", report.skippedTables());
        }
        result.put("truncated", report.truncated());
        if (includeDetail) {
            result.put("conflictTables", report.conflictTables());
        }
        result.put("conflictRows", report.conflictRows());
        result.put("conflicts", conflicts);
        return result;
    }
}
