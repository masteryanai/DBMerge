package com.dbm.web.controller;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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

import com.dbm.ddl.SchemaScriptService;
import com.dbm.ddl.SchemaSelection;
import com.dbm.diff.SchemaDiffer;
import com.dbm.domain.ChangeType;
import com.dbm.domain.ColumnDiff;
import com.dbm.domain.ConstraintDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.DiffSummary;
import com.dbm.domain.IndexDiff;
import com.dbm.domain.Job;
import com.dbm.domain.Profile;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SchemaSnapshot;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDiff;
import com.dbm.metadata.SchemaCaptureService;
import com.dbm.safety.AuditService;
import com.dbm.safety.ConfirmationTokenService;
import com.dbm.safety.DatabaseGuard;
import com.dbm.service.JobManager;
import com.dbm.service.ScriptLibrary;
import com.dbm.store.ProfileRepository;
import com.dbm.store.SchemaDiffRepository;
import com.dbm.sync.SchemaSyncService;

import lombok.extern.slf4j.Slf4j;

/**
 * 表结构比对：读取两侧结构 → 计算差异 → 页面勾选 → 导出脚本或界面直接执行。
 *
 * <p>所有「写」的动作都必须先通过 {@link DatabaseGuard} 与一次性确认令牌，
 * 源库（旧库）在任何路径上都是只读的。</p>
 */
@Slf4j
@Controller
public class SchemaController {

    private static final String OPERATION_SYNC = "SCHEMA_SYNC";

    private final ProfileRepository profiles;
    private final SchemaCaptureService captureService;
    private final SchemaDiffer differ;
    private final SchemaScriptService scriptService;
    private final SchemaSyncService syncService;
    private final SchemaDiffRepository diffRepository;
    private final DatabaseGuard guard;
    private final ConfirmationTokenService tokens;
    private final AuditService audit;
    private final JobManager jobs;
    private final ScriptLibrary scripts;

    public SchemaController(ProfileRepository profiles,
                            SchemaCaptureService captureService,
                            SchemaDiffer differ,
                            SchemaScriptService scriptService,
                            SchemaSyncService syncService,
                            SchemaDiffRepository diffRepository,
                            DatabaseGuard guard,
                            ConfirmationTokenService tokens,
                            AuditService audit,
                            JobManager jobs,
                            ScriptLibrary scripts) {
        this.profiles = profiles;
        this.captureService = captureService;
        this.differ = differ;
        this.scriptService = scriptService;
        this.syncService = syncService;
        this.diffRepository = diffRepository;
        this.guard = guard;
        this.tokens = tokens;
        this.audit = audit;
        this.jobs = jobs;
        this.scripts = scripts;
    }

    // ------------------------------------------------------------------ 页面

    @GetMapping("/schema")
    public String page(Model model) {
        model.addAttribute("profiles", profiles.findAll());
        model.addAttribute("profileOptions", WebSupport.profileOptions(profiles.findAll()));
        model.addAttribute("breadcrumb", "表结构比对");
        model.addAttribute("showSafetyBanner", true);
        return "schema";
    }

    // -------------------------------------------------------------- 发起比对

