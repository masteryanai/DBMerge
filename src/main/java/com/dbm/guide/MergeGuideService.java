package com.dbm.guide;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.dbm.ddl.DataScriptService;
import com.dbm.ddl.DataSelection;
import com.dbm.ddl.SchemaScriptService;
import com.dbm.ddl.SchemaSelection;
import com.dbm.domain.ChangeType;
import com.dbm.diff.DataDiffLegacyGuard;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.MergeGuide;
import com.dbm.domain.MergeRun;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDiff;
import com.dbm.safety.DatabaseGuard;
import com.dbm.safety.AuditService;
import com.dbm.service.ProgressSink;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.MergeGuideRepository;
import com.dbm.store.MergeRunRepository;
import com.dbm.store.ProfileRepository;
import com.dbm.store.SchemaDiffRepository;
import com.dbm.sync.DataSyncService;
import com.dbm.sync.SchemaSyncService;
import com.dbm.sync.UniqueKeyConflictDetectionService;
import com.dbm.sync.UniqueKeyPrecheckResponse;
import com.dbm.sync.UniqueKeyPrecheckService;

/**
 * 「合并引导」的主流程：准备库 → 结构合并 → 数据合并 → 整体导出。
 *
 * <p>安全约束：所有写入只发生在待升级库（必须是非受保护的「旧库副本」可写连接），
 * 基准库与正式旧库永远只读。脚本每一步都会保存到 {@code data/guides/<id>/}，
 * 最终导出时拼成一份「结构合并 + 数据合并」的完整脚本。</p>
 */
@Service
public class MergeGuideService {

