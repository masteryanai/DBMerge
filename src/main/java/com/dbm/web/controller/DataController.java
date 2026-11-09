package com.dbm.web.controller;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.ddl.DataScriptService;
import com.dbm.ddl.DataSelection;
import com.dbm.diff.DataDiffer;
import com.dbm.diff.DataDiffLegacyGuard;
import com.dbm.diff.DataRowStore;
import com.dbm.diff.ParentTableClosureService;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.Job;
import com.dbm.domain.Profile;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDataDiff;
import com.dbm.metadata.SchemaCaptureService;
import com.dbm.metadata.TableName;
import com.dbm.safety.AuditService;
import com.dbm.safety.ConfirmationTokenService;
import com.dbm.safety.DatabaseGuard;
import com.dbm.service.JobManager;
import com.dbm.service.ScriptLibrary;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.ProfileRepository;
import com.dbm.sync.DataSyncService;
import com.dbm.sync.UniqueKeyConflictDetectionService;
import com.dbm.sync.UniqueKeyPrecheckResponse;
import com.dbm.sync.UniqueKeyPrecheckService;

import lombok.extern.slf4j.Slf4j;

/**
 * 数据差异比对：以「旧库 = 期望值」的方向，把旧库数据同步到新库（或导出补数据脚本）。
 *
 * <p>比对本身两边都只读；同步只写新库侧，且必须通过守卫与确认令牌。</p>
 */
@Slf4j
@Controller
public class DataController {

    private static final String OPERATION_SYNC = "DATA_SYNC";
    private static final int MAX_PAGE_SIZE = 500;

    private final ProfileRepository profiles;
    private final SchemaCaptureService captureService;
    private final DataDiffer differ;
    private final DataRowStore rowStore;
    private final DataScriptService scriptService;
    private final DataSyncService syncService;
    private final UniqueKeyPrecheckService precheckService;
    private final UniqueKeyConflictDetectionService conflictDetectionService;
    private final DataDiffRepository diffRepository;
    private final DatabaseGuard guard;
    private final ConfirmationTokenService tokens;
    private final AuditService audit;
    private final JobManager jobs;
    private final ScriptLibrary scripts;
    private final ParentTableClosureService parentClosure;

    public DataController(ProfileRepository profiles,
                          SchemaCaptureService captureService,
                          DataDiffer differ,
                          DataRowStore rowStore,
                          DataScriptService scriptService,
                          DataSyncService syncService,
                          UniqueKeyPrecheckService precheckService,
                          UniqueKeyConflictDetectionService conflictDetectionService,
                          DataDiffRepository diffRepository,
                          DatabaseGuard guard,
                          ConfirmationTokenService tokens,
                          AuditService audit,
                          JobManager jobs,
                          ScriptLibrary scripts,
                          ParentTableClosureService parentClosure) {
        this.profiles = profiles;
        this.captureService = captureService;
        this.differ = differ;
        this.rowStore = rowStore;
        this.scriptService = scriptService;
        this.syncService = syncService;
        this.precheckService = precheckService;
        this.conflictDetectionService = conflictDetectionService;
        this.diffRepository = diffRepository;
        this.guard = guard;
        this.tokens = tokens;
        this.audit = audit;
        this.jobs = jobs;
        this.scripts = scripts;
        this.parentClosure = parentClosure;
    }

    // ------------------------------------------------------------------ 页面

    @GetMapping("/data")
    public String page(Model model) {
        model.addAttribute("profiles", profiles.findAll());
        model.addAttribute("profileOptions", WebSupport.profileOptions(profiles.findAll()));
        model.addAttribute("breadcrumb", "数据比对");
        model.addAttribute("showSafetyBanner", true);
        return "data";
    }

    // ------------------------------------------------------------ 可选表清单