    @PostMapping("/api/schema/diff")
    @ResponseBody
    public Map<String, Object> startDiff(@RequestBody(required = false) Map<String, Object> body) {
        Profile oldProfile = profiles.findRequired(require(body, "oldProfileId"));
        Profile newProfile = profiles.findRequired(require(body, "newProfileId"));
        requireDifferentProfiles(oldProfile, newProfile);

        String title = "表结构比对 · " + oldProfile.displayName() + " → " + newProfile.displayName();
        Job job = jobs.submit("SCHEMA_DIFF", title, ctx -> {
            ctx.progress(0, 100, "读取旧数据库结构…");
            SchemaSnapshot oldSnapshot = captureService.capture(oldProfile,
                    new ProgressScaling(ctx, 0, 45));
            ctx.checkCancelled();

            ctx.progress(45, 100, "读取新数据库结构…");
            SchemaSnapshot newSnapshot = captureService.capture(newProfile,
                    new ProgressScaling(ctx, 45, 45));
            ctx.checkCancelled();

            ctx.progress(93, 100, "计算差异…");
            SchemaDiff diff = differ.compare(oldSnapshot, newSnapshot,
                    new ProgressScaling(ctx, 93, 7));
            diff.setOldProfileId(oldProfile.getId());
            diff.setOldProfileName(oldProfile.displayName());
            diff.setNewProfileId(newProfile.getId());
            diff.setNewProfileName(newProfile.displayName());

            diffRepository.save(diff);

            ctx.attribute("tablesCompared", diff.getSummary() == null
                    ? 0 : diff.getSummary().getTablesCompared());
            ctx.attribute("totalChanges", diff.getSummary() == null
                    ? 0 : diff.getSummary().totalChanges());
            ctx.log("比对完成，共 " + (diff.getTables() == null ? 0 : diff.getTables().size())
                    + " 张表，差异 " + (diff.getSummary() == null ? 0 : diff.getSummary().totalChanges())
                    + " 项");
            ctx.progress(100, 100, "比对完成");
            ctx.result(diff.getId());
        });

        audit.info("SCHEMA_DIFF_START", oldProfile.displayName() + " → " + newProfile.displayName(),
                "job=" + job.getId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("jobId", job.getId());
        result.put("title", job.getTitle());
        return result;
    }

    // -------------------------------------------------------------- 历史结果

    @GetMapping("/api/schema/diffs")
    @ResponseBody
    public List<Map<String, Object>> listDiffs() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (SchemaDiff diff : diffRepository.list()) {
            result.add(brief(diff));
        }
        return result;
    }

    @GetMapping("/api/schema/diff/{id}")
    @ResponseBody
    public Map<String, Object> diffDetail(@PathVariable String id) {
        SchemaDiff diff = diffRepository.findRequired(id);
        Map<String, Object> result = brief(diff);
        List<Map<String, Object>> tables = new ArrayList<>();
        if (diff.getTables() != null) {
            for (TableDiff table : diff.getTables()) {
                tables.add(tableBrief(table));
            }
        }
        result.put("tables", tables);
        return result;
    }

    @GetMapping("/api/schema/diff/{id}/table")
    @ResponseBody
    public TableDiff tableDetail(@PathVariable String id, @RequestParam String key) {
        SchemaDiff diff = diffRepository.findRequired(id);
        TableDiff table = diff.table(key);
        if (table == null) {
            throw new IllegalArgumentException("比对结果中不存在表: " + key);
        }
        return table;
    }

    // -------------------------------------------------------------- 生成脚本

    @PostMapping("/api/schema/script")
    @ResponseBody
    public Map<String, Object> generateScript(@RequestBody(required = false) Map<String, Object> body) {
        SchemaDiff diff = diffRepository.findRequired(require(body, "diffId"));
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        SchemaSelection selection = WebSupport.schemaSelection(body);
        requireTablesSelected(selection);

        DbType dialect = resolveDialect(body, target);
        String targetDatabase = guard.resolveDatabaseName(target);
        String sourceDatabase = sourceDatabase(diff);

        SqlScript script = scriptService.buildScript(diff, selection, dialect, targetDatabase,
                sourceDatabase);
        script.setId(null);
        script.setTitle("表结构变更脚本 · " + sourceLabel(diff) + " → " + targetDatabase);
        script.setGeneratedBy("DBMerge 1.0.0 / 表结构比对");
        script.setTargetDatabase(targetDatabase);
        script.setSourceDatabase(sourceDatabase);
        scripts.save(script);

        audit.info("SCHEMA_SCRIPT", targetDatabase,
                "script=" + script.getId() + " 语句数=" + script.getStatements().size());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("scriptId", script.getId());
        result.put("title", script.getTitle());
        result.put("dialect", script.getDialect());
        result.put("targetDatabase", targetDatabase);
        result.put("sourceDatabase", sourceDatabase);
        result.put("statementCount", script.getStatements().size());
        result.put("byKind", countByKind(script));
        result.put("byRisk", countByRisk(script));
        result.put("warnings", script.getWarnings());
        result.put("preview", statementPreviews(script, 100));
        result.put("downloadUrl", "/api/scripts/" + script.getId() + "/download");
        return result;
    }

