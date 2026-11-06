package com.dbm.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一次「升级合并演练」：把升级后的新库（基准库）里的新增结构/数据，按步骤合并到待升级库
 * （通常是旧库的副本）上，并支持导出与执行步骤完全一致的正式合并脚本。
 *
 * <p>合并向导的定位：先在副本上把「将来要在正式旧库上做的事」完整走一遍，
 * 验证通过后导出的脚本就是同一套步骤，交给 DBA 在正式旧库上执行。</p>
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class MergeRun {

    public enum Status {
        DRAFT, RUNNING, SUCCESS, FAILED, CANCELLED
    }

    private String id;
    private String title;

    private Instant createdAt;
    private Instant startedAt;
    private Instant finishedAt;
    private long durationMs;

    /** 基准库（期望状态，通常是升级后的新库），只读。 */
    private String baselineProfileId;
    private String baselineProfileName;
    private String baselineDatabase;
    /** 待升级库（写入目标，通常是旧库的副本），合并只会写这个库。 */
    private String targetProfileId;
    private String targetProfileName;
    private String targetDatabase;

    /** 结构比对结果与「要参与合并」的勾选范围（以 JSON 保存在 MergeSelection 中）。 */
    private String schemaDiffId;
    private String dataDiffId;

    /** 结构勾选范围（原样保存前端提交的 selection，执行/导出时重新解析）。 */
    private Map<String, Object> schemaSelection;
    /** 数据勾选范围（tableKeys / includeInserts / includeUpdates / includeDeletes / maxRowsPerTable）。 */
    private Map<String, Object> dataSelection;

    /** 该次合并引用的脚本编号（导出时生成的结构/数据脚本，便于审计追溯）。 */
    private String schemaScriptId;
    private String dataScriptId;

    @Builder.Default
    private Status status = Status.DRAFT;

    @Builder.Default
    private List<MergeStep> steps = new ArrayList<>();

    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    /** 导出的正式合并脚本在 data/merge-runs 下的相对路径。 */
    private String exportedScript;
    private Instant exportedAt;

    private String message;

    public boolean isFinished() {
        return status == Status.SUCCESS || status == Status.FAILED || status == Status.CANCELLED;
    }

    public long totalStatements() {
        long total = 0;
        if (steps != null) {
            for (MergeStep step : steps) {
                total += Math.max(0, step.getStatementCount());
            }
        }
        return total;
    }
}
