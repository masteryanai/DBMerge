package com.dbm.sync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.dbm.domain.ConflictDecision;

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
            conflicts.add(conflictMap(conflict, includeDetail));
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

    /**
     * 按人工裁决扣减预检结果：已裁决的冲突不再是「待处理冲突」，但执行前仍需要让用户确认
     * 「将按裁决执行」而不是继续看到一份原样冲突列表（issue #14）。
     *
     * <p>匹配规则与 {@code ConflictAdjudicationService#groupCovered} 一致：
     * 整组裁决（keyValue = {@code *}）覆盖该索引下全部行；单键裁决只覆盖样例键值，
     * 超出样例的冲突行仍计为剩余。</p>
     *
     * @param report    原始预检结果
     * @param decisions 该合并引导上的人工裁决，可为 null
     * @return 扣减后的剩余冲突 + 已裁决统计，供引导页弹窗区分「已裁决」与「仍未裁决」
     */
    public static Adjusted applyDecisions(UniqueKeyPrecheckService.Report report,
                                          List<ConflictDecision> decisions) {
        List<ConflictDecision> current = decisions == null ? List.of() : decisions;
        List<UniqueKeyPrecheckService.Conflict> remaining = new ArrayList<>();
        Map<String, Long> decidedRowsByMode = new LinkedHashMap<>();
        int totalGroups = 0;
        int decidedGroups = 0;
        long totalRows = 0;
        long decidedRows = 0;

        for (UniqueKeyPrecheckService.Conflict conflict : report.conflicts()) {
            totalGroups++;
            long rows = conflict.conflictRows();
            totalRows += rows;
            ConflictDecision batch = findBatch(current, conflict.table(), conflict.indexName());
            long covered;
            String mode;
            if (batch != null) {
                covered = rows;
                mode = batch.getMode();
            } else {
                covered = countKeyDecisions(current, conflict);
                mode = null;
            }
            if (covered > 0) {
                decidedRows += covered;
                if (mode != null) {
                    decidedRowsByMode.merge(mode, covered, Long::sum);
                } else {
                    // 单键裁决可能混用两种模式，逐键统计。
                    for (Map.Entry<String, Long> entry : keyDecisionModes(current, conflict).entrySet()) {
                        decidedRowsByMode.merge(entry.getKey(), entry.getValue(), Long::sum);
                    }
                }
            }
            long left = Math.max(0, rows - covered);
            if (left > 0) {
                remaining.add(new UniqueKeyPrecheckService.Conflict(
                        conflict.table(), conflict.indexName(), conflict.columns(),
                        conflict.sampleKey(), left, conflict.sampleKeys(), conflict.filter()));
            } else {
                decidedGroups++;
            }
        }

        long remainingRows = remaining.stream().mapToLong(UniqueKeyPrecheckService.Conflict::conflictRows).sum();
        return new Adjusted(remaining, totalGroups, totalRows, decidedGroups, decidedRows,
                remainingRows, decidedRowsByMode);
    }

    /**
     * 把扣减后的结果映射为引导页响应：保留 legacy 字段（冲突列表/行数只含剩余冲突），
     * 追加 totalGroups/totalRows/decidedGroups/decidedRows/remainingGroups/remainingRows/decidedRowsByMode。
     */
    public static Map<String, Object> toGuideMap(UniqueKeyPrecheckService.Report report,
                                                 List<ConflictDecision> decisions) {
        Adjusted adjusted = applyDecisions(report, decisions);
        UniqueKeyPrecheckService.Report left = new UniqueKeyPrecheckService.Report(
                report.candidateTables(), report.checkedTables(), report.skippedTables(),
                adjusted.remaining(), report.truncated());
        Map<String, Object> result = toMap(left, false);
        result.put("totalGroups", adjusted.totalGroups());
        result.put("totalRows", adjusted.totalRows());
        result.put("decidedGroups", adjusted.decidedGroups());
        result.put("decidedRows", adjusted.decidedRows());
        result.put("remainingGroups", adjusted.remaining().size());
        result.put("remainingRows", adjusted.remainingRows());
        result.put("decidedRowsByMode", adjusted.decidedRowsByMode());
        return result;
    }

    private static Map<String, Object> conflictMap(UniqueKeyPrecheckService.Conflict conflict,
                                                   boolean includeDetail) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("table", conflict.table());
        item.put("indexName", conflict.indexName());
        if (includeDetail) {
            item.put("columns", conflict.columns());
        }
        item.put("sampleKey", conflict.sampleKey());
        item.put("conflictRows", conflict.conflictRows());
        return item;
    }

    private static ConflictDecision findBatch(List<ConflictDecision> decisions, String table, String indexName) {
        for (ConflictDecision decision : decisions) {
            if (sameTarget(decision, table, indexName) && decision.batch()) {
                return decision;
            }
        }
        return null;
    }

    private static long countKeyDecisions(List<ConflictDecision> decisions,
                                          UniqueKeyPrecheckService.Conflict conflict) {
        List<String> keys = conflict.sampleKeys() == null ? List.of() : conflict.sampleKeys();
        if (keys.isEmpty()) {
            return 0;
        }
        Set<String> decided = new LinkedHashSet<>();
        for (ConflictDecision decision : decisions) {
            if (!sameTarget(decision, conflict.table(), conflict.indexName()) || decision.batch()) {
                continue;
            }
            if (keys.contains(decision.getKeyValue())) {
                decided.add(decision.getKeyValue());
            }
        }
        return decided.size();
    }

    private static Map<String, Long> keyDecisionModes(List<ConflictDecision> decisions,
                                                      UniqueKeyPrecheckService.Conflict conflict) {
        List<String> keys = conflict.sampleKeys() == null ? List.of() : conflict.sampleKeys();
        Map<String, Long> byMode = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ConflictDecision decision : decisions) {
            if (!sameTarget(decision, conflict.table(), conflict.indexName()) || decision.batch()) {
                continue;
            }
            if (keys.contains(decision.getKeyValue()) && seen.add(decision.getKeyValue())) {
                String mode = decision.getMode() == null ? "UNKNOWN" : decision.getMode();
                byMode.merge(mode, 1L, Long::sum);
            }
        }
        return byMode;
    }

    private static boolean sameTarget(ConflictDecision decision, String table, String indexName) {
        return decision != null
                && table != null && indexName != null
                && table.equals(decision.getTable())
                && indexName.equals(decision.getIndexName());
    }

    /** 扣减结果：剩余冲突 + 已裁决统计。 */
    public record Adjusted(List<UniqueKeyPrecheckService.Conflict> remaining,
                           int totalGroups,
                           long totalRows,
                           int decidedGroups,
                           long decidedRows,
                           long remainingRows,
                           Map<String, Long> decidedRowsByMode) {
    }
}
