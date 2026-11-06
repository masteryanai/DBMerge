package com.dbm.merge;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.dbm.ddl.DataScriptService;
import com.dbm.ddl.DataSelection;
import com.dbm.ddl.SchemaScriptService;
import com.dbm.ddl.SchemaSelection;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.MergeBatch;
import com.dbm.domain.MergeRun;
import com.dbm.domain.Profile;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.safety.AuditService;
import com.dbm.safety.DatabaseGuard;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.MergeBatchRepository;
import com.dbm.store.MergeRunRepository;
import com.dbm.store.ProfileRepository;
import com.dbm.store.SchemaDiffRepository;
import com.dbm.web.controller.WebSupport;

/**
 * 把多次「合并演练」合并成一份完整脚本。
 *
 * <p>分步合并是常态：操作人员可能先合并结构、再分几批合并数据。最终交给 DBA 的应当是
 * 串起来的一整份脚本，因此这里按演练执行时间顺序拼接每一段，并在段首用中文说明
 * 「这是哪一步、做了什么」。同一句 SQL 在多个段落中重复出现时只执行一次，并加注释说明。</p>
 */
@Service
public class MergeCombinedService {

    private static final Logger log = LoggerFactory.getLogger(MergeCombinedService.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MergeRunRepository runs;
    private final MergeBatchRepository batches;
    private final ProfileRepository profiles;
    private final SchemaDiffRepository schemaDiffs;
    private final DataDiffRepository dataDiffs;
    private final SchemaScriptService schemaScriptService;
    private final DataScriptService dataScriptService;
    private final DatabaseGuard guard;
    private final MergeService mergeService;
    private final AuditService audit;

    public MergeCombinedService(MergeRunRepository runs,
                                MergeBatchRepository batches,
                                ProfileRepository profiles,
                                SchemaDiffRepository schemaDiffs,
                                DataDiffRepository dataDiffs,
                                SchemaScriptService schemaScriptService,
                                DataScriptService dataScriptService,
                                DatabaseGuard guard,
                                MergeService mergeService,
                                AuditService audit) {
        this.runs = runs;
        this.batches = batches;
        this.profiles = profiles;
        this.schemaDiffs = schemaDiffs;
        this.dataDiffs = dataDiffs;
        this.schemaScriptService = schemaScriptService;
        this.dataScriptService = dataScriptService;
        this.guard = guard;
        this.mergeService = mergeService;
        this.audit = audit;
    }

    /** 合并导出的结果。 */
    public record Combined(List<MergeRun> segments, String text, int statementCount) {
    }

    public Combined build(List<String> runIds) {
        List<MergeRun> selected = select(runIds);
        Profile target = mergeService.requireMergeTarget(selected.get(0));
        guard.assertWritable(target, "合并脚本合并导出");
        for (MergeRun run : selected) {
            if (run.getStatus() != MergeRun.Status.SUCCESS) {
                throw new IllegalArgumentException("只能合并导出执行成功的演练记录："
                        + run.getTitle() + "（当前状态 " + run.getStatus() + "）。");
            }
            Profile runTarget = mergeService.requireMergeTarget(run);
            if (!equalsNullSafe(runTarget.getId(), target.getId())
                    || !equalsNullSafe(run.getTargetDatabase(), selected.get(0).getTargetDatabase())) {
                throw new IllegalArgumentException("所选演练的「待升级库」不一致，无法合并成一份脚本："
                        + "请只选择同一个副本库上的演练记录。");
            }
            if (!equalsNullSafe(run.getBaselineDatabase(), selected.get(0).getBaselineDatabase())) {
                throw new IllegalArgumentException("所选演练的「基准库」不一致，无法合并成一份脚本。");
            }
        }

        StringBuilder text = new StringBuilder();
        MergeRun last = selected.get(selected.size() - 1);
        text.append("-- ============================================================================\n");
        text.append("-- 数据库升级合并脚本（由 ").append(selected.size()).append(" 次演练合并生成）\n");
        text.append("-- 生成时间   : ").append(LocalDateTime.now().format(TIME)).append('\n');
        text.append("-- 基准库(期望): ").append(nullSafe(last.getBaselineProfileName()))
                .append(" · 数据库 ").append(nullSafe(last.getBaselineDatabase())).append('\n');
        text.append("-- 演练目标库 : ").append(nullSafe(last.getTargetProfileName()))
                .append(" · 数据库 ").append(nullSafe(last.getTargetDatabase())).append('\n');
        text.append("-- 正式执行目标: ").append(mergeService.formalTargetLabelFor(target)).append('\n');
        text.append("-- 段落数     : ").append(selected.size())
                .append("（每段对应一次演练，按执行时间顺序排列）\n");
        text.append("--\n");
        text.append("-- 目录：\n");
        int index = 0;
        for (MergeRun run : selected) {
            index++;
            text.append("--   第 ").append(index).append(" 段：").append(nullSafe(run.getTitle()))
                    .append("（执行时间 ").append(timeText(run.getFinishedAt())).append("，记录 ")
                    .append(nullSafe(run.getId())).append("）\n");
        }
        text.append("--\n");
        text.append("-- 执行说明：\n");
        text.append("--   1) 执行前请先完整备份正式旧库（BACKUP DATABASE ... WITH COPY_ONLY），并确认没有业务在写入。\n");
        text.append("--   2) 按「第 1 段 / 第 2 段 …」的顺序执行；每段内含「步骤 1 结构合并」「步骤 2 数据合并」。\n");
        text.append("--   3) 脚本中的语句与合并向导在副本上执行的步骤完全一致，重复语句已去重并注释说明。\n");
        text.append("--   4) 结构合并失败会整体回滚；数据合并建议按段提交，失败时先回滚再排查，不要跳过继续执行。\n");
        text.append("--   5) 执行完成后，用工具重新做一次「表结构比对」与「数据比对」，确认差异为 0。\n");
        text.append("--   6) 若某步执行失败或校验不通过，请立即停止并按备份回滚。\n");
        text.append("-- ============================================================================\n");

        int stepNo = 0;
        int segmentNo = 0;
        Set<String> seenSql = new LinkedHashSet<>();
        for (MergeRun run : selected) {
            segmentNo++;
            text.append('\n');
            text.append("-- ############################################################################\n");
            text.append("-- 第 ").append(segmentNo).append(" 段：").append(nullSafe(run.getTitle())).append('\n');
            text.append("-- 说明：对应 ").append(timeText(run.getFinishedAt()))
                    .append(" 在副本库 ").append(nullSafe(run.getTargetDatabase())).append(" 上的演练记录 ")
                    .append(nullSafe(run.getId())).append("。\n");
            if (run.getSchemaDiffId() != null || run.getDataDiffId() != null) {
                text.append("-- 比对来源：结构 ").append(nullSafe(run.getSchemaDiffId()))
                        .append(" / 数据 ").append(nullSafe(run.getDataDiffId())).append('\n');
            }
            text.append("-- ############################################################################\n");
            stepNo = appendRunBody(text, run, target, stepNo, seenSql);
        }
        if (stepNo == 0) {
            text.append("\n-- （所选演练没有需要执行的变更）\n");
        }

        int statements = countStatements(text.toString());
        audit.info("MERGE_SCRIPT_COMBINED", String.join(",", idsOf(selected)),
                "段落=" + selected.size() + " 语句=" + statements);
        return new Combined(selected, text.toString(), statements);
    }

    // ---------------------------------------------------------------- 批次记录

    /** 生成合并导出脚本并落盘为「批次记录」，供历史列表追溯、再次下载与删除。 */
    public MergeBatch create(List<String> runIds) {
        Combined combined = build(runIds);
        List<MergeRun> segments = combined.segments();
        Profile target = mergeService.requireMergeTarget(segments.get(0));
        String id = "mb" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String text = combined.text();
        int lines = (int) text.lines().count();
        MergeBatch batch = MergeBatch.builder()
                .id(id)
                .title("合并导出批次 · " + segments.size() + " 段")
                .createdAt(Instant.now())
                .runIds(idsOf(segments))
                .segmentCount(segments.size())
                .statementCount(combined.statementCount())
                .lineCount(lines)
                .charCount(text.length())
                .baselineLabel(nullSafe(segments.get(0).getBaselineProfileName())
                        + " · " + nullSafe(segments.get(0).getBaselineDatabase()))
                .targetLabel(nullSafe(segments.get(0).getTargetProfileName())
                        + " · " + nullSafe(segments.get(0).getTargetDatabase()))
                .formalTargetLabel(mergeService.formalTargetLabelFor(target))
                .build();
        batch.setFileName("dbmerge-merge-combined-" + id + "-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")) + ".sql");
        batches.writeScript(id, text);
        batches.save(batch);
        audit.info("MERGE_BATCH_CREATE", id, "段落=" + batch.getSegmentCount()
                + " 语句=" + batch.getStatementCount() + " 演练=" + String.join(",", batch.getRunIds()));
        log.info("合并导出批次已保存: {} ({} 段, {} 条语句)", id, batch.getSegmentCount(), batch.getStatementCount());
        return batch;
    }

    public List<MergeBatch> listBatches() {
        return batches.list();
    }

    public MergeBatch findBatch(String id) {
        return batches.findRequired(id);
    }

    /** 读取批次脚本；不存在时抛异常（避免下载到空文件）。 */
    public String readBatchScript(MergeBatch batch) {
        String text = batches.readScript(batch.getId());
        if (text == null) {
            throw new IllegalArgumentException("合并导出批次的脚本文件不存在: " + batch.getId());
        }
        return text;
    }

    public void deleteBatch(String id) {
        MergeBatch batch = batches.findRequired(id);
        batches.delete(batch.getId());
        audit.info("MERGE_BATCH_DELETE", batch.getId(), "段落=" + batch.getSegmentCount());
    }

    // ---------------------------------------------------------------- 渲染

    /** 渲染一次演练的结构 + 数据步骤（与单次导出使用同一份计划），返回下一个步骤号。 */
    private int appendRunBody(StringBuilder text, MergeRun run, Profile target, int firstStepNo, Set<String> seenSql) {
        SchemaDiff schemaDiff = run.getSchemaDiffId() == null ? null
                : schemaDiffs.findRequired(run.getSchemaDiffId());
        DataDiff dataDiff = run.getDataDiffId() == null ? null
                : dataDiffs.findRequired(run.getDataDiffId());
        SchemaSelection schemaSelection = WebSupport.schemaSelection(
                run.getSchemaSelection() == null ? Map.of() : run.getSchemaSelection());
        DataSelection dataSelection = WebSupport.dataSelection(
                run.getDataSelection() == null ? Map.of() : run.getDataSelection());
        List<SqlStatement> statements = schemaDiff == null ? List.of()
                : schemaScriptService.planStatements(schemaDiff, schemaSelection, target.getDbType());
        SqlScript dataScript = dataDiff == null ? null : dataScriptService.buildScript(dataDiff,
                dataSelection, target.getDbType(), run.getTargetDatabase(), run.getBaselineDatabase());

        int stepNo = firstStepNo;
        if (!statements.isEmpty()) {
            stepNo++;
            text.append("-- ============================================================================\n");
            text.append("-- 步骤 ").append(stepNo).append("：结构合并（共 ")
                    .append(statements.size()).append(" 条语句）\n");
            text.append("-- 说明：按依赖顺序执行 DDL；本步骤任一条失败请停止并回滚，不要继续执行。\n");
            text.append("-- ============================================================================\n");
            String section = null;
            for (SqlStatement statement : statements) {
                if (!statement.isEnabled()) {
                    continue;
                }
                if (!seenSql.add(normalizeSql(statement.getSql()))) {
                    text.append("-- （重复语句已跳过：").append(nullSafe(statement.getDescription())).append("）\n");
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
            MergeService.FkGuard fkGuard = mergeService.foreignKeyGuard(target, dataDiff, dataSelection);
            text.append("-- ============================================================================\n");
            text.append("-- 步骤 ").append(stepNo).append("：数据合并（共 ")
                    .append(dataScript.getStatements().size()).append(" 条语句）\n");
            text.append("-- 说明：按主键逐行同步；建议放在事务里执行，失败则整批回滚。\n");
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
                if (!seenSql.add(normalizeSql(statement.getSql()))) {
                    text.append("-- （重复语句已跳过：同一行已在前面段落同步过）\n");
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
            text.append("-- ---- 本段注意事项\n");
            for (String warning : run.getWarnings()) {
                text.append("--   * ").append(nullSafe(warning)).append('\n');
            }
            text.append('\n');
        }
        return stepNo;
    }

    // ---------------------------------------------------------------- 工具

    private List<MergeRun> select(List<String> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            throw new IllegalArgumentException("请先选择要合并导出的演练记录。");
        }
        List<MergeRun> selected = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String id : runIds) {
            if (id == null || id.isBlank() || !seen.add(id.strip())) {
                continue;
            }
            selected.add(runs.findRequired(id.strip()));
        }
        selected.sort(Comparator
                .comparing(MergeRun::getFinishedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(MergeRun::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())));
        return selected;
    }

    private static List<String> idsOf(List<MergeRun> list) {
        List<String> ids = new ArrayList<>(list.size());
        for (MergeRun run : list) {
            ids.add(run.getId());
        }
        return ids;
    }

    private static String normalizeSql(String sql) {
        return sql == null ? "" : sql.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static int countStatements(String text) {
        return (int) text.lines()
                .map(String::strip)
                .filter(line -> line.endsWith(";") && !line.startsWith("--"))
                .count();
    }

    private static boolean hasDeletes(DataDiff diff) {
        if (diff == null || diff.getTables() == null) {
            return false;
        }
        return diff.getTables().stream().anyMatch(t -> t.getDeleted() > 0);
    }

    private static String terminate(String sql) {
        if (sql == null) {
            return "";
        }
        String trimmed = sql.strip();
        return trimmed.endsWith(";") ? trimmed : trimmed + ";";
    }

    private static boolean equalsNullSafe(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    private static String timeText(Instant instant) {
        return instant == null ? "-" : LocalDateTime.ofInstant(instant, ZoneId.systemDefault()).format(TIME);
    }
}
