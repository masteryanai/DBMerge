package com.dbm.domain;

import java.time.Instant;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 合并向导中的一步：对应一条「工具会执行的合并动作」，也对应导出的正式脚本里的一个步骤。
 *
 * <p>合并向导的目的，是让操作人员先在副本库上按步骤把「结构 + 数据」合并一遍；
 * 确认可用后，导出的脚本里就是同样的步骤，交给 DBA 在正式库上按顺序执行。</p>
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class MergeStep {

    public enum Phase {
        SCHEMA, DATA
    }

    public enum Status {
        PENDING, RUNNING, SUCCESS, FAILED, SKIPPED
    }

    /** 步骤序号：1 开始，对应导出脚本里的「步骤 N」。 */
    private int index;
    private Phase phase;
    /** 短标题，例如「结构合并（9 张表 / 12 条语句）」。 */
    private String title;
    /** 详细说明：这一步会做什么、失败会怎样。 */
    private String description;
    /** 语句数（结构脚本）或预计行数（数据）。 */
    private long statementCount;
    /** 实际影响行数 / 实际执行语句数（执行后回填）。 */
    private long affectedRows;

    @Builder.Default
    private Status status = Status.PENDING;

    private String message;
    private Instant startedAt;
    private Instant finishedAt;
    private long durationMs;

    public boolean isFinished() {
        return status == Status.SUCCESS || status == Status.FAILED || status == Status.SKIPPED;
    }
}
