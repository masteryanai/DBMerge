package com.dbm.web.controller;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.domain.Job;
import com.dbm.domain.MergeBatch;
import com.dbm.domain.MergeRun;
import com.dbm.domain.MergeStep;
import com.dbm.merge.MergeCombinedService;
import com.dbm.merge.MergeReportService;
import com.dbm.merge.MergeService;
import com.dbm.safety.AuditService;
import com.dbm.safety.ConfirmationTokenService;
import com.dbm.service.JobManager;
import com.dbm.store.ProfileRepository;

/**
 * 合并向导：把「基准库 = 升级后的新库」的结构/数据差异，作为有序步骤合并到「待升级库」
 * （通常是旧库的副本），并导出与执行步骤完全一致的正式合并脚本。
 */
@Controller
public class MergeController {

    public static final String OPERATION_MERGE = "MERGE_RUN";

    private final ProfileRepository profiles;
    private final MergeService mergeService;
    private final MergeCombinedService mergeCombinedService;
    private final MergeReportService mergeReportService;
    private final ConfirmationTokenService tokens;
    private final JobManager jobs;
    private final AuditService audit;

    public MergeController(ProfileRepository profiles,
                           MergeService mergeService,
                           MergeCombinedService mergeCombinedService,
                           MergeReportService mergeReportService,
                           ConfirmationTokenService tokens,
                           JobManager jobs,
                           AuditService audit) {
        this.profiles = profiles;
        this.mergeService = mergeService;
        this.mergeCombinedService = mergeCombinedService;
        this.mergeReportService = mergeReportService;
        this.tokens = tokens;
        this.jobs = jobs;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ 页面

    @GetMapping("/merge")
    public String page(Model model) {
        model.addAttribute("profiles", profiles.findAll());
        model.addAttribute("profileOptions", WebSupport.profileOptions(profiles.findAll()));
        model.addAttribute("breadcrumb", "合并向导");
        model.addAttribute("showSafetyBanner", true);
        return "merge";
    }

    // -------------------------------------------------------------------- API

    /** 生成一次合并演练（不执行），返回有序步骤与一次性确认令牌。 */
    @PostMapping("/api/merge/prepare")
    @ResponseBody
    public Map<String, Object> prepare(@RequestBody(required = false) Map<String, Object> body) {
        MergeRun run = mergeService.prepare(body == null ? Map.of() : body);
        String fingerprint = fingerprint(run);
        String token = tokens.issue(OPERATION_MERGE, run.getId(), fingerprint);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("token", token);
        result.put("ttlSeconds", tokens.ttlSeconds());
        result.put("run", brief(run, true));
        return result;
    }

    /** 在待升级库上执行合并（后台任务），执行步骤与导出脚本一致。 */
    @PostMapping("/api/merge/execute")
    @ResponseBody
    public Map<String, Object> execute(@RequestBody(required = false) Map<String, Object> body) {
        String runId = require(body, "runId");
        String token = WebSupport.str(body, "token");
        MergeRun run = mergeService.find(runId);
        tokens.consume(token, OPERATION_MERGE, runId, fingerprint(run));
        Job job = jobs.submit("MERGE_RUN", run.getTitle(), ctx -> {
            ctx.attribute("runId", runId);
            ctx.attribute("targetDatabase", run.getTargetDatabase());
            mergeService.execute(runId, ctx);
            ctx.result(runId);
        });
        audit.info("MERGE_EXECUTE_START", run.getTargetDatabase(), "run=" + runId + " job=" + job.getId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("jobId", job.getId());
        result.put("title", job.getTitle());
        result.put("targetDatabase", run.getTargetDatabase());
        return result;
    }

    @GetMapping("/api/merge/runs")
    @ResponseBody
    public List<Map<String, Object>> runs() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (MergeRun run : mergeService.list()) {
            list.add(brief(run, false));
        }
        return list;
    }

    @GetMapping("/api/merge/run/{id}")
    @ResponseBody
    public Map<String, Object> run(@PathVariable String id) {
        return brief(mergeService.find(id), true);
    }

    /** 生成（或重新生成）正式合并脚本，返回下载地址。 */
    @PostMapping("/api/merge/run/{id}/export")
    @ResponseBody
    public Map<String, Object> export(@PathVariable String id) {
        String text = mergeService.exportScript(id);
        MergeRun run = mergeService.find(id);
        long statementCount = text.lines()
                .map(String::strip)
                .filter(line -> line.endsWith(";") && !line.startsWith("--"))
                .count();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("runId", run.getId());
        result.put("exportedAt", String.valueOf(run.getExportedAt()));
        result.put("bytes", text.getBytes(StandardCharsets.UTF_8).length);
        result.put("lines", text.lines().count());
        result.put("statementCount", statementCount);
        result.put("downloadUrl", "/api/merge/run/" + id + "/script");
        return result;
    }

    /** 下载正式合并脚本（带步骤说明的 .sql）。 */
    @GetMapping("/api/merge/run/{id}/script")
    public ResponseEntity<byte[]> script(@PathVariable String id) {
        String text = mergeService.scriptText(id);
        String filename = "dbmerge-merge-" + id + ".sql";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(text.getBytes(StandardCharsets.UTF_8));
    }

    /** 下载「升级合并演练报告」：默认 Markdown，可选 html / doc（Word）。 */
    @GetMapping("/api/merge/run/{id}/report")
    public ResponseEntity<byte[]> report(@PathVariable String id,
                                         @RequestParam(value = "format", required = false) String format) {
        MergeReportService.Format target = MergeReportService.Format.of(format);
        String text = mergeReportService.build(id, target);
        MergeRun run = mergeService.find(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        attachmentName(mergeReportService.fileName(run, target)))
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(target.getMediaType() + ";charset=UTF-8"))
                .body(text.getBytes(StandardCharsets.UTF_8));
    }