    // ------------------------------------------------------------ 界面执行

    @PostMapping("/api/schema/apply/prepare")
    @ResponseBody
    public Map<String, Object> prepareApply(@RequestBody(required = false) Map<String, Object> body) {
        SchemaDiff diff = diffRepository.findRequired(require(body, "diffId"));
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        SchemaSelection selection = WebSupport.schemaSelection(body);
        requireTablesSelected(selection);

        String database = guard.assertWritable(target, "表结构同步");
        List<SqlStatement> statements = scriptService.planStatements(diff, selection, target.getDbType());
        if (statements.isEmpty()) {
            throw emptyPlanError(diff, selection, target.getDbType());
        }
        List<String> sqls = statements.stream().map(SqlStatement::getSql).toList();
        String fingerprint = WebSupport.statementsFingerprint(sqls);
        String token = tokens.issue(OPERATION_SYNC, target.getId(), fingerprint);

        audit.info("SCHEMA_SYNC_PREPARE", database,
                "目标=" + target.getName() + " 语句数=" + statements.size());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("token", token);
        result.put("ttlSeconds", tokens.ttlSeconds());
        result.put("diffId", diff.getId());
        result.put("targetProfileId", target.getId());
        result.put("targetProfileName", target.displayName());
        result.put("targetDatabase", database);
        result.put("dbType", target.getDbType());
        result.put("statementCount", statements.size());
        result.put("highRiskCount", statements.stream()
                .filter(s -> s.getRisk() == SqlStatement.Risk.HIGH).count());
        result.put("byKind", countByKind(statements));
        result.put("byRisk", countByRisk(statements));
        result.put("statements", statementPreviews(statements, 60));
        result.put("warnings", scriptService.summarize(diff, selection, target.getDbType()).warnings());
        return result;
    }

    @PostMapping("/api/schema/apply")
    @ResponseBody
    public Map<String, Object> apply(@RequestBody(required = false) Map<String, Object> body) {
        SchemaDiff diff = diffRepository.findRequired(require(body, "diffId"));
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        SchemaSelection selection = WebSupport.schemaSelection(body);
        requireTablesSelected(selection);

        List<SqlStatement> statements = scriptService.planStatements(diff, selection, target.getDbType());
        if (statements.isEmpty()) {
            throw emptyPlanError(diff, selection, target.getDbType());
        }
        String fingerprint = WebSupport.statementsFingerprint(
                statements.stream().map(SqlStatement::getSql).toList());
        tokens.consume(WebSupport.str(body, "token"), OPERATION_SYNC, target.getId(), fingerprint);
        String database = guard.assertWritable(target, "表结构同步");

        String title = "表结构同步 · " + database;
        Job job = jobs.submit("SCHEMA_SYNC", title, ctx -> {
            ctx.progress(0, statements.size(), "开始执行结构同步（" + statements.size() + " 条语句）…");
            int executed = syncService.apply(target, statements, ctx);
            ctx.attribute("executed", executed);
            ctx.attribute("targetDatabase", database);
            ctx.attribute("diffId", diff.getId());
            ctx.progress(statements.size(), statements.size(),
                    "结构同步完成，共执行 " + executed + " 条语句");
            ctx.result(diff.getId());
        });
        audit.allowed("SCHEMA_SYNC_EXECUTE", database,
                "job=" + job.getId() + " 语句数=" + statements.size());
        log.info("已提交表结构同步任务 {}，目标库 {}", job.getId(), database);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("jobId", job.getId());
        result.put("title", title);
        result.put("targetDatabase", database);
        return result;
    }

    // ------------------------------------------------------------ 脚本库通用

    @GetMapping("/api/scripts")
    @ResponseBody
    public List<Map<String, Object>> listScripts() {
        return scripts.list();
    }

