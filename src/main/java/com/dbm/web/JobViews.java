package com.dbm.web;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.dbm.domain.Job;

/**
 * 把 {@link Job} 转成页面 / JSON 友好的 Map。
 *
 * <p>为什么需要这一层：{@link Job#percent()} 不是 JavaBean getter，Jackson 不会
 * 把它序列化，页面里的进度条会永远是 0；另外任务类型、状态都需要中文文案。
 * 所以这里统一补齐 {@code percent / statusLabel / statusClass / typeLabel /
 * durationText / createdAtText} 等展示字段。</p>
 */
public final class JobViews {

    /** 任务类型 → 中文名；未登记的类型原样显示（由其他模块自由扩展）。 */
    private static final Map<String, String> TYPE_LABELS;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("SCHEMA_COMPARE", "表结构比对");
        m.put("SCHEMA_CAPTURE", "表结构采集");
        m.put("SCHEMA_DIFF", "表结构比对");
        m.put("SCHEMA_SYNC", "表结构同步");
        m.put("DATA_COMPARE", "数据比对");
        m.put("DATA_DIFF", "数据比对");
        m.put("DATA_SYNC", "数据同步");
        m.put("DATA_EXPORT", "数据导出");
        m.put("DDL_EXPORT", "导出脚本");
        m.put("DDL_GENERATE", "生成脚本");
        m.put("COPY_DATABASE", "复制数据库");
        m.put("DB_COPY", "备份还原副本");
        m.put("COPY", "复制数据库");
        m.put("MERGE_RUN", "合并演练");
        m.put("BACKUP", "备份数据库");
        m.put("NATIVE_BACKUP", "原生备份");
        TYPE_LABELS = Collections.unmodifiableMap(m);
    }

    private JobViews() {
    }

    public static List<Map<String, Object>> toMaps(List<Job> jobs, boolean includeLog) {
        if (jobs == null || jobs.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(jobs.size());
        for (Job job : jobs) {
            out.add(toMap(job, includeLog));
        }
        return out;
    }

    public static Map<String, Object> toMap(Job job, boolean includeLog) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (job == null) {
            return m;
        }
        String status = job.getStatus() == null ? null : job.getStatus().name();
        m.put("id", job.getId());
        m.put("type", job.getType());
        m.put("typeLabel", typeLabel(job.getType()));
        m.put("title", job.getTitle());
        m.put("status", status);
        m.put("statusLabel", statusLabel(status));
        m.put("statusClass", statusClass(status));
        m.put("progress", job.getProgress());
        m.put("total", job.getTotal());
        m.put("percent", job.percent());
        m.put("message", job.getMessage());
        m.put("createdAt", job.getCreatedAt());
        m.put("startedAt", job.getStartedAt());
        m.put("finishedAt", job.getFinishedAt());
        m.put("createdAtText", WebText.time(job.getCreatedAt()));
        m.put("createdClock", WebText.clock(job.getCreatedAt()));
        m.put("startedAtText", WebText.time(job.getStartedAt()));
        m.put("finishedAtText", WebText.time(job.getFinishedAt()));
        m.put("durationMs", job.getDurationMs());
        m.put("durationText", WebText.duration(job.getDurationMs()));
        m.put("oldProfileId", job.getOldProfileId());
        m.put("newProfileId", job.getNewProfileId());
        m.put("resultId", job.getResultId());
        m.put("running", job.isRunning());
        m.put("finished", job.isFinished());
        m.put("attributes", job.getAttributes() == null ? Map.of() : job.getAttributes());
        if (includeLog) {
            m.put("log", job.getLog() == null ? List.of() : job.getLog());
        }
        return m;
    }

    /** 任务类型中文名（未登记的类型原样返回）。 */
    public static String typeLabel(String type) {
        if (type == null || type.isBlank()) {
            return "任务";
        }
        String label = TYPE_LABELS.get(type.trim().toUpperCase(Locale.ROOT));
        return label == null ? type : label;
    }

    /** 任务状态中文名。 */
    public static String statusLabel(String status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case "QUEUED" -> "排队中";
            case "RUNNING" -> "执行中";
            case "SUCCESS" -> "成功";
            case "FAILED" -> "失败";
            case "CANCELLED" -> "已取消";
            default -> status;
        };
    }

    /** 状态对应的 badge 样式类。 */
    public static String statusClass(String status) {
        if (status == null) {
            return "badge--muted";
        }
        return switch (status) {
            case "RUNNING" -> "badge--brand";
            case "SUCCESS" -> "badge--ok";
            case "FAILED" -> "badge--danger";
            case "CANCELLED" -> "badge--warn";
            default -> "badge--muted";
        };
    }
}