    /** 合并导出：把多次成功的演练串成一份脚本并落盘为「批次记录」。 */
    @PostMapping("/api/merge/batches")
    @ResponseBody
    public Map<String, Object> createBatch(@RequestBody(required = false) Map<String, Object> body) {
        List<String> ids = new ArrayList<>();
        Object raw = body == null ? null : body.get("runIds");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    ids.add(String.valueOf(item).strip());
                }
            }
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("请先选择要合并导出的演练记录。");
        }
        MergeBatch batch = mergeCombinedService.create(ids);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("batch", brief(batch));
        result.put("downloadUrl", "/api/merge/batch/" + batch.getId() + "/script");
        return result;
    }

    @GetMapping("/api/merge/batches")
    @ResponseBody
    public List<Map<String, Object>> batches() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (MergeBatch batch : mergeCombinedService.listBatches()) {
            list.add(brief(batch));
        }
        return list;
    }

    /** 下载合并导出批次的完整脚本。 */
    @GetMapping("/api/merge/batch/{id}/script")
    public ResponseEntity<byte[]> batchScript(@PathVariable String id) {
        MergeBatch batch = mergeCombinedService.findBatch(id);
        String text = mergeCombinedService.readBatchScript(batch);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, attachmentName(batch.getFileName()))
                .header("X-Content-Type-Options", "nosniff")
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(text.getBytes(StandardCharsets.UTF_8));
    }

    /** 删除一条合并导出批次（只删本地记录与脚本文件，不影响任何数据库）。 */
    @PostMapping("/api/merge/batch/{id}/delete")
    @ResponseBody
    public Map<String, Object> deleteBatch(@PathVariable String id) {
        mergeCombinedService.deleteBatch(id);
        return Map.of("ok", true);
    }

    /** 删除一条合并演练记录（只删本地数据，不影响任何数据库）。 */
    @PostMapping("/api/merge/run/{id}/delete")
    @ResponseBody
    public Map<String, Object> delete(@PathVariable String id) {
        mergeService.delete(id);
        return Map.of("ok", true);
    }

    // ---------------------------------------------------------------- 内部工具

    /** 附件名：同时给出 ASCII 回退名与 RFC 5987 的 UTF-8 文件名（支持中文）。 */
    private static String attachmentName(String filename) {
        String encoded = java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        String ascii = filename.replaceAll("[^\\x20-\\x7e]", "_");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    private static String require(Map<String, Object> body, String key) {
        String value = WebSupport.str(body, key);
        if (value == null) {
            throw new IllegalArgumentException("缺少参数: " + key);
        }
        return value;
    }

    /** 令牌指纹：绑定合并内容与目标库，避免「准备 A、执行 B」。 */
    private static String fingerprint(MergeRun run) {
        return WebSupport.sha256(
                run.getId(),
                run.getTargetProfileId(),
                run.getTargetDatabase() == null ? "" : run.getTargetDatabase(),
                run.getSchemaDiffId() == null ? "" : run.getSchemaDiffId(),
                run.getDataDiffId() == null ? "" : run.getDataDiffId(),
                String.valueOf(run.totalStatements()));
    }

    private static Map<String, Object> brief(MergeRun run, boolean withSteps) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", run.getId());
        map.put("title", run.getTitle());
        map.put("status", run.getStatus());
        map.put("statusLabel", statusLabel(run.getStatus()));
        map.put("statusClass", statusClass(run.getStatus()));
        map.put("createdAt", String.valueOf(run.getCreatedAt()));
        map.put("startedAt", run.getStartedAt() == null ? null : String.valueOf(run.getStartedAt()));
        map.put("finishedAt", run.getFinishedAt() == null ? null : String.valueOf(run.getFinishedAt()));
        map.put("durationMs", run.getDurationMs());
        map.put("baselineProfileId", run.getBaselineProfileId());
        map.put("baselineProfileName", run.getBaselineProfileName());
        map.put("baselineDatabase", run.getBaselineDatabase());
        map.put("targetProfileId", run.getTargetProfileId());
        map.put("targetProfileName", run.getTargetProfileName());
        map.put("targetDatabase", run.getTargetDatabase());
        map.put("schemaDiffId", run.getSchemaDiffId());
        map.put("dataDiffId", run.getDataDiffId());
        map.put("schemaStatementCount", stepCount(run, MergeStep.Phase.SCHEMA));
        map.put("dataStatementCount", stepCount(run, MergeStep.Phase.DATA));
        map.put("dataSingleTransaction", run.getDataSelection() != null
                && Boolean.TRUE.equals(run.getDataSelection().get("singleTransaction")));
        map.put("warnings", run.getWarnings() == null ? List.of() : run.getWarnings());
        map.put("message", run.getMessage());
        map.put("exportedScript", run.getExportedScript());
        map.put("exportedAt", run.getExportedAt() == null ? null : String.valueOf(run.getExportedAt()));
        if (withSteps) {
            map.put("steps", steps(run));
        } else {
            map.put("stepTitles", run.getSteps().stream().map(MergeStep::getTitle).toList());
        }
        return map;
    }

    private static Map<String, Object> brief(MergeBatch batch) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", batch.getId());
        map.put("title", batch.getTitle());
        map.put("createdAt", String.valueOf(batch.getCreatedAt()));
        map.put("runIds", batch.getRunIds() == null ? List.of() : batch.getRunIds());
        map.put("segmentCount", batch.getSegmentCount());
        map.put("statementCount", batch.getStatementCount());
        map.put("lineCount", batch.getLineCount());
        map.put("charCount", batch.getCharCount());
        map.put("baselineLabel", batch.getBaselineLabel());
        map.put("targetLabel", batch.getTargetLabel());
        map.put("formalTargetLabel", batch.getFormalTargetLabel());
        map.put("fileName", batch.getFileName());
        map.put("downloadUrl", "/api/merge/batch/" + batch.getId() + "/script");
        return map;
    }

    private static List<Map<String, Object>> steps(MergeRun run) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (MergeStep step : run.getSteps()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("index", step.getIndex());
            map.put("phase", step.getPhase());
            map.put("title", step.getTitle());
            map.put("description", step.getDescription());
            map.put("statementCount", step.getStatementCount());
            map.put("affectedRows", step.getAffectedRows());
            map.put("status", step.getStatus());
            map.put("statusLabel", stepStatusLabel(step.getStatus()));
            map.put("statusClass", stepStatusClass(step.getStatus()));
            map.put("message", step.getMessage());
            map.put("durationMs", step.getDurationMs());
            list.add(map);
        }
        return list;
    }

    private static long stepCount(MergeRun run, MergeStep.Phase phase) {
        for (MergeStep step : run.getSteps()) {
            if (step.getPhase() == phase) {
                return step.getStatementCount();
            }
        }
        return 0;
    }

    private static String statusLabel(MergeRun.Status status) {
        return switch (status) {
            case DRAFT -> "待执行";
            case RUNNING -> "执行中";
            case SUCCESS -> "成功";
            case FAILED -> "失败";
            case CANCELLED -> "已取消";
        };
    }

    private static String statusClass(MergeRun.Status status) {
        return switch (status) {
            case DRAFT -> "badge--muted";
            case RUNNING -> "badge--brand";
            case SUCCESS -> "badge--soft-ok";
            case FAILED -> "badge--soft-danger";
            case CANCELLED -> "badge--soft-warn";
        };
    }

    private static String stepStatusLabel(MergeStep.Status status) {
        return switch (status) {
            case PENDING -> "待执行";
            case RUNNING -> "执行中";
            case SUCCESS -> "已完成";
            case FAILED -> "失败";
            case SKIPPED -> "已跳过";
        };
    }

    private static String stepStatusClass(MergeStep.Status status) {
        return switch (status) {
            case PENDING -> "badge--muted";
            case RUNNING -> "badge--brand";
            case SUCCESS -> "badge--soft-ok";
            case FAILED -> "badge--soft-danger";
            case SKIPPED -> "badge--soft-warn";
        };
    }
}