    @GetMapping("/api/scripts/{id}")
    @ResponseBody
    public Map<String, Object> scriptDetail(@PathVariable String id,
                                            @RequestParam(defaultValue = "300") int limit) {
        SqlScript script = scripts.loadRequired(id);
        List<SqlStatement> statements = script.getStatements() == null
                ? List.of() : script.getStatements();
        int capped = Math.max(1, Math.min(limit, 5000));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", script.getId());
        result.put("kind", script.getKind());
        result.put("dialect", script.getDialect());
        result.put("title", script.getTitle());
        result.put("createdAt", script.getCreatedAt());
        result.put("sourceDatabase", script.getSourceDatabase());
        result.put("targetDatabase", script.getTargetDatabase());
        result.put("statementCount", statements.size());
        result.put("byKind", countByKind(statements));
        result.put("byRisk", countByRisk(statements));
        result.put("warnings", script.getWarnings());
        result.put("truncated", statements.size() > capped);
        result.put("statements", statementPreviews(statements, capped));
        result.put("downloadUrl", "/api/scripts/" + script.getId() + "/download");
        return result;
    }

    @GetMapping("/api/scripts/{id}/download")
    public ResponseEntity<byte[]> downloadScript(@PathVariable String id) {
        String text = scripts.text(id);
        if (text == null) {
            throw new IllegalArgumentException("脚本不存在: " + id);
        }
        String fileName = "dbmerge-" + id + ".sql";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + fileName + "\"")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(text.getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------- 辅助

    static Map<String, Object> brief(SchemaDiff diff) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", diff.getId());
        result.put("createdAt", diff.getCreatedAt());
        result.put("durationMs", diff.getDurationMs());
        result.put("oldProfileId", diff.getOldProfileId());
        result.put("oldProfileName", diff.getOldProfileName());
        result.put("newProfileId", diff.getNewProfileId());
        result.put("newProfileName", diff.getNewProfileName());
        DiffSummary summary = diff.getSummary();
        result.put("summary", summary);
        result.put("totalChanges", summary == null ? 0 : summary.totalChanges());
        result.put("hasChanges", summary != null && summary.hasChanges());
        result.put("warnings", diff.getWarnings());
        result.put("tableCount", diff.getTables() == null ? 0 : diff.getTables().size());
        return result;
    }