    /**
     * 两侧都存在、且都不是视图的表（视图不参与数据同步）。
     */
    @GetMapping("/api/data/tables")
    @ResponseBody
    public Map<String, Object> listTables(@RequestParam String oldProfileId,
                                          @RequestParam String newProfileId) throws SQLException {
        Profile oldProfile = profiles.findRequired(oldProfileId);
        Profile newProfile = profiles.findRequired(newProfileId);
        if (oldProfile.getId().equals(newProfile.getId())) {
            throw new IllegalArgumentException("旧库与新库不能是同一个连接配置。");
        }
        List<TableName> oldTables = captureService.listTables(oldProfile);
        List<TableName> newTables = captureService.listTables(newProfile);
        // 视图不参与数据比对：两侧都要过滤，否则新库独有的视图会被误报成「仅新库存在的表」。
        Map<String, TableName> newIndex = new LinkedHashMap<>();
        int viewSkipped = 0;
        int newCount = 0;
        for (TableName table : newTables) {
            if (isView(table)) {
                viewSkipped++;
                continue;
            }
            newCount++;
            newIndex.put(normalizeKey(table.key()), table);
        }
        List<Map<String, Object>> tables = new ArrayList<>();
        List<String> oldOnly = new ArrayList<>();
        int oldCount = 0;
        for (TableName table : oldTables) {
            if (isView(table)) {
                viewSkipped++;
                continue;
            }
            oldCount++;
            TableName counterpart = newIndex.remove(normalizeKey(table.key()));
            if (counterpart == null) {
                oldOnly.add(table.key());
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", counterpart.key());
            item.put("schema", counterpart.schema());
            item.put("name", counterpart.name());
            item.put("tableType", counterpart.type());
            tables.add(item);
        }
        List<String> newOnly = new ArrayList<>(newIndex.values().stream().map(TableName::key).toList());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("oldProfileName", oldProfile.displayName());
        result.put("newProfileName", newProfile.displayName());
        result.put("oldTableCount", oldCount);
        result.put("newTableCount", newCount);
        result.put("viewSkipped", viewSkipped);
        result.put("commonCount", tables.size());
        result.put("oldOnly", oldOnly);
        result.put("newOnly", newOnly);
        result.put("tables", tables);
        return result;
    }

    // ----------------------------------------------------------- 选表父表闭包

    /**
     * 计算「选表范围的父表闭包」：前端勾选子表后调用，把外键父表自动补入范围，
     * 避免合并时父表未同步导致 FK 冲突。
     */
    @PostMapping("/api/data/expand-scope")
    @ResponseBody
    public Map<String, Object> expandScope(@RequestBody Map<String, Object> body) {
        Profile profile = profiles.findRequired(require(body, "profileId"));
        List<String> tableKeys = WebSupport.strList(body, "tableKeys");
        ParentTableClosureService.Result expanded = parentClosure.expand(profile,
                tableKeys == null ? List.of() : tableKeys);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("supported", expanded.supported());
        result.put("tableKeys", expanded.tableKeys());
        result.put("added", expanded.added());
        return result;
    }

    // -------------------------------------------------------------- 发起比对

    @PostMapping("/api/data/diff")
    @ResponseBody
    public Map<String, Object> startDiff(@RequestBody(required = false) Map<String, Object> body) {
        Profile oldProfile = profiles.findRequired(require(body, "oldProfileId"));
        Profile newProfile = profiles.findRequired(require(body, "newProfileId"));
        if (oldProfile.getId().equals(newProfile.getId())) {
            throw new IllegalArgumentException("旧库与新库不能是同一个连接配置。");
        }
        List<String> requestedKeys = WebSupport.strList(body, "tableKeys");
        ParentTableClosureService.Result closure = (requestedKeys == null || requestedKeys.isEmpty())
                ? null : parentClosure.expand(newProfile, requestedKeys);
        final List<String> keys = closure == null ? null : closure.tableKeys();
        final List<String> addedParents = closure == null ? List.of() : closure.added();
        // 默认策略：仅创建/修改时间不同的表不参与合并，直接标记为忽略（可在「已忽略」里移出）
        boolean ignoreTimestampOnly = WebSupport.bool(body, "ignoreTimestampOnly", true);

        String title = "数据比对 · " + oldProfile.displayName() + " → " + newProfile.displayName()
                + (keys == null ? "（全部表）" : "（" + keys.size() + " 张表）");
        Job job = jobs.submit("DATA_DIFF", title, ctx -> {
            ctx.progress(0, 100, "读取两侧数据并逐表比对…");
            DataDiff diff = differ.compare(oldProfile, newProfile, keys,
                    new ProgressScaling(ctx, 0, 97));
            diff.setOldProfileId(oldProfile.getId());
            diff.setOldProfileName(oldProfile.displayName());
            diff.setNewProfileId(newProfile.getId());
            diff.setNewProfileName(newProfile.displayName());
            if (!addedParents.isEmpty()) {
                diff.getWarnings().add("已自动带入 " + addedParents.size()
                        + " 张外键父表，避免合并时父行缺失：" + String.join("、", addedParents));
            }
            long timestampOnlyIgnored = 0;
            if (ignoreTimestampOnly) {
                for (TableDataDiff table : diff.getTables()) {
                    if (table.isTimestampOnly() && !table.isIgnored()) {
                        table.setIgnored(true);
                        timestampOnlyIgnored++;
                    }
                }
                if (timestampOnlyIgnored > 0) {
                    diff.getWarnings().add("已按默认策略忽略 " + timestampOnlyIgnored
                            + " 张「仅创建/修改时间不同」的表（可在数据差异表的「已忽略」里移出）");
                }
            }
            diffRepository.save(diff);
            detectConflictsQuietly(newProfile, diff);
            ctx.attribute("tablesCompared", diff.getTablesCompared());
            ctx.attribute("tablesWithDiff", diff.getTablesWithDiff());
            ctx.attribute("totalInserted", diff.getTotalInserted());
            ctx.attribute("totalUpdated", diff.getTotalUpdated());
            ctx.attribute("totalDeleted", diff.getTotalDeleted());
            ctx.attribute("timestampOnlyIgnored", timestampOnlyIgnored);
            ctx.progress(100, 100, "数据比对完成");
            ctx.result(diff.getId());
        });
        audit.info("DATA_DIFF_START",
                oldProfile.displayName() + " → " + newProfile.displayName(),
                "job=" + job.getId() + " 表=" + (keys == null ? "全部" : String.join(",", keys))
                        + (addedParents.isEmpty() ? "" : "（自动带入父表 " + addedParents.size() + " 张）"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("jobId", job.getId());
        result.put("title", job.getTitle());
        return result;
    }

    // -------------------------------------------------------------- 历史结果

    @GetMapping("/api/data/diffs")
    @ResponseBody
    public List<Map<String, Object>> listDiffs() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (DataDiff diff : diffRepository.list()) {
            result.add(brief(diff));
        }
        return result;
    }

    @GetMapping("/api/data/diff/{id}")
    @ResponseBody
    public Map<String, Object> diffDetail(@PathVariable String id) {
        DataDiff diff = diffRepository.findRequired(id);
        Map<String, Object> result = brief(diff);
        List<Map<String, Object>> tables = new ArrayList<>();
        if (diff.getTables() != null) {
            for (TableDataDiff table : diff.getTables()) {
                tables.add(tableBrief(table));
            }
        }
        result.put("tables", tables);
        result.put("ignoredTables", countIgnored(diff));
        result.put("timestampOnlyTables", countTimestampOnly(diff));
        return result;
    }

    /** 批量把勾选的数据表加入「忽略表」：不参与导出脚本、同步与合并，状态持久化在该比对结果里。 */
    @PostMapping("/api/data/diff/{id}/tables/ignore")
    @ResponseBody
    public Map<String, Object> ignoreTables(@PathVariable String id,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return setTablesIgnored(id, body, true);
    }

    /** 把已忽略的数据表移出忽略表（恢复参与比对结果）。 */
    @PostMapping("/api/data/diff/{id}/tables/unignore")
    @ResponseBody
    public Map<String, Object> unignoreTables(@PathVariable String id,
                                              @RequestBody(required = false) Map<String, Object> body) {
        return setTablesIgnored(id, body, false);
    }

    private Map<String, Object> setTablesIgnored(String id, Map<String, Object> body, boolean ignored) {
        DataDiff diff = diffRepository.findRequired(id);
        List<String> keys = WebSupport.strList(body == null ? Map.of() : body, "tableKeys");
        if (keys == null || keys.isEmpty()) {
            throw new IllegalArgumentException("请先勾选要操作的数据表（tableKeys 不能为空）。");
        }
        java.util.Set<String> wanted = new java.util.LinkedHashSet<>();
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                wanted.add(key.trim());
            }
        }
        int changed = 0;
        if (diff.getTables() != null) {
            for (TableDataDiff table : diff.getTables()) {
                if (!wanted.contains(table.key()) || table.isIgnored() == ignored) {
                    continue;
                }
                table.setIgnored(ignored);
                changed++;
            }
        }
        if (changed > 0) {
            diffRepository.save(diff);
            audit.info(ignored ? "DATA_TABLE_IGNORE" : "DATA_TABLE_UNIGNORE", diff.getId(),
                    (ignored ? "忽略 " : "移出忽略 ") + changed + " 张表: " + String.join(", ", keys));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("ignored", ignored);
        result.put("changed", changed);
        result.put("ignoredTables", countIgnored(diff));
        return result;
    }

    private static long countTimestampOnly(DataDiff diff) {
        if (diff.getTables() == null) {
            return 0;
        }
        return diff.getTables().stream().filter(TableDataDiff::isTimestampOnly).count();
    }

    private static long countIgnored(DataDiff diff) {
        if (diff == null || diff.getTables() == null) {
            return 0;
        }
        return diff.getTables().stream().filter(TableDataDiff::isIgnored).count();
    }

    private static long countConflictTables(DataDiff diff) {
        if (diff == null || diff.getTables() == null) {
            return 0;
        }
        return diff.getTables().stream().filter(t -> t.getConflictRows() > 0).count();
    }

    private static long totalConflictRows(DataDiff diff) {
        if (diff == null || diff.getTables() == null) {
            return 0;
        }
        return diff.getTables().stream().mapToLong(TableDataDiff::getConflictRows).sum();
    }

    /** 分页读取某张表某一类差异的明细行。 */
    @GetMapping("/api/data/diff/{id}/rows")
    @ResponseBody
    public Map<String, Object> rows(@PathVariable String id,
                                    @RequestParam String table,
                                    @RequestParam(defaultValue = "INSERT") String change,
                                    @RequestParam(defaultValue = "0") int offset,
                                    @RequestParam(defaultValue = "50") int limit) {
        DataDiff diff = diffRepository.findRequired(id);
        TableDataDiff tableDiff = diff.table(table);
        if (tableDiff == null) {
            throw new IllegalArgumentException("比对结果中不存在表: " + table);
        }
        RowChangeType type = parseChange(change);
        int pageSize = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));
        int pageOffset = Math.max(0, offset);
        List<RowDiff> rows = rowStore.read(diff.getId(), tableDiff.key(), type, pageOffset, pageSize);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("tableKey", tableDiff.key());
        result.put("change", type);
        result.put("keyColumns", tableDiff.getKeyColumns());
        result.put("keySource", tableDiff.getKeySource());
        result.put("hasKey", tableDiff.isHasKey());
        result.put("total", countOf(tableDiff, type));
        result.put("offset", pageOffset);
        result.put("limit", pageSize);
        result.put("rows", rows);
        return result;
    }

    /** 流式导出某张表某一类差异的全部行明细（CSV，UTF-8 BOM）。 */
    @GetMapping("/api/data/diff/{id}/rows.csv")
    public void rowsCsv(@PathVariable String id,
                        @RequestParam String table,
                        @RequestParam(defaultValue = "INSERT") String change,
                        jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        DataDiff diff = diffRepository.findRequired(id);
        TableDataDiff tableDiff = diff.table(table);
        if (tableDiff == null) {
            throw new IllegalArgumentException("比对结果中不存在表: " + table);
        }
        RowChangeType type = parseChange(change);
        String base = tableDiff.key().replaceAll("[\\\\/:*?\"<>|]", "_");
        String fileName = base + "-" + type.name().toLowerCase(java.util.Locale.ROOT) + ".csv";
        response.setCharacterEncoding("UTF-8");
        response.setContentType("text/csv; charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''"
                + java.net.URLEncoder.encode(fileName, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20"));
        java.io.PrintWriter w = response.getWriter();
        w.write('\uFEFF');
        w.write("主键,字段,旧值,新值\r\n");
        long total = countOf(tableDiff, type);
        int page = 500;
        long offset = 0;
        while (offset < total) {
            List<RowDiff> rows = rowStore.read(diff.getId(), tableDiff.key(), type, (int) offset, page);
            if (rows == null || rows.isEmpty()) {
                break;
            }
            for (RowDiff row : rows) {
                String keyText = csvCell(row.keyDisplay());
                if (type == RowChangeType.INSERT) {
                    Map<String, String> map = row.getNewRow();
                    if (map == null || map.isEmpty()) {
                        map = row.getOldRow();
                    }
                    if (map != null) {
                        for (Map.Entry<String, String> e : map.entrySet()) {
                            w.write(keyText + "," + csvCell(e.getKey()) + ",," + csvCell(e.getValue()) + "\r\n");
                        }
                    }
                } else if (type == RowChangeType.DELETE) {
                    Map<String, String> map = row.getOldRow();
                    if (map == null || map.isEmpty()) {
                        map = row.getNewRow();
                    }
                    if (map != null) {
                        for (Map.Entry<String, String> e : map.entrySet()) {
                            w.write(keyText + "," + csvCell(e.getKey()) + "," + csvCell(e.getValue()) + ",\r\n");
                        }
                    }
                } else {
                    List<ColumnValueChange> changes = row.getChanges();
                    if (changes != null) {
                        for (ColumnValueChange c : changes) {
                            w.write(keyText + "," + csvCell(c.getColumn()) + "," + csvCell(c.getOldValue()) + "," + csvCell(c.getNewValue()) + "\r\n");
                        }
                    }
                }
            }
            offset += rows.size();
            if (rows.size() < page) {
                break;
            }
        }
        w.flush();
    }

    private static String csvCell(String v) {
        if (v == null) {
            return "";
        }
        return '"' + v.replace("\"", "\"\"") + '"';
    }

    // -------------------------------------------------------------- 生成脚本

    @PostMapping("/api/data/script")
    @ResponseBody
    public Map<String, Object> generateScript(@RequestBody(required = false) Map<String, Object> body) {
        DataDiff diff = diffRepository.findRequired(require(body, "diffId"));
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        DataSelection selection = WebSupport.dataSelection(body);

        DataDiffLegacyGuard.requireCurrent(diff);
        DbType dialect = WebSupport.dialect(body, target.getDbType());
        String targetDatabase = guard.resolveDatabaseName(target);
        String sourceDatabase = diff.getOldProfileName() == null ? "旧库" : diff.getOldProfileName();

        SqlScript script = scriptService.buildScript(diff, selection, dialect, targetDatabase,
                sourceDatabase);
        script.setId(null);
        script.setTitle("数据同步脚本 · " + sourceDatabase + " → " + targetDatabase);
        script.setGeneratedBy("DBMerge 1.0.0 / 数据比对");
        script.setTargetDatabase(targetDatabase);
        script.setSourceDatabase(sourceDatabase);
        scripts.save(script);

        audit.info("DATA_SCRIPT", targetDatabase,
                "script=" + script.getId() + " 语句数=" + script.getStatements().size());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("scriptId", script.getId());
        result.put("title", script.getTitle());
        result.put("dialect", script.getDialect());
        result.put("targetDatabase", targetDatabase);
        result.put("sourceDatabase", sourceDatabase);
        result.put("statementCount", script.getStatements().size());
        result.put("byKind", SchemaController.countByKind(script));
        result.put("byRisk", SchemaController.countByRisk(script));
        result.put("warnings", script.getWarnings());
        result.put("preview", SchemaController.statementPreviews(script, 100));
        result.put("downloadUrl", "/api/scripts/" + script.getId() + "/download");
        return result;
    }

    // ------------------------------------------------------------ 界面同步

    @PostMapping("/api/data/apply/prepare")
    @ResponseBody
    public Map<String, Object> prepareApply(@RequestBody(required = false) Map<String, Object> body) {
        DataDiff diff = diffRepository.findRequired(require(body, "diffId"));
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        DataSelection selection = WebSupport.dataSelection(body);

        DataDiffLegacyGuard.requireCurrent(diff);
        String database = guard.assertWritable(target, "数据同步");
        RowCounts counts = countRows(diff, selection);
        if (counts.total() == 0) {
            throw new IllegalArgumentException(
                    "按当前勾选范围没有需要同步的行变更（请确认已勾选表，并至少启用插入或更新）。");
        }
        String fingerprint = WebSupport.sha256(diff.getId(), target.getId(),
                canonicalSelection(selection));
        String token = tokens.issue(OPERATION_SYNC, target.getId(), fingerprint);

        List<String> warnings = new ArrayList<>();
        if (selection.isIncludeDeletes() && counts.deletes > 0) {
            warnings.add("已启用「删除多余行」同步：新库中多余的 " + counts.deletes
                    + " 行将被删除，属于高风险操作。");
        }
        if (counts.truncatedTables > 0) {
            warnings.add(counts.truncatedTables + " 张表受「每表最大行数」限制，仅会同步前 "
                    + selection.getMaxRowsPerTable() + " 行。");
        }
        if (diff.getWarnings() != null && !diff.getWarnings().isEmpty()) {
            warnings.addAll(diff.getWarnings());
        }
        audit.info("DATA_SYNC_PREPARE", database,
                "目标=" + target.getName() + " 插入=" + counts.inserts
                        + " 更新=" + counts.updates + " 删除=" + counts.deletes);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("token", token);
        result.put("ttlSeconds", tokens.ttlSeconds());
        result.put("diffId", diff.getId());
        result.put("targetProfileId", target.getId());
        result.put("targetProfileName", target.displayName());
        result.put("targetDatabase", database);
        result.put("dbType", target.getDbType());
        result.put("tableCount", counts.tables);
        result.put("inserts", counts.inserts);
        result.put("updates", counts.updates);
        result.put("deletes", counts.deletes);
        result.put("deletesEnabled", selection.isIncludeDeletes());
        result.put("highRisk", selection.isIncludeDeletes() && counts.deletes > 0);
        result.put("maxRowsPerTable", selection.getMaxRowsPerTable());
        result.put("warnings", warnings);
        return result;
    }

    /**
     * 同步前唯一键预检：只读待升级库，列出「待插入行的唯一键值在库里已存在」的表。
     * 尽力而为（有表数/行数/时间上限），结果用于提示，不阻止同步。
     */
    @PostMapping("/api/data/apply/precheck")
    @ResponseBody
    public Map<String, Object> precheckApply(@RequestBody(required = false) Map<String, Object> body) {
        DataDiff diff = diffRepository.findRequired(require(body, "diffId"));
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        DataSelection selection = WebSupport.dataSelection(body);
        DataDiffLegacyGuard.requireCurrent(diff);
        UniqueKeyPrecheckService.Report report = precheckService.precheck(target, diff, selection);

        Map<String, Object> result = UniqueKeyPrecheckResponse.toMap(report, true);
        audit.info("DATA_SYNC_PRECHECK", target.getId(),
                "diff=" + diff.getId() + " 候选=" + report.candidateTables()
                        + " 已检查=" + report.checkedTables() + " 冲突表=" + report.conflictTables());
        return result;
    }

    @PostMapping("/api/data/apply")
    @ResponseBody
    public Map<String, Object> apply(@RequestBody(required = false) Map<String, Object> body) {
        DataDiff diff = diffRepository.findRequired(require(body, "diffId"));
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        DataSelection selection = WebSupport.dataSelection(body);
        DataDiffLegacyGuard.requireCurrent(diff);
        RowCounts counts = countRows(diff, selection);
        if (counts.total() == 0) {
            throw new IllegalArgumentException("按当前勾选范围没有需要同步的行变更。");
        }
        String fingerprint = WebSupport.sha256(diff.getId(), target.getId(),
                canonicalSelection(selection));
        tokens.consume(WebSupport.str(body, "token"), OPERATION_SYNC, target.getId(), fingerprint);
        String database = guard.assertWritable(target, "数据同步");

        String title = "数据同步 · " + database;
        Job job = jobs.submit("DATA_SYNC", title, ctx -> {
            ctx.progress(0, 100, "开始同步数据（插入 " + counts.inserts + " / 更新 " + counts.updates
                    + " / 删除 " + counts.deletes + "）…");
            long affected = syncService.apply(target, diff, selection,
                    new ProgressScaling(ctx, 0, 99));
            ctx.attribute("affected", affected);
            ctx.attribute("targetDatabase", database);
            ctx.attribute("diffId", diff.getId());
            ctx.progress(100, 100, "数据同步完成，影响 " + affected + " 行");
            ctx.result(diff.getId());
        });
        audit.allowed("DATA_SYNC_EXECUTE", database,
                "job=" + job.getId() + " 插入=" + counts.inserts + " 更新=" + counts.updates
                        + " 删除=" + counts.deletes);
        log.info("已提交数据同步任务 {}，目标库 {}", job.getId(), database);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("jobId", job.getId());
        result.put("title", title);
        result.put("targetDatabase", database);
        return result;
    }

    // ------------------------------------------------- 唯一键冲突检测（issue #7）

    /** 手动重跑唯一键冲突检测（比对完成后会自动跑一次；这里供操作人员重检测）。 */
    @PostMapping("/api/data/diff/{id}/detect-conflicts")
    @ResponseBody
    public Map<String, Object> detectConflicts(@PathVariable String id) {
        DataDiff diff = diffRepository.findRequired(id);
        if (diff.getNewProfileId() == null || diff.getNewProfileId().isBlank()) {
            throw new IllegalArgumentException("该比对结果没有目标库信息，无法检测唯一键冲突。");
        }
        Profile target = profiles.findRequired(diff.getNewProfileId());
        UniqueKeyConflictDetectionService.Result result = conflictDetectionService.detect(target, diff);
        replaceConflictWarning(diff, result);
        diffRepository.save(diff);
        audit.info("DATA_CONFLICT_DETECT", diff.getId(), describeConflicts(result));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("candidateTables", result.candidateTables());
        body.put("checkedTables", result.checkedTables());
        body.put("conflictTables", result.tablesWithConflicts());
        body.put("conflictRows", result.conflictRows());
        body.put("skippedTables", result.skippedTables());
        body.put("truncated", result.truncated());
        body.put("warnings", diff.getWarnings());
        return body;
    }

    /** 比对完成后自动检测；检测失败只写 warning，不影响比对结果可用性。 */
    private void detectConflictsQuietly(Profile target, DataDiff diff) {
        try {
            UniqueKeyConflictDetectionService.Result result = conflictDetectionService.detect(target, diff);
            replaceConflictWarning(diff, result);
            diffRepository.save(diff);
        } catch (RuntimeException ex) {
            log.warn("数据比对后唯一键冲突检测失败：{}", ex.toString());
            replaceConflictWarning(diff, null, "唯一键冲突检测未完成：" + ex.getMessage());
            diffRepository.save(diff);
        }
    }

    private static void replaceConflictWarning(DataDiff diff,
                                               UniqueKeyConflictDetectionService.Result result) {
        replaceConflictWarning(diff, result, null);
    }

    private static void replaceConflictWarning(DataDiff diff,
                                               UniqueKeyConflictDetectionService.Result result,
                                               String override) {
        if (diff.getWarnings() == null) {
            diff.setWarnings(new ArrayList<>());
        }
        diff.getWarnings().removeIf(w -> w != null && w.startsWith("唯一键冲突检测："));
        if (override != null) {
            diff.getWarnings().add(override);
            return;
        }
        if (result != null && (result.tablesWithConflicts() > 0 || !result.skippedTables().isEmpty())) {
            diff.getWarnings().add(describeConflicts(result));
        }
    }

    static String describeConflicts(UniqueKeyConflictDetectionService.Result result) {
        StringBuilder sb = new StringBuilder("唯一键冲突检测：候选 ")
                .append(result.candidateTables()).append(" 张，检出 ")
                .append(result.tablesWithConflicts()).append(" 张表 / ")
                .append(result.conflictRows()).append(" 行待插入冲突");
        if (result.truncated()) {
            sb.append("（部分表超时或读取失败）");
        }
        if (!result.skippedTables().isEmpty()) {
            sb.append("；跳过：").append(String.join("、", result.skippedTables()));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 辅助

    static Map<String, Object> brief(DataDiff diff) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", diff.getId());
        result.put("createdAt", diff.getCreatedAt());
        result.put("durationMs", diff.getDurationMs());
        result.put("oldProfileId", diff.getOldProfileId());
        result.put("oldProfileName", diff.getOldProfileName());
        result.put("newProfileId", diff.getNewProfileId());
        result.put("newProfileName", diff.getNewProfileName());
        result.put("tablesCompared", diff.getTablesCompared());
        result.put("tablesWithDiff", diff.getTablesWithDiff());
        result.put("totalInserted", diff.getTotalInserted());
        result.put("totalUpdated", diff.getTotalUpdated());
        result.put("totalDeleted", diff.getTotalDeleted());
        result.put("hasChanges", diff.hasChanges());
        result.put("matchMode", diff.getMatchMode());
        result.put("ignoredTables", countIgnored(diff));
        result.put("timestampOnlyTables", countTimestampOnly(diff));
        result.put("conflictTables", countConflictTables(diff));
        result.put("conflictRows", totalConflictRows(diff));
        result.put("warnings", diff.getWarnings());
        result.put("storageDir", diff.getStorageDir());
        return result;
    }

    static Map<String, Object> tableBrief(TableDataDiff table) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", table.key());
        result.put("schema", table.getSchema());
        result.put("name", table.getName());
        result.put("tableType", table.getTableType());
        result.put("keyColumns", table.getKeyColumns());
        result.put("keySource", table.getKeySource());
        result.put("hasKey", table.isHasKey());
        result.put("matchMode", table.getMatchMode());
        result.put("matchIndex", table.getMatchIndexName());
        result.put("matchColumns", table.getMatchColumns() == null ? List.of() : table.getMatchColumns());
        result.put("identityPk", table.isIdentityPk());
        result.put("oldRowCount", table.getOldRowCount());
        result.put("newRowCount", table.getNewRowCount());
        result.put("inserted", table.getInserted());
        result.put("updated", table.getUpdated());
        result.put("deleted", table.getDeleted());
        result.put("unchanged", table.getUnchanged());
        result.put("durationMs", table.getDurationMs());
        result.put("truncated", table.isTruncated());
        result.put("error", table.getError());
        result.put("hasDiff", table.hasDiff());
        result.put("ignored", table.isIgnored());
        result.put("timestampOnly", table.isTimestampOnly());
        result.put("updatedColumns", table.getUpdatedColumns());
        result.put("conflictRows", table.getConflictRows());
        result.put("conflicts", table.getConflicts() == null ? List.of() : table.getConflicts());
        return result;
    }

    private static long countOf(TableDataDiff table, RowChangeType type) {
        return switch (type) {
            case INSERT -> table.getInserted();
            case UPDATE -> table.getUpdated();
            case DELETE -> table.getDeleted();
            case UNCHANGED -> table.getUnchanged();
        };
    }

    private static RowChangeType parseChange(String value) {
        if (value == null || value.isBlank()) {
            return RowChangeType.INSERT;
        }
        String normalized = value.strip().toUpperCase(Locale.ROOT);
        try {
            return RowChangeType.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的差异类型: " + value);
        }
    }

    private static String normalizeKey(String key) {
        return key == null ? "" : key.toLowerCase(Locale.ROOT);
    }

    private static boolean isView(TableName table) {
        String type = table.type() == null ? "" : table.type().toUpperCase(Locale.ROOT);
        return type.contains("VIEW");
    }

    private static String require(Map<String, Object> body, String key) {
        String value = WebSupport.str(body, key);
        if (value == null) {
            throw new IllegalArgumentException("缺少参数: " + key);
        }
        return value;
    }

    private static String canonicalSelection(DataSelection selection) {
        List<String> keys = selection.getTableKeys() == null
                ? List.of() : new ArrayList<>(selection.getTableKeys());
        Collections.sort(keys);
        return "inserts=" + selection.isIncludeInserts()
                + "|updates=" + selection.isIncludeUpdates()
                + "|deletes=" + selection.isIncludeDeletes()
                + "|cap=" + selection.getMaxRowsPerTable()
                + "|tables=" + String.join(",", keys);
    }

    private RowCounts countRows(DataDiff diff, DataSelection selection) {
        RowCounts counts = new RowCounts();
        if (diff.getTables() == null) {
            return counts;
        }
        int cap = selection.getMaxRowsPerTable();
        for (TableDataDiff table : diff.getTables()) {
            // 选择器自身负责判断：空 tableKeys 表示「全部有差异的表」；已忽略的表不参与执行
            if (table.isIgnored() || !selection.tableSelected(table.key())) {
                continue;
            }
            counts.tables++;
            if (selection.isIncludeInserts()) {
                counts.inserts += capped(table.getInserted(), cap);
            }
            if (selection.isIncludeUpdates()) {
                counts.updates += capped(table.getUpdated(), cap);
            }
            if (selection.isIncludeDeletes()) {
                counts.deletes += capped(table.getDeleted(), cap);
            }
            if (cap > 0 && (table.getInserted() > cap || table.getUpdated() > cap
                    || table.getDeleted() > cap)) {
                counts.truncatedTables++;
            }
        }
        return counts;
    }

    private static long capped(long value, int cap) {
        if (value <= 0) {
            return 0;
        }
        return cap > 0 ? Math.min(value, cap) : value;
    }

    private static final class RowCounts {
        private int tables;
        private long inserts;
        private long updates;
        private long deletes;
        private int truncatedTables;

        private long total() {
            return inserts + updates + deletes;
        }
    }
}
