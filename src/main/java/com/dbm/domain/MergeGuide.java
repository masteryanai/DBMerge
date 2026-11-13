package com.dbm.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一次「合并引导」会话：把「准备目标库 → 结构合并 → 数据合并 → 整体导出」串成一条可回放的记录。
 * <p>
 * 三种模式：
 * <ul>
 *   <li>{@code COPY} —— 先做备份还原生成副本，再把副本作为待升级库；</li>
 *   <li>{@code EXISTING} —— 直接使用已有的「旧库副本（REPLICA）」连接作为待升级库；</li>
 *   <li>{@code HISTORY} —— 直接复用历史比对结果（schema diff / data diff），不重新比对。</li>
 * </ul>
 * 每完成一个合并步骤，脚本正文都会保存在 {@code data/guides/<id>/structure.sql} 与
 * {@code data.sql}，最终导出时拼成一份完整脚本。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MergeGuide {

    public enum Mode {
        /** 创建新的备份库进行合并 */
        COPY,
        /** 使用当前已有的副本库进行合并 */
        EXISTING,
        /** 使用历史比对结果进行合并 */
        HISTORY
    }

    public enum Stage {
        /** 选择模式并准备目标库（备份还原副本） */
        PREPARE,
        /** 选择基准库（升级后的新库 / 期望状态） */
        BASELINE,
        /** 结构合并 */
        STRUCTURE,
        /** 数据合并 */
        DATA,
        /** 最终导出 */
        DONE
    }

    private String id;
    private Mode mode;

    @Builder.Default
    private Stage stage = Stage.PREPARE;

    /** DRAFT / EXPORTED */
    @Builder.Default
    private String status = "DRAFT";

    private Instant createdAt;
    private Instant updatedAt;

    // ---------------- 准备阶段 ----------------
    /** 备份还原的源连接与源库（mode=COPY） */
    private String sourceProfileId;
    private String sourceDatabase;
    private String backupFilePath;
    /** 本次引导创建出来的副本连接 id（mode=COPY） */
    private String copyProfileId;
    /** 待升级库（写入目标，必须是可写的「旧库副本」连接） */
    private String targetProfileId;
    private String targetProfileName;
    private String targetDatabase;
    /** 基准库（期望状态, 通常是基准库） */
    private String baselineProfileId;
    private String baselineProfileName;
    private String baselineDatabase;

    // ---------------- 结构合并 ----------------
    private String schemaDiffId;
    private Integer schemaStatementCount;
    private Integer schemaHighRiskCount;
    private boolean schemaScriptReady;
    private boolean schemaExecuted;
    private Instant schemaFinishedAt;

    // ---------------- 数据合并 ----------------
    private String dataDiffId;
    private Integer dataStatementCount;
    private Long dataAffectedRows;
    private boolean dataScriptReady;
    private boolean dataExecuted;
    private Instant dataFinishedAt;

    // ---------------- 最终导出 ----------------
    /** 只做数据合并时，可选一条历史结构脚本拼接：guide:&lt;id&gt; 或 run:&lt;id&gt; */
    private String extraStructureSourceId;
    /** 用户输入的目标库名（脚本 USE / 头部注释使用） */
    private String finalTargetDatabase;
    private boolean finalUseDatabaseName;
    private Integer finalStatementCount;
    private Long finalBytes;
    private Instant exportedAt;

    /** 结构合并步骤中用户忽略的对象 key（跨重新比对保留） */
    @Builder.Default
    private List<String> ignoredSchemaKeys = new ArrayList<>();

    /** 数据合并步骤中用户忽略的表 key（跨重新比对保留） */
    @Builder.Default
    private List<String> ignoredDataTableKeys = new ArrayList<>();

    /** 唯一键冲突裁决（表 + 唯一索引 + 键值；跨重新比对保留） */
    @Builder.Default
    private List<ConflictDecision> conflictDecisions = new ArrayList<>();

    /** 最近一次唯一键冲突检测的时间 */
    private Instant conflictCheckedAt;

    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    /** 每一步的执行轨迹，导出时写进脚本头部注释 */
    @Builder.Default
    private List<String> timeline = new ArrayList<>();
}