    private static final Logger log = LoggerFactory.getLogger(MergeGuideService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final String STRUCTURE_SCRIPT = "structure.sql";
    private static final String DATA_SCRIPT = "data.sql";
    private static final String FINAL_SCRIPT = "final.sql";

    private final MergeGuideRepository guides;
    private final ProfileRepository profiles;
    private final SchemaDiffRepository schemaDiffs;
    private final DataDiffRepository dataDiffs;
    private final MergeRunRepository mergeRuns;
    private final SchemaScriptService schemaScripts;
    private final DataScriptService dataScripts;
    private final SchemaSyncService schemaSync;
    private final DataSyncService dataSync;
    private final DatabaseGuard guard;
    private final AuditService audit;
    private final UniqueKeyPrecheckService precheckService;
    private final UniqueKeyConflictDetectionService uniqueKeyDetection;
    private final ConflictAdjudicationService conflictAdjudication;

    public MergeGuideService(MergeGuideRepository guides,
                             ProfileRepository profiles,
                             SchemaDiffRepository schemaDiffs,
                             DataDiffRepository dataDiffs,
                             MergeRunRepository mergeRuns,
                             SchemaScriptService schemaScripts,
                             DataScriptService dataScripts,
                             SchemaSyncService schemaSync,
                             DataSyncService dataSync,
                             DatabaseGuard guard,
                             AuditService audit,
                             UniqueKeyPrecheckService precheckService,
                             UniqueKeyConflictDetectionService uniqueKeyDetection,
                             ConflictAdjudicationService conflictAdjudication) {
        this.guides = guides;
        this.profiles = profiles;
        this.schemaDiffs = schemaDiffs;
        this.dataDiffs = dataDiffs;
        this.mergeRuns = mergeRuns;
        this.schemaScripts = schemaScripts;
        this.dataScripts = dataScripts;
        this.schemaSync = schemaSync;
        this.dataSync = dataSync;
        this.guard = guard;
        this.audit = audit;
        this.precheckService = precheckService;
        this.uniqueKeyDetection = uniqueKeyDetection;
        this.conflictAdjudication = conflictAdjudication;
    }

    // ------------------------------------------------------------------ 会话

    public MergeGuide create(MergeGuide.Mode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("请选择合并方式。");
        }
        Instant now = Instant.now();
        MergeGuide guide = MergeGuide.builder()
                .id("mg" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                .mode(mode)
                .stage(MergeGuide.Stage.PREPARE)
                .createdAt(now)
                .updatedAt(now)
                .timeline(new ArrayList<>(List.of("创建合并引导会话（方式：" + modeLabel(mode) + "）")))
                .build();
        guides.save(guide);
        audit.info("GUIDE_CREATE", guide.getId(), "方式=" + mode);
        return guide;
    }

    /**
     * 回退到指定阶段：作废该阶段之后的比对结果与脚本，并清空最终脚本状态。
     * 调用方负责在回退后重新触发比对（结构/数据），确保不使用过期结果。
     */
    public MergeGuide back(String id, String stageText) {
        MergeGuide guide = guides.findRequired(id);
        if (stageText == null || stageText.isBlank()) {
            throw new IllegalArgumentException("请选择要回退到的步骤。");
        }
        MergeGuide.Stage target;
        try {
            target = MergeGuide.Stage.valueOf(stageText.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知步骤：" + stageText);
        }
        if (target == MergeGuide.Stage.PREPARE) {
            throw new IllegalArgumentException("只能回退到「结构合并」或「数据合并」；如需更换数据库请新建合并引导。");
        }
        MergeGuide.Stage current = guide.getStage() == null ? MergeGuide.Stage.PREPARE : guide.getStage();
        if (target.ordinal() >= current.ordinal()) {
            throw new IllegalArgumentException("只能回退到当前步骤之前的步骤。");
        }
        if (target.ordinal() <= MergeGuide.Stage.STRUCTURE.ordinal()) {
            guide.setSchemaDiffId(null);
            guide.setSchemaStatementCount(null);
            guide.setSchemaHighRiskCount(null);
            guide.setSchemaScriptReady(false);
            guide.setSchemaExecuted(false);
            guide.setSchemaFinishedAt(null);
        }
        if (target.ordinal() <= MergeGuide.Stage.DATA.ordinal()) {
            guide.setDataDiffId(null);
            guide.setDataStatementCount(null);
            guide.setDataAffectedRows(null);
            guide.setDataScriptReady(false);
            guide.setDataExecuted(false);
            guide.setDataFinishedAt(null);
        }
        guide.setFinalStatementCount(null);
        guide.setFinalBytes(null);
        guide.setExportedAt(null);
        guide.setStage(target);
        guide.setStatus("DRAFT");
        guide.getTimeline().add("回退到「" + target.name() + "」：旧比对结果与脚本已作废，需重新比对（原阶段 " + current.name() + "）");
        touch(guide);
        guides.save(guide);
        audit.info("GUIDE_BACK", id, "回退到=" + target + " 原阶段=" + current);
        return guide;
    }

    /** 保存本引导内用户忽略的结构对象/数据表集合（整表覆盖）。 */
    public MergeGuide saveIgnored(String id, java.util.List<String> schemaKeys, java.util.List<String> dataTableKeys) {
        MergeGuide guide = guides.findRequired(id);
        guide.setIgnoredSchemaKeys(normalizeKeys(schemaKeys));
        guide.setIgnoredDataTableKeys(normalizeKeys(dataTableKeys));
        touch(guide);
        guides.save(guide);
        audit.info("GUIDE_IGNORED", id, "结构=" + guide.getIgnoredSchemaKeys().size() + " 数据=" + guide.getIgnoredDataTableKeys().size());
        String dataDiffId = guide.getDataDiffId();
        if (dataDiffId != null && !dataDiffId.isEmpty()) {
            dataDiffs.find(dataDiffId).ifPresent(diff -> applyIgnoredToDataDiff(guide, diff, true));
        }
        return guide;
    }

    /** 新数据比对挂到引导时，套用引导里保存的忽略表集合。 */
    private void applyIgnoredToDataDiff(MergeGuide guide, DataDiff diff) {
        applyIgnoredToDataDiff(guide, diff, false);
    }

    private void applyIgnoredToDataDiff(MergeGuide guide, DataDiff diff, boolean force) {
        java.util.List<String> saved = guide.getIgnoredDataTableKeys();
        if (diff == null || saved == null) {
            return;
        }
        if (saved.isEmpty() && !force) {
            return;
        }
        java.util.Set<String> ignored = new java.util.HashSet<>(saved);
        boolean changed = false;
        for (com.dbm.domain.TableDataDiff table : diff.getTables()) {
            boolean want = ignored.contains(table.key());
            if (table.isIgnored() != want) {
                table.setIgnored(want);
                changed = true;
            }
        }
        if (changed) {
            dataDiffs.save(diff);
        }
    }

    private static java.util.List<String> normalizeKeys(java.util.List<String> keys) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (keys == null) {
            return out;
        }
        for (String key : keys) {
            if (key != null && !key.isBlank() && !out.contains(key.trim())) {
                out.add(key.trim());
            }
        }
        return out;
    }

    public MergeGuide find(String id) {
        return guides.findRequired(id);
    }

    public List<MergeGuide> list() {
        return guides.list();
    }

    public void delete(String id) {
        MergeGuide guide = guides.findRequired(id);
        guides.delete(id);
        audit.info("GUIDE_DELETE", id, "方式=" + guide.getMode() + " 阶段=" + guide.getStage());
    }

    /** 保存前端提交的准备信息（源库 / 目标库 / 基准库 / 历史比对结果等）。 */
    public MergeGuide update(String id, Map<String, Object> body) {
        MergeGuide guide = guides.findRequired(id);
        boolean touched = false;
        if (body != null) {
            touched |= applyProfile(guide, "targetProfileId", str(body, "targetProfileId"), true);
            touched |= applyProfile(guide, "baselineProfileId", str(body, "baselineProfileId"), false);
            String sourceProfileId = str(body, "sourceProfileId");
            if (sourceProfileId != null) {
                guide.setSourceProfileId(sourceProfileId);
                touched = true;
            }
            String sourceDatabase = str(body, "sourceDatabase");
            if (sourceDatabase != null) {
                guide.setSourceDatabase(sourceDatabase);
                touched = true;
            }
            String backupFilePath = str(body, "backupFilePath");
            if (backupFilePath != null) {
                guide.setBackupFilePath(backupFilePath);
                touched = true;
            }
            String copyProfileId = str(body, "copyProfileId");
            if (copyProfileId != null) {
                guide.setCopyProfileId(copyProfileId);
                touched = true;
            }
            String schemaDiffId = str(body, "schemaDiffId");
            if (schemaDiffId != null) {
                SchemaDiff diff = schemaDiffs.findRequired(schemaDiffId);
                guide.setSchemaDiffId(diff.getId());
                adoptProfilesFromDiff(guide, diff.getOldProfileId(), diff.getNewProfileId());
                touched = true;
            }
            String dataDiffId = str(body, "dataDiffId");
            if (dataDiffId != null) {
                DataDiff diff = dataDiffs.findRequired(dataDiffId);
                guide.setDataDiffId(diff.getId());
                applyIgnoredToDataDiff(guide, diff);
                adoptProfilesFromDiff(guide, diff.getOldProfileId(), diff.getNewProfileId());
                touched = true;
            }
            String stage = str(body, "stage");
            if (stage != null) {
                guide.setStage(MergeGuide.Stage.valueOf(stage.toUpperCase()));
                touched = true;
            }
        }
        if (!touched) {
            throw new IllegalArgumentException("没有需要保存的引导信息。");
        }
        validatePair(guide);
        touch(guide);
        guides.save(guide);
        return guide;
    }

    private boolean applyProfile(MergeGuide guide, String field, String profileId, boolean target) {
        if (profileId == null) {
            return false;
        }
        Profile profile = profiles.findRequired(profileId);
        if (target) {
            guide.setTargetProfileId(profile.getId());
            guide.setTargetProfileName(profile.getName());
            guide.setTargetDatabase(profile.getDatabase());
        } else {
            guide.setBaselineProfileId(profile.getId());
            guide.setBaselineProfileName(profile.getName());
            guide.setBaselineDatabase(profile.getDatabase());
        }
        return true;
    }

    private void adoptProfilesFromDiff(MergeGuide guide, String baselineId, String targetId) {
        if (guide.getBaselineProfileId() == null && baselineId != null) {
            applyProfile(guide, "baselineProfileId", baselineId, false);
        }
        if (guide.getTargetProfileId() == null && targetId != null) {
            applyProfile(guide, "targetProfileId", targetId, true);
        }
    }

    private void validatePair(MergeGuide guide) {
        if (guide.getTargetProfileId() == null || guide.getBaselineProfileId() == null) {
            return;
        }
        Profile target = profiles.findRequired(guide.getTargetProfileId());
        Profile baseline = profiles.findRequired(guide.getBaselineProfileId());
        if (target.getId().equals(baseline.getId())) {
            throw new IllegalArgumentException("待升级库与基准库不能是同一个连接。");
        }
        if (target.getDbType() != baseline.getDbType()) {
            throw new IllegalArgumentException("待升级库与基准库的数据库类型不一致："
                    + target.getDbType() + " / " + baseline.getDbType() + "。");
        }
    }

    // -------------------------------------------------------------- 结构合并

    public Map<String, Object> applyStructure(String id, Map<String, Object> body) {
        MergeGuide guide = guides.findRequired(id);
        SchemaDiff diff = schemaDiffs.findRequired(str(body, "schemaDiffId") == null
                ? require(guide.getSchemaDiffId(), "还没有选择结构比对结果，请先完成结构比对。")
                : str(body, "schemaDiffId"));
        Profile target = requireWritableTarget(guide);
        Profile baseline = requireBaseline(guide);

        boolean allowDrops = bool(body, "allowDrops", false);
        boolean allowBreaking = bool(body, "allowBreaking", true);
        boolean execute = bool(body, "execute", false);
        Set<String> wanted = keys(body, "tableKeys");

        SchemaSelection selection = new SchemaSelection();
        selection.setAllowDrops(allowDrops);
        selection.setAllowBreaking(allowBreaking);
        int selectedTables = 0;
        for (TableDiff table : safe(diff.getTables())) {
            if (table.getChange() == null || table.getChange() == ChangeType.UNCHANGED) {
                continue;
            }
            if (!wanted.isEmpty() && !wanted.contains(table.key())) {
                continue;
            }
            selection.getTables().add(new SchemaSelection.TableSelection(table.key()));
            selectedTables++;
        }
        if (selection.getTables().isEmpty()) {
            throw new IllegalArgumentException("请先勾选要参与合并的表。");
        }

        SqlScript script = schemaScripts.buildScript(diff, selection, target.getDbType(),
                target.getDatabase(), baseline.getDatabase());
        String text = script.renderScript();
        guides.writeScript(guide.getId(), STRUCTURE_SCRIPT, text);

        int executed = 0;
        if (execute) {
            try {
                executed = schemaSync.apply(target, script.getStatements(), ProgressSink.NOOP);
            } catch (Exception e) {
                guide.getWarnings().add("结构合并执行失败：" + e.getMessage());
                guide.getTimeline().add("结构合并执行失败：" + TS.format(Instant.now()));
                touch(guide);
                guides.save(guide);
                throw new IllegalStateException("结构合并执行失败：" + e.getMessage(), e);
            }
        }

        guide.setSchemaDiffId(diff.getId());
        guide.setSchemaStatementCount(script.getStatements().size());
        guide.setSchemaHighRiskCount((int) script.getStatements().stream()
                .filter(s -> s.getRisk() == SqlStatement.Risk.HIGH).count());
        guide.setSchemaScriptReady(true);
        guide.setSchemaExecuted(execute);
        guide.setSchemaFinishedAt(Instant.now());
        // 仅生成并保存脚本时停留在结构步骤（用户点「下一步」再进入数据合并）；
        // 真正执行合并后视为结构步骤完成，自动进入数据合并步骤。
        guide.setStage(execute ? MergeGuide.Stage.DATA : MergeGuide.Stage.STRUCTURE);
        guide.getWarnings().clear();
        script.getWarnings().forEach(w -> guide.getWarnings().add(w));
        guide.getTimeline().add("结构合并：" + (execute ? "已在待升级库执行" : "已生成并保存脚本")
                + "（" + script.getStatements().size() + " 条语句，" + selectedTables + " 张表）");
        touch(guide);
        guides.save(guide);
        audit.info("GUIDE_STRUCTURE", guide.getId(), "diff=" + diff.getId()
                + " 语句=" + script.getStatements().size() + " 执行=" + execute);

        return Map.of(
                "ok", true,
                "guide", guide,
                "statementCount", script.getStatements().size(),
                "highRiskCount", guide.getSchemaHighRiskCount(),
                "tableCount", selectedTables,
                "executed", execute,
                "affectedStatements", executed,
                "warnings", script.getWarnings(),
                "downloadUrl", "/api/guide/" + guide.getId() + "/script/structure");
    }

    // -------------------------------------------------------------- 数据合并

    /**
     * 数据合并执行前的唯一键预检：只读待升级库，找出「待插入行的唯一键值已存在」的表。
     * 数据比对按主键匹配，唯一键冲突无法在比对阶段发现，必须单独预检。
     */
    public Map<String, Object> precheckData(String id, Map<String, Object> body) {
        MergeGuide guide = guides.findRequired(id);
        DataContext ctx = dataContext(guide, body);
        DataSelection selection = dataSelection(body);
        if (!selection.isIncludeInserts()) {
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("ok", true);
            skipped.put("candidateTables", 0);
            skipped.put("checkedTables", 0);
            skipped.put("conflictRows", 0);
            skipped.put("truncated", false);
            skipped.put("conflicts", new ArrayList<>());
            skipped.put("skipped", "未勾选「待插入行」，无需做唯一键预检。");
            return skipped;
        }
        UniqueKeyPrecheckService.Report report = precheckService.precheck(ctx.target(), ctx.diff(), selection);
        // 顺手把「按当前目标库」的检测结果写回 diff：冲突面板/后续执行都使用同一份最新数据（issue #15）。
        uniqueKeyDetection.persist(ctx.diff(), report, selection.getTableKeys());
        dataDiffs.save(ctx.diff());
        // 已人工裁决的唯一键冲突不再按「未处理冲突」列出（issue #14）：
        // 弹窗需要区分「已按裁决执行」与「仍未裁决」，否则会误导用户以为冲突没生效。
        Map<String, Object> result = UniqueKeyPrecheckResponse.toGuideMap(report, guide.getConflictDecisions());
        audit.info("GUIDE_PRECHECK", guide.getId(), "diff=" + ctx.diff().getId()
                + " 候选=" + report.candidateTables() + " 已查=" + report.checkedTables()
                + " 冲突行=" + report.conflictRows()
                + " 已裁决行=" + result.get("decidedRows")
                + " 剩余行=" + result.get("remainingRows")
                + (report.truncated() ? " truncated" : ""));
        return result;
    }

    /** 合并引导里「待升级库 + 数据比对结果」的解析结果，供预检与执行共用。 */
    private record DataContext(DataDiff diff, Profile target) {
    }

    private DataContext dataContext(MergeGuide guide, Map<String, Object> body) {
        DataDiff diff = dataDiffs.findRequired(str(body, "dataDiffId") == null
                ? require(guide.getDataDiffId(), "还没有数据比对结果，请先完成数据比对。")
                : str(body, "dataDiffId"));
        DataDiffLegacyGuard.requireCurrent(diff);
        return new DataContext(diff, requireWritableTarget(guide));
    }

    private DataSelection dataSelection(Map<String, Object> body) {
        Set<String> wanted = keys(body, "tableKeys");
        DataSelection selection = new DataSelection();
        selection.setIncludeInserts(bool(body, "includeInserts", true));
        selection.setIncludeUpdates(bool(body, "includeUpdates", true));
        selection.setIncludeDeletes(bool(body, "includeDeletes", false));
        selection.setSingleTransaction(bool(body, "singleTransaction", false));
        if (!wanted.isEmpty()) {
            selection.setTableKeys(new ArrayList<>(wanted));
        }
        return selection;
    }

    /**
     * 执行/生成数据脚本前，用目标库的当前数据刷新唯一键冲突。
     *
     * <p>数据比对只在比对时点检测一次冲突；如果之后副本被部分执行或手工写入，
     * 会出现「比对时没有、现在有」的唯一键冲突。此时还沿用旧冲突列表，执行侧会把
     * 这些行当普通 INSERT，运行期报唯一键错误并整库回滚（issue #15）。</p>
     */
    private void refreshConflicts(Profile target, DataDiff diff, List<String> tableKeys) {
        UniqueKeyConflictDetectionService.Result result = uniqueKeyDetection.detect(target, diff, tableKeys);
        dataDiffs.save(diff);
        log.info("刷新唯一键冲突：diff={} 表={} 冲突行={}", diff.getId(),
                result.checkedTables(), result.conflictRows());
    }

    public Map<String, Object> applyData(String id, Map<String, Object> body) {
        MergeGuide guide = guides.findRequired(id);
        DataContext ctx = dataContext(guide, body);
        DataDiff diff = ctx.diff();
        Profile target = ctx.target();
        Profile baseline = requireBaseline(guide);

        boolean execute = bool(body, "execute", false);
        DataSelection selection = dataSelection(body);
        // 先按目标库当前数据刷新冲突，避免用比对时的陈旧冲突列表生成/执行脚本（issue #15）。
        refreshConflicts(target, diff, selection.getTableKeys());
        if (execute) {
            // 已裁决的唯一键冲突允许继续，未裁决的冲突在这里阻断（脚本生成阶段允许先生成，再看 warning）。
            requireConflictsDecided(guide);
        }

        SqlScript script = dataScripts.buildScript(diff, selection, target.getDbType(),
                target.getDatabase(), baseline.getDatabase(), guide.getConflictDecisions());
        String text = script.renderScript();
        guides.writeScript(guide.getId(), DATA_SCRIPT, text);

        long affected = 0;
        if (execute) {
            try {
                affected = dataSync.apply(target, diff, selection,
                        guide.getConflictDecisions(), ProgressSink.NOOP);
            } catch (Exception e) {
                guide.getWarnings().add("数据合并执行失败：" + e.getMessage());
                guide.getTimeline().add("数据合并执行失败：" + TS.format(Instant.now()));
                touch(guide);
                guides.save(guide);
                throw new IllegalStateException("数据合并执行失败：" + e.getMessage(), e);
            }
        }

        guide.setDataDiffId(diff.getId());
        guide.setDataStatementCount(script.getStatements().size());
        guide.setDataAffectedRows(execute ? affected : null);
        guide.setDataScriptReady(true);
        guide.setDataExecuted(execute);
        guide.setDataFinishedAt(Instant.now());
        // 仅生成并保存脚本时停留在数据步骤（用户点「下一步：导出脚本」再进入导出）；
        // 真正执行数据合并后视为数据步骤完成，自动进入导出步骤。
        guide.setStage(execute ? MergeGuide.Stage.DONE : MergeGuide.Stage.DATA);
        guide.getWarnings().clear();
        script.getWarnings().forEach(w -> guide.getWarnings().add(w));
        guide.getTimeline().add("数据合并：" + (execute ? "已在待升级库执行，影响 " + affected + " 行"
                : "已生成并保存脚本") + "（" + script.getStatements().size() + " 条语句）");
        touch(guide);
        guides.save(guide);
        audit.info("GUIDE_DATA", guide.getId(), "diff=" + diff.getId()
                + " 语句=" + script.getStatements().size() + " 行=" + affected + " 执行=" + execute);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("guide", guide);
        result.put("statementCount", script.getStatements().size());
        result.put("executed", execute);
        result.put("affectedRows", affected);
        result.put("warnings", script.getWarnings());
        result.put("downloadUrl", "/api/guide/" + guide.getId() + "/script/data");
        return result;
    }

    // -------------------------------------------------------------- 最终导出

    // -------------------------------------------------------- 唯一键冲突裁决

    /** 冲突裁决视图：按「表 + 唯一索引」分组，附样例键值、已裁决/未裁决与失效裁决。 */
    public Map<String, Object> conflicts(String id) {
        return conflictAdjudication.view(guides.findRequired(id));
    }

    /** 裁决：单行（keyValues）或整组（batch=true）；REMAP_PK 需要目标表无子表外键。 */
    public Map<String, Object> decideConflicts(String id, Map<String, Object> body) {
        MergeGuide guide = guides.findRequired(id);
        conflictAdjudication.decide(guide, body);
        touch(guide);
        guides.save(guide);
        audit.info("GUIDE_CONFLICT_DECIDE", id,
                "table=" + str(body, "table") + " index=" + str(body, "indexName")
                        + " mode=" + str(body, "mode") + (bool(body, "batch", false) ? " batch" : ""));
        return conflictAdjudication.view(guide);
    }

    /** 撤销裁决（按表/索引/键值，参数可省略表示范围更大）。 */
    public Map<String, Object> clearConflictDecision(String id, Map<String, Object> body) {
        MergeGuide guide = guides.findRequired(id);
        int removed = conflictAdjudication.clear(guide, body);
        touch(guide);
        guides.save(guide);
        audit.info("GUIDE_CONFLICT_CLEAR", id, "removed=" + removed);
        Map<String, Object> view = conflictAdjudication.view(guide);
        view.put("removed", removed);
        return view;
    }

    /** 未裁决的唯一键冲突会阻止数据执行与最终导出。 */
    private void requireConflictsDecided(MergeGuide guide) {
        if (guide.getDataDiffId() == null || !conflictAdjudication.hasConflicts(guide)) {
            return;
        }
        List<String> labels = conflictAdjudication.undecidedIndexLabels(guide);
        if (labels.isEmpty()) {
            return;
        }
        String shown = String.join("；", labels.subList(0, Math.min(3, labels.size())));
        throw new IllegalArgumentException("还有 " + labels.size()
                + " 个唯一键冲突组未裁决，请先在「冲突裁决」里处理后再继续："
                + shown + (labels.size() > 3 ? "；…" : ""));
    }

    public Map<String, Object> finalizeGuide(String id, Map<String, Object> body) {
        MergeGuide guide = guides.findRequired(id);
        requireConflictsDecided(guide);
        if (guide.getDataDiffId() != null) {
            dataDiffs.find(guide.getDataDiffId()).ifPresent(DataDiffLegacyGuard::requireCurrent);
        }
        String structureText = guides.readScript(id, STRUCTURE_SCRIPT);
        String dataText = guides.readScript(id, DATA_SCRIPT);

        String extraSourceId = str(body, "extraStructureSourceId");
        if (extraSourceId == null) {
            extraSourceId = guide.getExtraStructureSourceId();
        }
        if ((structureText == null || structureText.isBlank()) && extraSourceId != null) {
            structureText = structureScriptFrom(extraSourceId);
            guide.setExtraStructureSourceId(extraSourceId);
        }
        if ((structureText == null || structureText.isBlank())
                && (dataText == null || dataText.isBlank())) {
            throw new IllegalArgumentException(
                    "还没有可导出的合并脚本：请至少完成「结构合并」或「数据合并」其中一步。");
        }

        Profile target = guide.getTargetProfileId() == null ? null
                : profiles.find(guide.getTargetProfileId()).orElse(null);
        DbType dialect = target == null ? DbType.SQLSERVER : target.getDbType();
        String finalTargetDatabase = str(body, "targetDatabase");
        if (finalTargetDatabase == null || finalTargetDatabase.isBlank()) {
            finalTargetDatabase = guide.getTargetDatabase();
        }
        boolean useDbName = bool(body, "useDatabaseName", false);

        guide.setFinalTargetDatabase(finalTargetDatabase);
        guide.setFinalUseDatabaseName(useDbName);

        int structureStatements = guide.getSchemaStatementCount() == null
                ? 0 : guide.getSchemaStatementCount();
        int dataStatements = guide.getDataStatementCount() == null
                ? 0 : guide.getDataStatementCount();

        StringBuilder out = new StringBuilder();
        out.append("-- =====================================================================\n");
        out.append("-- 数据库升级合并脚本（由「合并引导」生成）\n");
        out.append("-- 生成时间        : ").append(TS.format(Instant.now())).append('\n');
        out.append("-- 合并方式        : ").append(modeLabel(guide.getMode())).append('\n');
        out.append("-- 基准库（期望）  : ").append(nullSafe(guide.getBaselineDatabase()))
                .append(guide.getBaselineProfileName() == null ? ""
                        : "（" + guide.getBaselineProfileName() + "）").append('\n');
        out.append("-- 演练目标库      : ").append(nullSafe(guide.getTargetDatabase()))
                .append(guide.getTargetProfileName() == null ? ""
                        : "（" + guide.getTargetProfileName() + "）").append('\n');
        out.append("-- 正式执行目标库  : ").append(nullSafe(finalTargetDatabase)).append('\n');
        out.append("-- 结构合并        : ").append(structureText == null || structureText.isBlank()
                ? "未包含" : structureStatements + " 条语句").append('\n');
        out.append("-- 数据合并        : ").append(dataText == null || dataText.isBlank()
                ? "未包含" : dataStatements + " 条语句").append('\n');
        out.append("-- 执行顺序        : 先执行第 1 步结构合并，再执行第 2 步数据合并\n");
        out.append("-- 说明            : 脚本内不含库名前缀；执行前请先备份目标库。\n");
        if (guide.getTimeline() != null && !guide.getTimeline().isEmpty()) {
            out.append("-- 本次合并轨迹：\n");
            for (String line : guide.getTimeline()) {
                out.append("--   · ").append(line).append('\n');
            }
        }
        out.append("-- =====================================================================\n\n");

        if (useDbName && finalTargetDatabase != null && !finalTargetDatabase.isBlank()) {
            out.append("-- 切换到目标库（可在正式库上按需修改/DBA 自行调整）\n");
            out.append("USE ").append(quoteIdentifier(finalTargetDatabase, dialect)).append(";\n\n");
        }

        if (structureText != null && !structureText.isBlank()) {
            out.append("-- =====================================================================\n");
            out.append("-- 第 1 步：结构合并（共 ").append(structureStatements).append(" 条语句）\n");
            out.append("-- =====================================================================\n\n");
            out.append(bodyOf(structureText)).append('\n');
        }
        if (dataText != null && !dataText.isBlank()) {
            out.append("-- =====================================================================\n");
            out.append("-- 第 2 步：数据合并（共 ").append(dataStatements).append(" 条语句）\n");
            out.append("-- =====================================================================\n\n");
            out.append(bodyOf(dataText)).append('\n');
        }

        String text = out.toString();
        guides.writeScript(id, FINAL_SCRIPT, text);
        guide.setFinalStatementCount(structureStatements + dataStatements);
        guide.setFinalBytes((long) text.getBytes(StandardCharsets.UTF_8).length);
        guide.setExportedAt(Instant.now());
        guide.setStatus("EXPORTED");
        guide.setStage(MergeGuide.Stage.DONE);
        touch(guide);
        guides.save(guide);
        audit.info("GUIDE_FINALIZE", id, "目标库=" + finalTargetDatabase
                + " 语句=" + guide.getFinalStatementCount() + " 字节=" + guide.getFinalBytes());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("guide", guide);
        result.put("targetDatabase", finalTargetDatabase);
        result.put("useDatabaseName", useDbName);
        result.put("structureStatements", structureStatements);
        result.put("dataStatements", dataStatements);
        result.put("statementCount", guide.getFinalStatementCount());
        result.put("bytes", guide.getFinalBytes());
        result.put("downloadUrl", "/api/guide/" + id + "/final");
        return result;
    }

    public String readStepScript(String id, String kind) {
        guides.findRequired(id);
        String name = switch (kind == null ? "" : kind.toLowerCase()) {
            case "structure" -> STRUCTURE_SCRIPT;
            case "data" -> DATA_SCRIPT;
            case "final" -> FINAL_SCRIPT;
            default -> throw new IllegalArgumentException("不支持的脚本类型: " + kind);
        };
        String text = guides.readScript(id, name);
        if (text == null) {
            throw new IllegalArgumentException("该步骤还没有生成脚本: " + kind);
        }
        return text;
    }

    /** 可选的历史结构脚本来源：其它引导会话 + 已导出的合并演练脚本。 */
    public List<Map<String, Object>> structureSources() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (MergeGuide other : guides.list()) {
            if (!other.isSchemaScriptReady()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", "guide:" + other.getId());
            item.put("label", "引导 " + TS.format(other.getCreatedAt()) + " · 目标 "
                    + nullSafe(other.getTargetDatabase()) + " · 结构 "
                    + (other.getSchemaStatementCount() == null ? "?" : other.getSchemaStatementCount())
                    + " 条");
            item.put("createdAt", other.getCreatedAt());
            result.add(item);
        }
        for (MergeRun run : mergeRuns.list()) {
            if (run.getExportedScript() == null || run.getExportedScript().isBlank()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", "run:" + run.getId());
            item.put("label", "合并演练 " + TS.format(run.getCreatedAt()) + " · 目标 "
                    + nullSafe(run.getTargetDatabase()) + " · 已导出脚本");
            item.put("createdAt", run.getCreatedAt());
            result.add(item);
        }
        result.sort((a, b) -> String.valueOf(b.get("createdAt"))
                .compareTo(String.valueOf(a.get("createdAt"))));
        return result;
    }

    // ------------------------------------------------------------------ 内部

    private String structureScriptFrom(String sourceId) {
        if (sourceId.startsWith("guide:")) {
            String otherId = sourceId.substring("guide:".length());
            String text = guides.readScript(otherId, STRUCTURE_SCRIPT);
            if (text == null) {
                throw new IllegalArgumentException("所选引导还没有结构脚本: " + otherId);
            }
            return text;
        }
        if (sourceId.startsWith("run:")) {
            String runId = sourceId.substring("run:".length());
            MergeRun run = mergeRuns.findRequired(runId);
            String text = mergeRuns.readScript(runId);
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("所选合并演练还没有导出脚本，请先在该记录上导出: " + runId);
            }
            return text;
        }
        throw new IllegalArgumentException("不支持的历史结构脚本来源: " + sourceId);
    }

    private Profile requireWritableTarget(MergeGuide guide) {
        if (guide.getTargetProfileId() == null) {
            throw new IllegalArgumentException("还没有选择待升级库，请在上一步选择或创建「旧库副本」连接。");
        }
        Profile target = profiles.findRequired(guide.getTargetProfileId());
        if (target.getRole() != Role.REPLICA) {
            throw new IllegalArgumentException(
                    "合并只能在「旧库副本」连接上执行：正式旧库（升级目标）不允许直接合并。"
                            + "请先备份还原出副本，再到「连接管理」把副本连接设为「旧库副本」。");
        }
        guard.assertWritable(target, "MERGE_GUIDE");
        return target;
    }

    private Profile requireBaseline(MergeGuide guide) {
        if (guide.getBaselineProfileId() == null) {
            throw new IllegalArgumentException("还没有选择基准库（升级后的新库）。");
        }
        return profiles.findRequired(guide.getBaselineProfileId());
    }

    /** 去掉脚本头部注释（保留正文，用于最终合并脚本拼接）。 */
    static String bodyOf(String scriptText) {
        if (scriptText == null) {
            return "";
        }
        String separator = "-- ---------------------------------------------------------------------";
        int index = scriptText.indexOf(separator);
        if (index < 0) {
            // 没有分节时，去掉最前面的连续注释行
            String[] lines = scriptText.split("\n", -1);
            int i = 0;
            while (i < lines.length && (lines[i].isBlank() || lines[i].startsWith("--"))) {
                i++;
            }
            return String.join("\n", List.of(lines).subList(i, lines.length)).strip() + "\n";
        }
        return scriptText.substring(index).strip() + "\n";
    }

    private static String quoteIdentifier(String name, DbType dialect) {
        String safe = name.replace("]", "]]");
        return switch (dialect) {
            case MYSQL -> "`" + name.replace("`", "``") + "`";
            case SQLSERVER -> "[" + safe + "]";
            default -> "\"" + name.replace("\"", "\"\"") + "\"";
        };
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

    private void touch(MergeGuide guide) {
        guide.setUpdatedAt(Instant.now());
        if (guide.getTimeline() == null) {
            guide.setTimeline(new ArrayList<>());
        }
        if (guide.getWarnings() == null) {
            guide.setWarnings(new ArrayList<>());
        }
    }

    private static List<TableDiff> safe(List<TableDiff> tables) {
        return tables == null ? List.of() : tables;
    }

    private static String require(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    private static String str(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }

    private static boolean bool(Map<String, Object> body, String key, boolean defaultValue) {
        if (body == null || !body.containsKey(key)) {
            return defaultValue;
        }
        Object value = body.get(key);
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> keys(Map<String, Object> body, String key) {
        Set<String> result = new LinkedHashSet<>();
        if (body == null) {
            return result;
        }
        Object value = body.get(key);
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item).strip());
                }
            }
        }
        return result;
    }

    private static String nullSafe(String value) {
        return value == null ? "-" : value;
    }
}