    static Map<String, Object> tableBrief(TableDiff table) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", table.key());
        result.put("schema", table.getSchema());
        result.put("name", table.getName());
        result.put("tableType", table.getTableType());
        result.put("change", table.getChange());
        result.put("changeCount", table.changeCount());
        result.put("hasBreakingChange", table.hasBreakingChange());
        result.put("oldRowCount", table.getOldRowCount());
        result.put("newRowCount", table.getNewRowCount());
        result.put("columns", counters(table.getColumns()));
        result.put("indexes", counters(table.getIndexes()));
        result.put("constraints", counters(table.getConstraints()));
        return result;
    }

    private static Map<String, Object> counters(List<? extends Object> diffs) {
        Map<String, Object> result = new LinkedHashMap<>();
        int added = 0;
        int removed = 0;
        int modified = 0;
        if (diffs != null) {
            for (Object item : diffs) {
                ChangeType change;
                if (item instanceof ColumnDiff column) {
                    change = column.getChange();
                } else if (item instanceof IndexDiff index) {
                    change = index.getChange();
                } else if (item instanceof ConstraintDiff constraint) {
                    change = constraint.getChange();
                } else {
                    continue;
                }
                if (change == ChangeType.ADDED) {
                    added++;
                } else if (change == ChangeType.REMOVED) {
                    removed++;
                } else if (change == ChangeType.MODIFIED) {
                    modified++;
                }
            }
        }
        result.put("added", added);
        result.put("removed", removed);
        result.put("modified", modified);
        return result;
    }

    static Map<String, Object> countByKind(SqlScript script) {
        return countByKind(script.getStatements());
    }

    static Map<String, Object> countByKind(List<SqlStatement> statements) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (SqlStatement.Kind kind : SqlStatement.Kind.values()) {
            result.put(kind.name(), 0);
        }
        if (statements != null) {
            for (SqlStatement statement : statements) {
                if (statement.getKind() != null) {
                    String key = statement.getKind().name();
                    result.put(key, ((Number) result.getOrDefault(key, 0)).intValue() + 1);
                }
            }
        }
        return result;
    }

    static Map<String, Object> countByRisk(SqlScript script) {
        return countByRisk(script.getStatements());
    }

    static Map<String, Object> countByRisk(List<SqlStatement> statements) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (SqlStatement.Risk risk : SqlStatement.Risk.values()) {
            result.put(risk.name(), 0);
        }
        if (statements != null) {
            for (SqlStatement statement : statements) {
                if (statement.getRisk() != null) {
                    String key = statement.getRisk().name();
                    result.put(key, ((Number) result.getOrDefault(key, 0)).intValue() + 1);
                }
            }
        }
        return result;
    }

    /** 语句预览：只截取前若干条，避免超大脚本把响应撑爆。 */
    static List<Map<String, Object>> statementPreviews(SqlScript script, int limit) {
        return statementPreviews(script.getStatements(), limit);
    }

    static List<Map<String, Object>> statementPreviews(List<SqlStatement> statements, int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (statements == null) {
            return result;
        }
        int count = 0;
        for (SqlStatement statement : statements) {
            if (count >= limit) {
                break;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("index", count + 1);
            item.put("target", statement.targetDisplay());
            item.put("kind", statement.getKind());
            item.put("risk", statement.getRisk());
            item.put("section", statement.getSection());
            item.put("description", statement.getDescription());
            item.put("sql", statement.getSql());
            item.put("enabled", statement.isEnabled());
            result.add(item);
            count++;
        }
        return result;
    }

    private static void requireTablesSelected(SchemaSelection selection) {
        if (selection.getTables() == null || selection.getTables().isEmpty()) {
            throw new IllegalArgumentException("请先勾选要处理的表。");
        }
    }

    /**
     * 空计划错误：把被跳过的原因（开关门控造成的 skip）拼进提示，
     * 避免用户只看到「没有可执行的变更语句」却不知道是哪个开关把变更挡掉了。
     */
    private IllegalArgumentException emptyPlanError(SchemaDiff diff, SchemaSelection selection, DbType dbType) {
        StringBuilder message = new StringBuilder("按当前勾选范围没有可执行的变更语句。");
        List<String> warnings = scriptService.summarize(diff, selection, dbType).warnings();
        if (warnings != null && !warnings.isEmpty()) {
            message.append("以下变更被跳过：");
            int limit = Math.min(3, warnings.size());
            for (int i = 0; i < limit; i++) {
                if (i > 0) {
                    message.append("；");
                }
                message.append(warnings.get(i));
            }
            if (warnings.size() > limit) {
                message.append("；等 ").append(warnings.size()).append(" 条提示");
            }
        } else {
            message.append("请确认勾选的表里确实包含需要变更的对象。");
        }
        return new IllegalArgumentException(message.toString());
    }

    private static void requireDifferentProfiles(Profile oldProfile, Profile newProfile) {
        if (oldProfile.getId() != null && oldProfile.getId().equals(newProfile.getId())) {
            throw new IllegalArgumentException("旧库与新库不能是同一个连接配置。");
        }
    }

    private static String require(Map<String, Object> body, String key) {
        String value = WebSupport.str(body, key);
        if (value == null) {
            throw new IllegalArgumentException("缺少参数: " + key);
        }
        return value;
    }

    private static String sourceLabel(SchemaDiff diff) {
        return diff.getOldProfileName() == null ? "旧库" : diff.getOldProfileName();
    }

    private static String sourceDatabase(SchemaDiff diff) {
        return sourceLabel(diff);
    }

    private DbType resolveDialect(Map<String, Object> body, Profile target) {
        String override = WebSupport.str(body, "dialect");
        if (override == null) {
            return target.getDbType();
        }
        String normalized = override.strip().toUpperCase(Locale.ROOT).replace("_", "");
        if ("SQLSERVER".equals(normalized) || "MSSQL".equals(normalized)) {
            return DbType.SQLSERVER;
        }
        if ("POSTGRES".equals(normalized) || "PGSQL".equals(normalized)) {
            return DbType.POSTGRESQL;
        }
        try {
            return DbType.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的数据库类型: " + override);
        }
    }
}
