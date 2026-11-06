package com.dbm.web.controller;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.domain.MergeGuide;
import com.dbm.domain.Profile;
import com.dbm.guide.MergeGuideService;
import com.dbm.store.ProfileRepository;

/**
 * 合并引导（/guide）：把「准备库 → 结构合并 → 数据合并 → 整体导出」串成一步步的向导页面。
 */
@Controller
public class GuideController {

    private static final Logger log = LoggerFactory.getLogger(GuideController.class);
    private static final DateTimeFormatter TS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final MergeGuideService guideService;
    private final ProfileRepository profiles;

    public GuideController(MergeGuideService guideService, ProfileRepository profiles) {
        this.guideService = guideService;
        this.profiles = profiles;
    }

    // ------------------------------------------------------------------ 页面

    @GetMapping("/guide")
    public String page(Model model) {
        model.addAttribute("profiles", profiles.findAll());
        model.addAttribute("profileOptions", WebSupport.profileOptions(profiles.findAll()));
        model.addAttribute("breadcrumb", "合并引导");
        model.addAttribute("showSafetyBanner", true);
        return "guide";
    }

    // -------------------------------------------------------------------- API

    @GetMapping("/api/guides")
    @ResponseBody
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (MergeGuide guide : guideService.list()) {
            result.add(brief(guide));
        }
        return result;
    }

    @PostMapping("/api/guide/create")
    @ResponseBody
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        String mode = body == null ? null : WebSupport.str(body, "mode");
        if (mode == null) {
            throw new IllegalArgumentException("请选择合并方式（mode）。");
        }
        MergeGuide guide = guideService.create(MergeGuide.Mode.valueOf(mode.toUpperCase()));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("guide", detail(guide));
        return result;
    }

    @GetMapping("/api/guide/{id}")
    @ResponseBody
    public Map<String, Object> get(@PathVariable String id) {
        return detail(guideService.find(id));
    }

    @PatchMapping("/api/guide/{id}")
    @ResponseBody
    public Map<String, Object> update(@PathVariable String id,
                                      @RequestBody(required = false) Map<String, Object> body) {
        MergeGuide guide = guideService.update(id, body == null ? Map.of() : body);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("guide", detail(guide));
        return result;
    }

    /** 结构合并：生成脚本并保存；execute=true 时同时在待升级库执行。 */
    @PostMapping("/api/guide/{id}/structure")
    @ResponseBody
    public Map<String, Object> structure(@PathVariable String id,
                                         @RequestBody(required = false) Map<String, Object> body) {
        return guideService.applyStructure(id, body == null ? Map.of() : body);
    }

    /** 数据合并执行前的唯一键预检：只读待升级库，返回会冲突的表/索引/样例值。 */
    @PostMapping("/api/guide/{id}/precheck-data")
    @ResponseBody
    public Map<String, Object> precheckData(@PathVariable String id,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return guideService.precheckData(id, body == null ? Map.of() : body);
    }

    /** 数据合并：生成脚本并保存；execute=true 时同时在待升级库执行。 */
    @PostMapping("/api/guide/{id}/data")
    @ResponseBody
    public Map<String, Object> data(@PathVariable String id,
                                    @RequestBody(required = false) Map<String, Object> body) {
        return guideService.applyData(id, body == null ? Map.of() : body);
    }

    /** 唯一键冲突裁决视图（issue #8）：按「表 + 唯一索引」分组，含样例键值与裁决状态。 */
    @GetMapping("/api/guide/{id}/conflicts")
    @ResponseBody
    public Map<String, Object> conflicts(@PathVariable String id) {
        return guideService.conflicts(id);
    }

    /** 保存裁决：单行（keyValues）或整组（batch=true）。 */
    @PostMapping("/api/guide/{id}/conflicts/decide")
    @ResponseBody
    public Map<String, Object> decideConflicts(@PathVariable String id,
                                               @RequestBody(required = false) Map<String, Object> body) {
        return guideService.decideConflicts(id, body == null ? Map.of() : body);
    }

    /** 撤销裁决。 */
    @PostMapping("/api/guide/{id}/conflicts/clear")
    @ResponseBody
    public Map<String, Object> clearConflictDecision(@PathVariable String id,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        return guideService.clearConflictDecision(id, body == null ? Map.of() : body);
    }

    /** 回退到之前的步骤：作废之后的比对结果与脚本，由前端重新触发比对。 */
    @PostMapping("/api/guide/{id}/back")
    @ResponseBody
    public Map<String, Object> back(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        String stage = body == null ? null : String.valueOf(body.getOrDefault("stage", ""));
        MergeGuide guide = guideService.back(id, stage);
        return detail(guide);
    }

    @PostMapping("/api/guide/{id}/ignored")
    @ResponseBody
    public Map<String, Object> ignored(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return detail(guideService.saveIgnored(id, strList(body, "schemaKeys"), strList(body, "dataTableKeys")));
    }

    private static List<String> strList(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new java.util.ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    @PostMapping("/api/guide/{id}/finalize")
    @ResponseBody
    public Map<String, Object> finalizeGuide(@PathVariable String id,
                                             @RequestBody(required = false) Map<String, Object> body) {
        return guideService.finalizeGuide(id, body == null ? Map.of() : body);
    }

    @GetMapping("/api/guide/structure-sources")
    @ResponseBody
    public List<Map<String, Object>> structureSources() {
        return guideService.structureSources();
    }

    @DeleteMapping("/api/guide/{id}")
    @ResponseBody
    public Map<String, Object> delete(@PathVariable String id) {
        guideService.delete(id);
        return Map.of("ok", true);
    }

    // -------------------------------------------------------------- 脚本下载

    @GetMapping("/api/guide/{id}/script/{kind}")
    public ResponseEntity<byte[]> script(@PathVariable String id, @PathVariable String kind) {
        String text = guideService.readStepScript(id, kind);
        return textFile("dbmerge-guide-" + id + "-" + kind + ".sql", text);
    }

    @GetMapping("/api/guide/{id}/final")
    public ResponseEntity<byte[]> finalScript(@PathVariable String id) {
        MergeGuide guide = guideService.find(id);
        String text = guideService.readStepScript(id, "final");
        String safeTarget = guide.getFinalTargetDatabase() == null ? "target"
                : guide.getFinalTargetDatabase().replaceAll("[^A-Za-z0-9_]", "_");
        return textFile("dbmerge-merge-script-" + safeTarget + "-" + id + ".sql", text);
    }

    // ---------------------------------------------------------------- 内部

    private Map<String, Object> brief(MergeGuide guide) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", guide.getId());
        item.put("mode", guide.getMode());
        item.put("modeLabel", modeLabel(guide.getMode()));
        item.put("stage", guide.getStage());
        item.put("status", guide.getStatus());
        item.put("createdAt", guide.getCreatedAt());
        item.put("createdAtText", guide.getCreatedAt() == null ? "-" : TS.format(guide.getCreatedAt()));
        item.put("updatedAt", guide.getUpdatedAt());
        item.put("updatedAtText", guide.getUpdatedAt() == null ? "-" : TS.format(guide.getUpdatedAt()));
        item.put("targetDatabase", guide.getTargetDatabase());
        item.put("baselineDatabase", guide.getBaselineDatabase());
        item.put("schemaStatementCount", guide.getSchemaStatementCount());
        item.put("dataStatementCount", guide.getDataStatementCount());
        item.put("schemaScriptReady", guide.isSchemaScriptReady());
        item.put("dataScriptReady", guide.isDataScriptReady());
        item.put("finalStatementCount", guide.getFinalStatementCount());
        item.put("finalBytes", guide.getFinalBytes());
        item.put("exportedAt", guide.getExportedAt());
        item.put("exportedAtText", guide.getExportedAt() == null ? null : TS.format(guide.getExportedAt()));
        return item;
    }

    private Map<String, Object> detail(MergeGuide guide) {
        Map<String, Object> item = brief(guide);
        item.put("sourceProfileId", guide.getSourceProfileId());
        item.put("sourceDatabase", guide.getSourceDatabase());
        item.put("backupFilePath", guide.getBackupFilePath());
        item.put("copyProfileId", guide.getCopyProfileId());
        item.put("targetProfileId", guide.getTargetProfileId());
        item.put("targetProfileName", guide.getTargetProfileName());
        item.put("baselineProfileId", guide.getBaselineProfileId());
        item.put("baselineProfileName", guide.getBaselineProfileName());
        item.put("schemaDiffId", guide.getSchemaDiffId());
        item.put("schemaHighRiskCount", guide.getSchemaHighRiskCount());
        item.put("schemaExecuted", guide.isSchemaExecuted());
        item.put("dataDiffId", guide.getDataDiffId());
        item.put("ignoredSchemaKeys", guide.getIgnoredSchemaKeys());
        item.put("ignoredDataTableKeys", guide.getIgnoredDataTableKeys());
        item.put("dataAffectedRows", guide.getDataAffectedRows());
        item.put("dataExecuted", guide.isDataExecuted());
        item.put("extraStructureSourceId", guide.getExtraStructureSourceId());
        item.put("finalTargetDatabase", guide.getFinalTargetDatabase());
        item.put("finalUseDatabaseName", guide.isFinalUseDatabaseName());
        item.put("warnings", guide.getWarnings());
        item.put("timeline", guide.getTimeline());
        if (guide.isSchemaScriptReady()) {
            item.put("structureDownloadUrl", "/api/guide/" + guide.getId() + "/script/structure");
        }
        if (guide.isDataScriptReady()) {
            item.put("dataDownloadUrl", "/api/guide/" + guide.getId() + "/script/data");
        }
        if (guide.getExportedAt() != null) {
            item.put("finalDownloadUrl", "/api/guide/" + guide.getId() + "/final");
        }
        return item;
    }

    private static String modeLabel(MergeGuide.Mode mode) {
        if (mode == null) {
            return "-";
        }
        return switch (mode) {
            case COPY -> "创建新的备份库进行合并";
            case EXISTING -> "使用当前已有库进行合并";
            case HISTORY -> "使用历史比对结果进行合并";
        };
    }

    private static ResponseEntity<byte[]> textFile(String filename, String text) {
        byte[] bytes = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .header("Content-Disposition", attachmentName(filename))
                .header("X-Content-Type-Options", "nosniff")
                .body(bytes);
    }

    /** Content-Disposition 同时给 ASCII 回退与 UTF-8 中文名，兼容各浏览器。 */
    private static String attachmentName(String filename) {
        String safe = filename == null || filename.isBlank() ? "dbmerge-guide.sql" : filename;
        String ascii = safe.replaceAll("[^A-Za-z0-9._-]", "_");
        if (ascii.isBlank()) {
            ascii = "dbmerge-guide.sql";
        }
        String encoded = URLEncoder.encode(safe, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }
}
