package com.dbm.merge;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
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
import com.dbm.diff.DataDiffLegacyGuard;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.MergeRun;
import com.dbm.domain.MergeStep;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDataDiff;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.jdbc.DbDialect;
import com.dbm.safety.AuditService;
import com.dbm.safety.DatabaseGuard;
import com.dbm.service.ProgressSink;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.MergeRunRepository;
import com.dbm.store.ProfileRepository;
import com.dbm.store.SchemaDiffRepository;
import com.dbm.sync.DataSyncService;
import com.dbm.sync.SchemaSyncService;
import com.dbm.web.controller.WebSupport;

/**
 * 合并向导：把「基准库（升级后的新库）」的结构/数据差异，按步骤合并到「待升级库」
 * （通常是旧库的副本），并导出与执行步骤完全一致的正式合并脚本。
 *
 * <p>安全边界与其它写操作一致：目标库必须通过 {@link DatabaseGuard#assertWritable}，
 * 结构/数据同步服务内部再走只读/可写连接代理，基准库永远只读。</p>
 */
@Service
public class MergeService {

    private static final Logger log = LoggerFactory.getLogger(MergeService.class);

    private final ProfileRepository profiles;
    private final SchemaDiffRepository schemaDiffs;
    private final DataDiffRepository dataDiffs;
    private final com.dbm.diff.DataDiffService dataDiffService;
    private final SchemaScriptService schemaScriptService;
    private final DataScriptService dataScriptService;
    private final SchemaSyncService schemaSyncService;
    private final DataSyncService dataSyncService;
    private final MergeRunRepository runs;
    private final DatabaseGuard guard;
    private final AuditService audit;
    private final ConnectionFactory connectionFactory;
    private final com.dbm.sync.UniqueKeyPrecheckService precheckService;

    public MergeService(ProfileRepository profiles,
                        SchemaDiffRepository schemaDiffs,
                        DataDiffRepository dataDiffs,
                        com.dbm.diff.DataDiffService dataDiffService,
                        SchemaScriptService schemaScriptService,
                        DataScriptService dataScriptService,
                        SchemaSyncService schemaSyncService,
                        DataSyncService dataSyncService,
                        MergeRunRepository runs,
                        DatabaseGuard guard,
                        AuditService audit,
                        ConnectionFactory connectionFactory,
                        com.dbm.sync.UniqueKeyPrecheckService precheckService) {
        this.profiles = profiles;
        this.schemaDiffs = schemaDiffs;
        this.dataDiffs = dataDiffs;
        this.dataDiffService = dataDiffService;
        this.schemaScriptService = schemaScriptService;
        this.dataScriptService = dataScriptService;
        this.schemaSyncService = schemaSyncService;
        this.dataSyncService = dataSyncService;
        this.runs = runs;
        this.guard = guard;
        this.audit = audit;
        this.connectionFactory = connectionFactory;
        this.precheckService = precheckService;
    }

    // ------------------------------------------------------------------ 准备

    /** 依据「结构比对 + 数据比对 + 勾选范围」生成一次合并演练（不执行）。 */
    public MergeRun prepare(Map<String, Object> body) {
        String schemaDiffId = WebSupport.str(body, "schemaDiffId");
        String dataDiffId = WebSupport.str(body, "dataDiffId");
        if (schemaDiffId == null && dataDiffId == null) {
            throw new IllegalArgumentException("请先选择结构比对或数据比对的结果。");
        }
        SchemaDiff schemaDiff = schemaDiffId == null ? null : schemaDiffs.findRequired(schemaDiffId);
        DataDiff dataDiff = dataDiffId == null ? null : dataDiffs.findRequired(dataDiffId);
        if (dataDiff != null) {
            DataDiffLegacyGuard.requireCurrent(dataDiff);
        }

        String targetProfileId = WebSupport.str(body, "targetProfileId");
        if (targetProfileId == null) {
            // 未显式指定时，取比对结果里的「待写入库」一侧（新方向下即待升级库）
            targetProfileId = schemaDiff != null ? schemaDiff.getNewProfileId()
                    : dataDiff.getNewProfileId();
        }
        Profile target = profiles.findRequired(targetProfileId);
        String targetDatabase = WebSupport.str(body, "targetDatabase");
        if (targetDatabase != null && !targetDatabase.equalsIgnoreCase(target.getDatabase())) {
            target = target.toBuilder().database(targetDatabase).build();
        }
        requireReplicaTarget(target, "合并演练准备");
        String resolvedTargetDb = guard.assertWritable(target, "合并演练准备");

        String baselineProfileId = WebSupport.str(body, "baselineProfileId");
        if (baselineProfileId == null) {
            baselineProfileId = schemaDiff != null ? schemaDiff.getOldProfileId()
                    : dataDiff.getOldProfileId();
        }
        Profile baseline = baselineProfileId == null ? null
                : profiles.find(baselineProfileId).orElse(null);

        Map<String, Object> schemaSelectionBody = WebSupport.child(body, "schemaSelection");
        SchemaSelection schemaSelection = WebSupport.schemaSelection(
                schemaSelectionBody == null ? Map.of() : schemaSelectionBody);
        if (schemaSelectionBody == null || !schemaSelectionBody.containsKey("tables")) {
            // 未显式给出勾选清单：默认「所有有差异的表 + 全部变更项」，仍受 allowDrops / allowBreaking 开关控制
            schemaSelection.setTables(defaultTables(schemaDiff));
        }
        Map<String, Object> dataSelectionBody = WebSupport.child(body, "dataSelection");
        DataSelection dataSelection = WebSupport.dataSelection(
                dataSelectionBody == null ? Map.of() : dataSelectionBody);

        List<SqlStatement> schemaStatements = schemaDiff == null ? List.of()
                : schemaScriptService.planStatements(schemaDiff, schemaSelection, target.getDbType());
        RowCounts counts = countRows(dataDiff, dataSelection);

        if (schemaStatements.isEmpty() && counts.total() == 0) {
            throw new IllegalArgumentException("按当前勾选范围，没有任何需要合并的结构或数据变更。");
        }

        MergeRun run = new MergeRun();
        run.setId("mr" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        run.setCreatedAt(Instant.now());
        run.setStatus(MergeRun.Status.DRAFT);
        run.setBaselineProfileId(baseline == null ? null : baseline.getId());
        run.setBaselineProfileName(baseline == null ? null : baseline.displayName());
        run.setBaselineDatabase(baseline == null ? null : baseline.getDatabase());
        run.setTargetProfileId(target.getId());
        run.setTargetProfileName(target.displayName());
        run.setTargetDatabase(resolvedTargetDb);
        run.setSchemaDiffId(schemaDiffId);
        run.setDataDiffId(dataDiffId);
        run.setSchemaSelection(schemaSelectionBody);
        run.setDataSelection(dataSelectionBody);
        String title = WebSupport.str(body, "title");
        run.setTitle(title != null ? title
                : "升级合并演练 · " + (baseline == null ? "基准库" : baseline.getDatabase())
                        + " → " + resolvedTargetDb);

        List<MergeStep> steps = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (!schemaStatements.isEmpty()) {
            Map<String, Integer> sectionCounts = new LinkedHashMap<>();
            for (SqlStatement statement : schemaStatements) {
                String section = statement.getSection() == null ? "结构变更" : statement.getSection();
                sectionCounts.merge(section, 1, Integer::sum);
            }
            long highRisk = schemaStatements.stream()
                    .filter(s -> s.getRisk() == SqlStatement.Risk.HIGH).count();
            if (highRisk > 0) {
                warnings.add("结构合并包含 " + highRisk + " 条高风险语句（删表/删列/重建对象等），执行前请逐条核对。");
            }
            if (!schemaSelection.isAllowDrops()) {
                warnings.add("当前未勾选「允许删除对象」：需要先删除再重建的索引/约束会被跳过（导出脚本里会标注）。");
            }
            MergeStep step = MergeStep.builder()
                    .index(steps.size() + 1)
                    .phase(MergeStep.Phase.SCHEMA)
                    .title("结构合并：" + countTables(schemaDiff, schemaSelection) + " 个对象 / "
                            + schemaStatements.size() + " 条语句")
                    .description("按依赖顺序执行 DDL：" + describeSections(sectionCounts)
                            + "。结构合并按顺序执行，任一条失败会整体回滚（不会留下半套结构）。")
                    .statementCount(schemaStatements.size())
                    .build();
            steps.add(step);
        }
        if (counts.total() > 0) {
            StringBuilder desc = new StringBuilder("按匹配键逐行同步数据：");
            desc.append("待插入 ").append(counts.inserts).append(" 行");
            if (counts.includeUpdates) {
                desc.append("、待更新 ").append(counts.updates).append(" 行");
            }
            if (counts.includeDeletes) {
                desc.append("、待删除 ").append(counts.deletes).append(" 行");
                if (counts.deletes > 0) {
                    warnings.add("已启用「同步删除」：待升级库里多出来的 " + counts.deletes
                            + " 行会被删除，请确认这些行确实不再需要。");
                }
            }
            if (dataSelection.isSingleTransaction()) {
                desc.append("。已启用「整库单事务」：全部表放在一个事务里，任一表失败都会回滚本次全部数据。");
                warnings.add("已启用「整库单事务」：数据合并要么全部成功、要么全部回滚；大库会长时间锁表，请确认目标库是副本。");
            } else {
                desc.append("。数据同步按表独立提交，某张表失败会回滚该表并停止后续步骤。");
            }
            if (counts.truncatedTables > 0) {
                warnings.add(counts.truncatedTables + " 张表触达「每表最大行数」限制，行差异可能不完整。");
            }
            MergeStep step = MergeStep.builder()
                    .index(steps.size() + 1)
                    .phase(MergeStep.Phase.DATA)
                    .title("数据合并：" + counts.tables + " 张表 / " + counts.total() + " 行")
                    .description(desc.toString())
                    .statementCount(counts.total())
                    .build();
            steps.add(step);
        }
        if (dataDiff != null && counts.total() > 0 && counts.inserts > 0) {
            try {
                com.dbm.sync.UniqueKeyPrecheckService.Report report =
                        precheckService.precheck(target, dataDiff, dataSelection);
                int conflictTables = report.conflictTables();
                if (conflictTables > 0) {
                    warnings.add("唯一键预检：待升级库已有 " + conflictTables + " 张表的唯一键值与待插入行冲突（约 "
                            + report.conflictRows() + " 行），合并时这些表很可能失败；建议先排除这些表或清理副本冲突行。");
                    int shown = 0;
                    for (com.dbm.sync.UniqueKeyPrecheckService.Conflict conflict : report.conflicts()) {
                        warnings.add("唯一键冲突：" + conflict.table() + " · 索引 " + conflict.indexName()
                                + " · 约 " + conflict.conflictRows() + " 行 · 样例 " + conflict.sampleKey());
                        if (++shown >= 5) {
                            break;
                        }
                    }
                }
                if (report.truncated()) {
                    warnings.add("唯一键预检只覆盖了部分表（已检查 " + report.checkedTables() + "/"
                            + report.candidateTables() + " 张），合并时仍可能遇到唯一键冲突。");
                }
            } catch (RuntimeException ex) {
                warnings.add("唯一键预检未完成（" + ex.getMessage() + "），合并时仍可能遇到唯一键冲突。");
            }
        }
        run.setSteps(steps);
        run.setWarnings(warnings);
        runs.save(run);
        audit.info("MERGE_PREPARE", resolvedTargetDb,
                "run=" + run.getId() + " 结构语句=" + schemaStatements.size() + " 数据行=" + counts.total());
        return run;
    }

    // ------------------------------------------------------------------ 执行

    /** 在待升级库上按步骤执行合并；进度 0-65% 结构、65-100% 数据。 */
    public MergeRun execute(String runId, ProgressSink sink) throws Exception {
        MergeRun run = runs.findRequired(runId);
        Profile target = requireMergeTarget(run);
        guard.assertWritable(target, "合并演练执行");
        SchemaDiff schemaDiff = run.getSchemaDiffId() == null ? null
                : schemaDiffs.findRequired(run.getSchemaDiffId());
        DataDiff dataDiff = run.getDataDiffId() == null ? null
                : dataDiffs.findRequired(run.getDataDiffId());
        if (dataDiff != null) {
            DataDiffLegacyGuard.requireCurrent(dataDiff);
        }
        SchemaSelection schemaSelection = WebSupport.schemaSelection(
                run.getSchemaSelection() == null ? Map.of() : run.getSchemaSelection());
        DataSelection dataSelection = WebSupport.dataSelection(
                run.getDataSelection() == null ? Map.of() : run.getDataSelection());
        List<SqlStatement> statements = schemaDiff == null ? List.of()
                : schemaScriptService.planStatements(schemaDiff, schemaSelection, target.getDbType());

        run.setStatus(MergeRun.Status.RUNNING);
        run.setStartedAt(Instant.now());
        run.setFinishedAt(null);
        run.setDurationMs(0);
        run.setMessage(null);
        for (MergeStep step : run.getSteps()) {
            step.setStatus(MergeStep.Status.PENDING);
            step.setMessage(null);
            step.setAffectedRows(0);
            step.setStartedAt(null);
            step.setFinishedAt(null);
            step.setDurationMs(0);
        }
        runs.save(run);
        audit.allowed("MERGE_EXECUTE", run.getTargetDatabase(),
                "run=" + run.getId() + " 结构语句=" + statements.size());

        int executedStatements = 0;
        long affectedRows = 0;
        long startedAt = System.currentTimeMillis();
        try {
            MergeStep schemaStep = stepOf(run, MergeStep.Phase.SCHEMA);
            if (schemaStep != null) {
                beginStep(run, schemaStep);
                sink.progress(0, 100, "结构合并：执行 " + statements.size() + " 条语句…");
                int executed = schemaSyncService.apply(target, statements, new StepSink(sink, 0, 65, "结构合并"));
                executedStatements = executed;
                schemaStep.setStatementCount(executed);
                successStep(schemaStep, "已执行 " + executed + " 条语句");
                runs.save(run);
            }
            MergeStep dataStep = stepOf(run, MergeStep.Phase.DATA);
            if (dataStep != null && dataDiff != null) {
                // 结构合并可能给「待升级库」新增了列；之前的数据 diff 是在旧结构上采集的，
                // 更新语句会漏掉这些新列，因此结构步骤成功后重新比对一次数据（含新列），
                // 保证「界面合并」与「导出脚本」都基于合并后的真实结构。
                DataDiff refreshed = refreshDataDiff(run, dataDiff, dataSelection, sink);
                if (refreshed != null) {
                    dataDiff = refreshed;
                    run.setDataDiffId(refreshed.getId());
                    runs.save(run);
                }
                beginStep(run, dataStep);
                sink.progress(66, 100, "数据合并：同步行差异…");
                affectedRows = dataSyncService.apply(target, dataDiff, dataSelection,
                        new StepSink(sink, 66, 33, "数据合并"));
                dataStep.setAffectedRows(affectedRows);
                successStep(dataStep, "已同步 " + affectedRows + " 行");
                runs.save(run);
            }
            run.setStatus(MergeRun.Status.SUCCESS);
            run.setMessage("合并完成：结构语句 " + executedStatements + " 条，数据行 " + affectedRows + " 行");
        } catch (Exception e) {
            failCurrentStep(run, e);
            run.setStatus(MergeRun.Status.FAILED);
            run.setMessage("合并失败：" + rootMessage(e));
            run.setFinishedAt(Instant.now());
            run.setDurationMs(System.currentTimeMillis() - startedAt);
            runs.save(run);
            audit.error("MERGE_EXECUTE_FAILED", run.getTargetDatabase(), rootMessage(e));
            throw e;
        }
        run.setFinishedAt(Instant.now());
        run.setDurationMs(System.currentTimeMillis() - startedAt);
        runs.save(run);
        sink.progress(100, 100, "合并完成");
        audit.info("MERGE_EXECUTE_DONE", run.getTargetDatabase(),
                "run=" + run.getId() + " 结构=" + executedStatements + " 数据=" + affectedRows);
        return run;
    }

    // -------------------------------------------------------------- 导出脚本

    /** 数据步骤的外键保护语句（前置禁用 / 后置校验恢复），保证「脚本步骤 = 工具执行步骤」。 */
    record FkGuard(List<String> disable, List<String> restore) {
    }

    /**
     * 找出「子表与父表都在本次数据同步范围」的外键；工具执行时会临时禁用它们（打破外键环），
     * 结束后立即 WITH CHECK 校验恢复，导出脚本必须包含相同的语句。
     */
    FkGuard foreignKeyGuard(Profile target, DataDiff dataDiff, DataSelection selection) {
        if (dataDiff == null || target == null || target.getDbType() != DbType.SQLSERVER) {
            return new FkGuard(List.of(), List.of());
        }
        java.util.Set<String> scope = new java.util.LinkedHashSet<>();
        if (dataDiff.getTables() != null) {
            for (TableDataDiff table : dataDiff.getTables()) {
                if (table.isSelected() && table.hasDiff() && !table.isIgnored()
                        && selection.tableSelected(table.key())) {
                    scope.add(table.key().trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        if (scope.size() < 2) {
            return new FkGuard(List.of(), List.of());
        }
        List<String> disable = new ArrayList<>();
        List<String> restore = new ArrayList<>();
        String sql = "SELECT OBJECT_SCHEMA_NAME(parent_object_id) AS cs, OBJECT_NAME(parent_object_id) AS ct, "
                + "OBJECT_SCHEMA_NAME(referenced_object_id) AS ps, OBJECT_NAME(referenced_object_id) AS pt, name "
                + "FROM sys.foreign_keys";
        try (Connection connection = connectionFactory.openReadOnly(target);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                String childKey = (rs.getString("cs") + "." + rs.getString("ct"))
                        .toLowerCase(java.util.Locale.ROOT);
                String parentKey = (rs.getString("ps") + "." + rs.getString("pt"))
                        .toLowerCase(java.util.Locale.ROOT);
                if (!scope.contains(childKey) || !scope.contains(parentKey)) {
                    continue;
                }
                String qualified = DbDialect.qualify(DbType.SQLSERVER, rs.getString("cs"), rs.getString("ct"));
                String fkName = DbDialect.quote(DbType.SQLSERVER, rs.getString("name"));
                disable.add("ALTER TABLE " + qualified + " NOCHECK CONSTRAINT " + fkName + ";");
                restore.add("ALTER TABLE " + qualified + " WITH CHECK CHECK CONSTRAINT " + fkName + ";");
            }
        } catch (Exception ex) {
            log.warn("导出脚本时读取外键关系失败，脚本将不包含外键保护语句：{}", ex.getMessage());
            return new FkGuard(List.of(), List.of());
        }
        return new FkGuard(disable, restore);
    }

    /**
     * 结构合并结束后重新比对一次数据：结构变更（尤其是新增列）会让合并前采集的行差异失真，
     * 例如「待升级库」刚补上的列在合并后仍为 NULL，需要用基准库的值更新。
     * 新差异会落盘（含行存储），后续数据同步与导出脚本都基于它，保证「执行 = 导出」。
     */
    private DataDiff refreshDataDiff(MergeRun run, DataDiff previous, DataSelection selection, ProgressSink sink) {
        Profile baseline = run.getBaselineProfileId() == null ? null
                : profiles.find(run.getBaselineProfileId()).orElse(null);
        if (baseline == null) {
            return null;
        }
        Profile target = resolveTarget(run);
        List<String> tableKeys = selection.getTableKeys();
        if (tableKeys == null || tableKeys.isEmpty()) {
            tableKeys = new ArrayList<>();
            for (TableDataDiff table : previous.getTables()) {
                if (table.isSelected() && table.hasDiff() && selection.tableSelected(table.key())) {
                    tableKeys.add(table.key());
                }
            }
        }
        if (tableKeys.isEmpty()) {
            return null;
        }
        try {
            sink.log("结构合并完成，正在按新结构重新比对数据（含新增列）…");
            DataDiff fresh = dataDiffService.compare(baseline, target, tableKeys, sink);
            fresh.setOldProfileId(baseline.getId());
            fresh.setOldProfileName(baseline.displayName());
            fresh.setNewProfileId(target.getId());
            fresh.setNewProfileName(target.displayName());
            dataDiffs.save(fresh);
            sink.log("已按合并后的结构重新比对数据：" + fresh.getTablesWithDiff() + " 张表有差异，待插入 "
                    + fresh.getTotalInserted() + " 行、待更新 " + fresh.getTotalUpdated() + " 行");
            return fresh;
        } catch (Exception ex) {
            log.warn("结构合并后重新比对数据失败，继续使用合并前的数据差异：{}", ex.getMessage());
            sink.log("重新比对数据失败（" + ex.getMessage() + "），继续使用合并前的数据差异。");
            return null;
        }
    }

    /**
     * 正式执行目标：优先取副本连接绑定的「来源正式旧库」；没有绑定关系时回退到角色为正式旧库的连接。
     * 脚本内容不含库名前缀，因此同一份脚本既能在副本演练库执行，也能在正式旧库执行。
     */
    public String formalTargetLabelFor(Profile replica) {
        try {
            if (replica != null && replica.getParentProfileId() != null) {
                Profile parent = profiles.find(replica.getParentProfileId()).orElse(null);
                if (parent != null) {
                    return nullSafe(parent.getDatabase())
                            + "（正式旧库，由 DBA 执行；执行前请先备份）";
                }
            }
            return profiles.findByRole(Role.OLD).stream()
                    .map(profile -> nullSafe(profile.getDatabase()) + "（正式旧库，由 DBA 执行；执行前请先备份）")
                    .findFirst()
                    .orElse("正式旧库（由 DBA 确认后执行；执行前请先备份）");
        } catch (RuntimeException ex) {
            return "正式旧库（由 DBA 确认后执行；执行前请先备份）";
        }
    }

    /** 合并只能写入「旧库副本」：正式旧库 / 新库 / 其他连接一律拒绝。 */
    public Profile requireMergeTarget(MergeRun run) {
        Profile target = resolveTarget(run);
        requireReplicaTarget(target, "合并演练");
        return target;
    }

    private void requireReplicaTarget(Profile target, String operation) {
        if (target.getRole() != Role.REPLICA) {
            throw new IllegalArgumentException(operation + "只能对「旧库副本」执行：正式旧库（升级目标）不允许直接合并。"
                    + "请先在「备份还原副本」里生成副本，再到「连接管理」把该副本连接的类型改为「旧库副本」并绑定来源正式旧库。");
        }
    }

    /** 导出带「步骤 + 操作说明 + 校验方式」的正式合并脚本，并与记录绑定。 */
    public String exportScript(String runId) {
        MergeRun run = runs.findRequired(runId);
        Profile target = requireMergeTarget(run);
        guard.assertWritable(target, "合并脚本导出");
        SchemaDiff schemaDiff = run.getSchemaDiffId() == null ? null
                : schemaDiffs.findRequired(run.getSchemaDiffId());
        DataDiff dataDiff = run.getDataDiffId() == null ? null
                : dataDiffs.findRequired(run.getDataDiffId());
        if (dataDiff != null) {
            DataDiffLegacyGuard.requireCurrent(dataDiff);
        }
        SchemaSelection schemaSelection = WebSupport.schemaSelection(
                run.getSchemaSelection() == null ? Map.of() : run.getSchemaSelection());
        DataSelection dataSelection = WebSupport.dataSelection(
                run.getDataSelection() == null ? Map.of() : run.getDataSelection());

        List<SqlStatement> statements = schemaDiff == null ? List.of()
                : schemaScriptService.planStatements(schemaDiff, schemaSelection, target.getDbType());
        SqlScript dataScript = dataDiff == null ? null : dataScriptService.buildScript(dataDiff,
                dataSelection, target.getDbType(), run.getTargetDatabase(), run.getBaselineDatabase());

        StringBuilder text = new StringBuilder();
        text.append("-- ============================================================================\n");
        text.append("-- ").append(run.getTitle()).append('\n');
        text.append("-- 生成时间   : ").append(Instant.now()).append('\n');
        text.append("-- 基准库(期望): ").append(nullSafe(run.getBaselineProfileName()))
                .append(" · 数据库 ").append(nullSafe(run.getBaselineDatabase())).append('\n');
        text.append("-- 合并目标库 : ").append(nullSafe(run.getTargetProfileName()))
                .append(" · 数据库 ").append(nullSafe(run.getTargetDatabase())).append('\n');
        text.append("-- 正式执行目标: ").append(formalTargetLabelFor(target)).append('\n');
        text.append("-- 结构比对   : ").append(nullSafe(run.getSchemaDiffId())).append('\n');
        text.append("-- 数据比对   : ").append(nullSafe(run.getDataDiffId())).append('\n');
        text.append("--\n");
        text.append("-- 执行说明：\n");
        text.append("--   1) 执行前请先完整备份目标库（BACKUP DATABASE ... WITH COPY_ONLY），并确认没有业务在写入。\n");
        text.append("--   2) 按「步骤 1 / 步骤 2」的顺序执行；每个步骤是一个独立阶段，失败后先回滚再排查。\n");
        text.append("--   3) 执行完成后，用工具重新做一次「表结构比对」与「数据比对」，确认差异为 0。\n");
        text.append("--   4) 该脚本与「合并向导」在副本上执行的步骤完全一致；脚本内容不含库名前缀，")
                .append("请在正式旧库上执行（上面的「合并目标库」只是演练验证库）。\n");
        text.append("--   5) 若某步执行失败或校验不通过，请立即停止并按备份回滚，不要跳过步骤继续执行。\n");
        text.append("-- ============================================================================\n\n");

        int stepNo = 0;
        if (!statements.isEmpty()) {
            stepNo++;
            text.append("-- ============================================================================\n");
            text.append("-- 步骤 ").append(stepNo).append("：结构合并（共 ").append(statements.size()).append(" 条语句）\n");
            text.append("-- 说明：按依赖顺序执行 DDL；任一条失败请停止并回滚，不要继续执行后续步骤。\n");
            text.append("-- ============================================================================\n");
            String section = null;
            for (SqlStatement statement : statements) {
                if (!statement.isEnabled()) {
                    continue;
                }
                if (!equalsNullSafe(section, statement.getSection())) {
                    section = statement.getSection();
                    text.append("\n-- ---- ").append(nullSafe(section)).append('\n');
                }
                text.append("-- ").append(nullSafe(statement.getDescription()))
                        .append("（风险 ").append(statement.getRisk()).append("）\n");
                text.append(terminate(statement.getSql())).append('\n');
            }
            text.append('\n');
        }
        if (dataScript != null && dataScript.getStatements() != null && !dataScript.getStatements().isEmpty()) {
            stepNo++;
            FkGuard fkGuard = foreignKeyGuard(target, dataDiff, dataSelection);
            text.append("-- ============================================================================\n");
            text.append("-- 步骤 ").append(stepNo).append("：数据合并（共 ")
                    .append(dataScript.getStatements().size()).append(" 条语句）\n");
            text.append("-- 说明：按匹配键（业务唯一键或主键）逐行同步；建议放在事务里执行，失败则整批回滚。\n");
            text.append("-- ============================================================================\n");
            if (!fkGuard.disable().isEmpty()) {
                text.append("\n-- ---- 外键保护：临时禁用（子表与父表都在本次同步范围内，存在外键环）\n");
                for (String sql : fkGuard.disable()) {
                    text.append(sql).append('\n');
                }
            }
            String section = null;
            for (SqlStatement statement : dataScript.getStatements()) {
                if (!statement.isEnabled()) {
                    continue;
                }
                if (!equalsNullSafe(section, statement.getSection())) {
                    section = statement.getSection();
                    text.append("\n-- ---- ").append(nullSafe(section)).append('\n');
                }
                text.append(terminate(statement.getSql())).append('\n');
            }
            if (!fkGuard.restore().isEmpty()) {
                text.append("\n-- ---- 外键保护：校验恢复（必须执行；若校验失败说明仍有父表数据缺失）\n");
                for (String sql : fkGuard.restore()) {
                    text.append(sql).append('\n');
                }
            }
            text.append('\n');
            if (dataDiff != null && dataSelection.isIncludeDeletes() && hasDeletes(dataDiff)) {
                text.append("-- 注意：该步骤包含 DELETE 语句（删除多余行），执行前请核对。\n\n");
            }
        }
        if (run.getWarnings() != null && !run.getWarnings().isEmpty()) {
            text.append("-- ============================================================================\n");
            text.append("-- 注意事项\n");
            for (String warning : run.getWarnings()) {
                text.append("--   * ").append(warning).append('\n');
            }
            text.append("-- ============================================================================\n\n");
        }
        if (stepNo == 0) {
            text.append("-- （没有需要执行的变更）\n");
        }

        String relative = runs.writeScript(run.getId(), text.toString());
        run.setExportedScript(relative);
        run.setExportedAt(Instant.now());
        runs.save(run);
        audit.info("MERGE_SCRIPT_EXPORT", run.getId(), relative + " 步骤数=" + stepNo);
        return text.toString();
    }

    // ------------------------------------------------------------------ 查询

    public MergeRun find(String id) {
        return runs.findRequired(id);
    }

    public List<MergeRun> list() {
        return runs.list();
    }

    public String scriptText(String id) {
        MergeRun run = runs.findRequired(id);
        String text = runs.readScript(run.getId());
        return text != null ? text : exportScript(run.getId());
    }

    /** 删除一条合并演练记录（只删本地文件，不触碰任何数据库）。 */
    public void delete(String id) {
        MergeRun run = runs.findRequired(id);
        runs.delete(run.getId());
        audit.info("MERGE_RUN_DELETE_LOCAL", run.getTargetDatabase(), "run=" + run.getId());
    }

    // ---------------------------------------------------------------- 内部工具

    private Profile resolveTarget(MergeRun run) {
        Profile target = profiles.findRequired(run.getTargetProfileId());
        if (run.getTargetDatabase() != null && !run.getTargetDatabase().equalsIgnoreCase(target.getDatabase())) {
            target = target.toBuilder().database(run.getTargetDatabase()).build();
        }
        return target;
    }

    private static MergeStep stepOf(MergeRun run, MergeStep.Phase phase) {
        for (MergeStep step : run.getSteps()) {
            if (step.getPhase() == phase) {
                return step;
            }
        }
        return null;
    }

    private static void beginStep(MergeRun run, MergeStep step) {
        step.setStatus(MergeStep.Status.RUNNING);
        step.setStartedAt(Instant.now());
        step.setFinishedAt(null);
        step.setDurationMs(0);
    }

    private static void successStep(MergeStep step, String message) {
        step.setStatus(MergeStep.Status.SUCCESS);
        step.setMessage(message);
        step.setFinishedAt(Instant.now());
        step.setDurationMs(duration(step.getStartedAt(), step.getFinishedAt()));
    }

    private static void failCurrentStep(MergeRun run, Exception error) {
        for (MergeStep step : run.getSteps()) {
            if (step.getStatus() == MergeStep.Status.RUNNING) {
                step.setStatus(MergeStep.Status.FAILED);
                step.setMessage(rootMessage(error));
                step.setFinishedAt(Instant.now());
                step.setDurationMs(duration(step.getStartedAt(), step.getFinishedAt()));
                break;
            }
        }
    }

    private static long duration(Instant start, Instant end) {
        if (start == null || end == null) {
            return 0;
        }
        return Math.max(0, end.toEpochMilli() - start.toEpochMilli());
    }

    private RowCounts countRows(DataDiff diff, DataSelection selection) {
        RowCounts counts = new RowCounts();
        if (diff == null || diff.getTables() == null) {
            return counts;
        }
        for (TableDataDiff table : diff.getTables()) {
            if (table.isIgnored() || !selection.tableSelected(table.key())) {
                continue;
            }
            long inserts = selection.isIncludeInserts() ? cap(table.getInserted(), selection.getMaxRowsPerTable()) : 0;
            long updates = selection.isIncludeUpdates() ? cap(table.getUpdated(), selection.getMaxRowsPerTable()) : 0;
            long deletes = selection.isIncludeDeletes() ? cap(table.getDeleted(), selection.getMaxRowsPerTable()) : 0;
            long tableTotal = inserts + updates + deletes;
            if (tableTotal <= 0) {
                continue;
            }
            counts.tables++;
            counts.inserts += inserts;
            counts.updates += updates;
            counts.deletes += deletes;
            counts.includeUpdates = counts.includeUpdates || updates > 0;
            counts.includeDeletes = counts.includeDeletes || deletes > 0;
            if (table.isTruncated()) {
                counts.truncatedTables++;
            }
        }
        return counts;
    }

    private static long cap(long value, int max) {
        if (max <= 0) {
            return value;
        }
        return Math.min(value, max);
    }

    private static boolean hasDeletes(DataDiff diff) {
        if (diff == null || diff.getTables() == null) {
            return false;
        }
        for (TableDataDiff table : diff.getTables()) {
            if (!table.isIgnored() && table.getDeleted() > 0) {
                return true;
            }
        }
        return false;
    }

    /** 默认勾选：比对里所有「有差异」的表，每个表的列/索引/约束都取全部（null = 全部改动）。 */
    private static List<com.dbm.ddl.SchemaSelection.TableSelection> defaultTables(SchemaDiff diff) {
        List<com.dbm.ddl.SchemaSelection.TableSelection> tables = new ArrayList<>();
        if (diff == null || diff.getTables() == null) {
            return tables;
        }
        for (com.dbm.domain.TableDiff table : diff.getTables()) {
            if (table.getChange() == com.dbm.domain.ChangeType.UNCHANGED) {
                continue;
            }
            com.dbm.ddl.SchemaSelection.TableSelection selection =
                    new com.dbm.ddl.SchemaSelection.TableSelection(table.key());
            selection.selectAll();
            tables.add(selection);
        }
        return tables;
    }

    private static long countTables(SchemaDiff diff, SchemaSelection selection) {
        if (diff == null || diff.getTables() == null) {
            return 0;
        }
        long total = 0;
        for (com.dbm.domain.TableDiff table : diff.getTables()) {
            if (table.getChange() != com.dbm.domain.ChangeType.UNCHANGED && selection.isSelected(table.key())) {
                total++;
            }
        }
        return total;
    }

    private static String describeSections(Map<String, Integer> sections) {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, Integer> entry : sections.entrySet()) {
            if (builder.length() > 0) {
                builder.append('、');
            }
            builder.append(entry.getKey()).append(' ').append(entry.getValue()).append(" 条");
        }
        return builder.toString();
    }

    private static String terminate(String sql) {
        if (sql == null) {
            return ";";
        }
        String text = sql.strip();
        return text.endsWith(";") ? text : text + ";";
    }

    private static boolean equalsNullSafe(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private static String nullSafe(String value) {
        return value == null ? "—" : value;
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    /** 把子步骤的进度线性映射到整体进度区间。 */
    private static final class StepSink implements ProgressSink {
        private final ProgressSink delegate;
        private final int base;
        private final int span;
        private final String label;

        private StepSink(ProgressSink delegate, int base, int span, String label) {
            this.delegate = delegate;
            this.base = base;
            this.span = span;
            this.label = label;
        }

        @Override
        public void progress(int current, int total, String message) {
            int percent = total <= 0 ? 0 : (int) Math.round(current * (double) span / total);
            int outer = Math.max(0, Math.min(100, base + percent));
            delegate.progress(outer, 100, label + "：" + (message == null ? "" : message));
        }

        @Override
        public void log(String message) {
            delegate.log(message);
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled();
        }

        @Override
        public void checkCancelled() {
            delegate.checkCancelled();
        }
    }

    private static final class RowCounts {
        private long inserts;
        private long updates;
        private long deletes;
        private int tables;
        private int truncatedTables;
        private boolean includeUpdates;
        private boolean includeDeletes;

        private long total() {
            return inserts + updates + deletes;
        }
    }
}


