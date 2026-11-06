package com.dbm.merge;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.dbm.ddl.SchemaScriptService;
import com.dbm.ddl.SchemaSelection;
import com.dbm.domain.DataDiff;
import com.dbm.domain.MergeRun;
import com.dbm.domain.MergeStep;
import com.dbm.domain.Profile;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.TableDiff;
import com.dbm.safety.AuditService;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.MergeRunRepository;
import com.dbm.store.ProfileRepository;
import com.dbm.store.SchemaDiffRepository;
import com.dbm.web.controller.WebSupport;

/**
 * 生成「升级合并演练报告」（Markdown）。
 *
 * <p>报告用于随正式脚本一起归档：记录这一次演练在哪个副本上做了什么、差异规模、
 * 外键与风险处理、合并后的复验结果，以及正式执行前的检查清单和签字栏。</p>
 */
@Service
public class MergeReportService {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MergeRunRepository runs;
    private final ProfileRepository profiles;
    private final SchemaDiffRepository schemaDiffs;
    private final DataDiffRepository dataDiffs;
    private final SchemaScriptService schemaScriptService;
    private final MergeService mergeService;
    private final AuditService audit;

    public MergeReportService(MergeRunRepository runs,
                              ProfileRepository profiles,
                              SchemaDiffRepository schemaDiffs,
                              DataDiffRepository dataDiffs,
                              SchemaScriptService schemaScriptService,
                              MergeService mergeService,
                              AuditService audit) {
        this.runs = runs;
        this.profiles = profiles;
        this.schemaDiffs = schemaDiffs;
        this.dataDiffs = dataDiffs;
        this.schemaScriptService = schemaScriptService;
        this.mergeService = mergeService;
        this.audit = audit;
    }

    /** 支持的报告格式：默认 Markdown，另可导出 HTML（可打印/另存 PDF）与 Word（.doc）。 */
    public enum Format {
        MARKDOWN("md", "Markdown", "text/markdown"),
        HTML("html", "HTML（可打印 / 另存 PDF）", "text/html"),
        WORD("doc", "Word 文档", "application/msword");

        private final String ext;
        private final String label;
        private final String mediaType;

        Format(String ext, String label, String mediaType) {
            this.ext = ext;
            this.label = label;
            this.mediaType = mediaType;
        }

        public String getExt() {
            return ext;
        }

        public String getLabel() {
            return label;
        }

        public String getMediaType() {
            return mediaType;
        }

        public static Format of(String raw) {
            if (raw == null || raw.isBlank()) {
                return MARKDOWN;
            }
            String value = raw.trim().toLowerCase(Locale.ROOT);
            for (Format format : values()) {
                if (format.ext.equals(value) || format.name().equalsIgnoreCase(value)) {
                    return format;
                }
            }
            throw new IllegalArgumentException("不支持的报告格式: " + raw + "（可选 md / html / doc）");
        }
    }

    /** 生成报告内容（默认 Markdown）并记审计。 */
    public String build(String runId) {
        return build(runId, Format.MARKDOWN);
    }

    /** 按指定格式生成报告内容；Markdown 为母版，HTML / Word 由 Markdown 转换。 */
    public String build(String runId, Format format) {
        MergeRun run = runs.findRequired(runId);
        String markdown = render(run);
        Format target = format == null ? Format.MARKDOWN : format;
        String text;
        if (target == Format.MARKDOWN) {
            text = markdown;
        } else if (target == Format.HTML) {
            text = wrapHtml(markdownToHtml(markdown), "数据库升级合并演练报告 · " + nullSafe(run.getId()));
        } else {
            text = wrapWord(markdownToHtml(markdown), "数据库升级合并演练报告 · " + nullSafe(run.getId()));
        }
        audit.info("MERGE_REPORT_EXPORT", run.getId(),
                "演练报告生成 格式=" + target.getExt()
                        + " 段落=" + (run.getSteps() == null ? 0 : run.getSteps().size())
                        + " 字符=" + text.length());
        return text;
    }

    public String fileName(MergeRun run) {
        return fileName(run, Format.MARKDOWN);
    }

    public String fileName(MergeRun run, Format format) {
        Format target = format == null ? Format.MARKDOWN : format;
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"));
        return "dbmerge-演练报告-" + run.getId() + "-" + stamp + "." + target.getExt();
    }

    private String render(MergeRun run) {
        StringBuilder md = new StringBuilder(4096);
        Profile target = safeProfile(run.getTargetProfileId());
        Profile baseline = safeProfile(run.getBaselineProfileId());
        SchemaDiff schemaDiff = run.getSchemaDiffId() == null ? null
                : schemaDiffs.findRequired(run.getSchemaDiffId());
        DataDiff dataDiff = run.getDataDiffId() == null ? null
                : dataDiffs.findRequired(run.getDataDiffId());

        md.append("# 数据库升级合并演练报告\n\n");
        md.append("> 本报告由 DBMerge 在合并演练完成后自动生成，用于随正式合并脚本一起归档。\n\n");

        md.append("## 1. 基本信息\n\n");
        md.append("| 项目 | 内容 |\n| --- | --- |\n");
        md.append("| 报告编号 | RPT-").append(nullSafe(run.getId())).append(" |\n");
        md.append("| 生成时间 | ").append(LocalDateTime.now().format(TIME)).append(" |\n");
        md.append("| 演练编号 | ").append(nullSafe(run.getId())).append(" |\n");
        md.append("| 演练标题 | ").append(nullSafe(run.getTitle())).append(" |\n");
        md.append("| 演练状态 | ").append(run.getStatus()).append(" |\n");
        md.append("| 创建 / 开始 / 结束 | ").append(timeText(run.getCreatedAt())).append(" / ")
                .append(timeText(run.getStartedAt())).append(" / ")
                .append(timeText(run.getFinishedAt())).append(" |\n");
        md.append("| 总耗时 | ").append(formatDuration(run.getDurationMs())).append(" |\n");
        md.append("| 执行结果 | ").append(nullSafe(run.getMessage())).append(" |\n");
        md.append('\n');

        md.append("## 2. 数据库拓扑\n\n");
        md.append("| 角色 | 连接 | 数据库 | 说明 |\n| --- | --- | --- | --- |\n");
        md.append("| 正式旧库（升级目标） | ")
                .append(nullSafe(mergeService.formalTargetLabelFor(target))).append(" | ")
                .append(primaryDatabase(target)).append(" | 工具内只读；由 DBA 用导出脚本执行 |\n");
        md.append("| 新库（增量基准） | ").append(nullSafe(run.getBaselineProfileName())).append(" | ")
                .append(nullSafe(run.getBaselineDatabase())).append(" | 结构/数据比对的期望状态 |\n");
        md.append("| 旧库副本（演练库） | ").append(nullSafe(run.getTargetProfileName())).append(" | ")
                .append(nullSafe(run.getTargetDatabase())).append(" | 实际执行合并的副本库 |\n");
        if (target != null && target.getParentProfileId() != null) {
            Profile parent = safeProfile(target.getParentProfileId());
            md.append("| 副本来源 | ").append(parent == null ? target.getParentProfileId() : parent.getName())
                    .append(" | ").append(nullSafe(target.getCopiedDatabase())).append(" | 备份还原来源正式库 |\n");
            if (target.getBackupFilePath() != null) {
                md.append("| 副本备份文件 | - | - | ").append(target.getBackupFilePath()).append(" |\n");
            }
            if (target.getCopiedAt() != null) {
                md.append("| 副本创建时间 | - | - | ").append(timeText(target.getCopiedAt())).append(" |\n");
            }
        }
        md.append('\n');

        md.append("## 3. 演练步骤与结果\n\n");
        if (run.getSteps() == null || run.getSteps().isEmpty()) {
            md.append("（无步骤记录）\n\n");
        } else {
            md.append("| 步骤 | 阶段 | 状态 | 语句 / 行数 | 实际影响 | 耗时 | 说明 |\n");
            md.append("| --- | --- | --- | --- | --- | --- | --- |\n");
            for (MergeStep step : run.getSteps()) {
                md.append("| ").append(step.getIndex()).append(" | ")
                        .append(step.getPhase() == MergeStep.Phase.SCHEMA ? "结构合并" : "数据合并").append(" | ")
                        .append(step.getStatus()).append(" | ").append(step.getStatementCount()).append(" | ")
                        .append(step.getAffectedRows()).append(" | ").append(formatDuration(step.getDurationMs()))
                        .append(" | ").append(nullSafe(step.getMessage())).append(" |\n");
            }
            md.append('\n');
        }

        md.append("## 4. 结构差异摘要\n\n");
        if (schemaDiff == null) {
            md.append("（本次演练未包含结构合并）\n\n");
        } else {
            var summary = schemaDiff.getSummary();
            md.append("| 项目 | 数量 |\n| --- | --- |\n");
            md.append("| 结构比对编号 | ").append(nullSafe(schemaDiff.getId())).append(" |\n");
            md.append("| 比对对象 | ").append(summary.getTablesCompared()).append(" 个 |\n");
            md.append("| 新增对象 | ").append(summary.getTablesAdded()).append(" |\n");
            md.append("| 缺失对象 | ").append(summary.getTablesRemoved()).append(" |\n");
            md.append("| 定义不同 | ").append(summary.getTablesModified()).append(" |\n");
            md.append("| 完全一致 | ").append(summary.getTablesUnchanged()).append(" |\n");
            md.append("| 列变化（增/删/改） | ").append(summary.getColumnsAdded()).append(" / ")
                    .append(summary.getColumnsRemoved()).append(" / ")
                    .append(summary.getColumnsModified()).append(" |\n");
            md.append("| 索引变化（增/删/改） | ").append(summary.getIndexesAdded()).append(" / ")
                    .append(summary.getIndexesRemoved()).append(" / ")
                    .append(summary.getIndexesModified()).append(" |\n");
            md.append("| 约束变化（增/删/改） | ").append(summary.getConstraintsAdded()).append(" / ")
                    .append(summary.getConstraintsRemoved()).append(" / ")
                    .append(summary.getConstraintsModified()).append(" |\n");
            md.append("| 破坏性变更 | ").append(summary.getBreakingChanges()).append(" |\n\n");
            appendRiskList(md, run, schemaDiff, target);
            appendTableDiffList(md, schemaDiff);
        }

        md.append("## 5. 数据差异摘要\n\n");
        if (dataDiff == null) {
            md.append("（本次演练未包含数据合并）\n\n");
        } else {
            md.append("| 项目 | 数量 |\n| --- | --- |\n");
            md.append("| 数据比对编号 | ").append(nullSafe(dataDiff.getId())).append(" |\n");
            md.append("| 比对表数 | ").append(dataDiff.getTablesCompared()).append(" |\n");
            md.append("| 有差异表数 | ").append(dataDiff.getTablesWithDiff()).append(" |\n");
            md.append("| 待插入行数 | ").append(dataDiff.getTotalInserted()).append(" |\n");
            md.append("| 待更新行数 | ").append(dataDiff.getTotalUpdated()).append(" |\n");
            md.append("| 待删除行数 | ").append(dataDiff.getTotalDeleted())
                    .append("（默认不同步删除） |\n\n");
            if (dataDiff.getTables() != null && !dataDiff.getTables().isEmpty()) {
                md.append("| 表 | 待插入 | 待更新 | 待删除 |\n| --- | --- | --- | --- |\n");
                int limit = 0;
                for (TableDataDiff table : dataDiff.getTables()) {
                    if (!table.hasDiff() || limit >= 30) {
                        continue;
                    }
                    limit++;
                    md.append("| ").append(nullSafe(table.key())).append(" | ")
                            .append(table.getInserted()).append(" | ")
                            .append(table.getUpdated()).append(" | ")
                            .append(table.getDeleted()).append(" |\n");
                }
                if (dataDiff.getTablesWithDiff() > limit) {
                    md.append("\n（仅列出前 ").append(limit).append(" 张有差异的表）\n");
                }
                md.append('\n');
            }
        }

        md.append("## 6. 合并后复验\n\n");
        md.append("- 工具已在本副本上按合并后的新结构自动重做一次数据比对")
                .append("（数据比对编号 ").append(nullSafe(run.getDataDiffId())).append("）。\n");
        md.append("- 若本次演练包含结构合并，建议在「表结构比对」里用同一对新/旧连接再比一次，确认结构差异为 0。\n");
        md.append("- 业务验证：请用升级后的业务系统（如 WCS）在副本上完整走一遍关键流程，确认功能与数据正常。\n");
        md.append("- 通过后再导出正式脚本，交由 DBA 在正式旧库执行；执行完成后同样建议复比一次差异为 0。\n\n");

        md.append("## 7. 风险与注意事项\n\n");
        if (run.getWarnings() != null && !run.getWarnings().isEmpty()) {
            for (String warning : run.getWarnings()) {
                md.append("- ").append(nullSafe(warning)).append('\n');
            }
        } else {
            md.append("- 无额外风险提示。\n");
        }
        md.append("- 数据合并默认只同步「待插入 / 待更新」行，不会删除副本里旧库独有的历史行。\n");
        md.append("- 结构脚本中的破坏性语句（删除/重建约束、索引、视图等）已在脚本内标注 HIGH 风险，请 DBA 逐条核对。\n");
        md.append("- 数据步骤包含外键临时禁用/校验恢复语句，必须成对执行。\n\n");

        md.append("## 8. 正式执行清单\n\n");
        md.append("1. 用 `BACKUP DATABASE ... WITH COPY_ONLY` 备份正式旧库，记录备份文件与时间。\n");
        md.append("2. 勾选本报告对应的演练记录并导出正式合并脚本（或「合并导出」把多次演练串成一份）。\n");
        md.append("3. 停业务写入 / 进入维护窗口后，按脚本段落顺序执行。\n");
        md.append("4. 每段执行后核对 `@@ERROR` 与外键恢复语句是否成功。\n");
        md.append("5. 全部执行完成后，用工具对正式旧库做结构与数据复比，确认差异为 0。\n");
        md.append("6. 启动新版业务系统做冒烟验证，通过后恢复正常写入。\n");
        md.append("7. 若失败：立即按第 1 步的备份回滚，不要跳过步骤继续执行。\n\n");

        md.append("## 9. 签字确认\n\n");
        md.append("| 角色 | 姓名 | 时间 | 备注 |\n| --- | --- | --- | --- |\n");
        md.append("| 演练操作人 |  |  | 已在副本完成合并与业务验证 |\n");
        md.append("| 复核人 |  |  | 已核对差异与脚本内容 |\n");
        md.append("| DBA 执行人 |  |  | 已在正式旧库执行并复验 |\n");
        return md.toString();
    }

    // ---------------------------------------------------------------- 分节渲染

    private void appendRiskList(StringBuilder md, MergeRun run, SchemaDiff schemaDiff, Profile target) {
        if (target == null) {
            return;
        }
        SchemaSelection selection = WebSupport.schemaSelection(
                run.getSchemaSelection() == null ? Map.of() : run.getSchemaSelection());
        List<SqlStatement> statements;
        try {
            statements = schemaScriptService.planStatements(schemaDiff, selection, target.getDbType());
        } catch (RuntimeException ex) {
            md.append("（风险语句统计失败：").append(ex.getMessage()).append("）\n\n");
            return;
        }
        long high = statements.stream()
                .filter(s -> s.getRisk() != null
                        && "HIGH".equals(s.getRisk().name().toUpperCase(Locale.ROOT)))
                .count();
        md.append("高风险语句：").append(high).append(" 条（结构脚本共 ")
                .append(statements.size()).append(" 条）。\n\n");
        if (high > 0) {
            md.append("| 风险 | 语句说明 |\n| --- | --- |\n");
            int limit = 0;
            for (SqlStatement statement : statements) {
                if (statement.getRisk() == null
                        || !"HIGH".equals(statement.getRisk().name().toUpperCase(Locale.ROOT))
                        || limit >= 20) {
                    continue;
                }
                limit++;
                md.append("| HIGH | ").append(nullSafe(statement.getDescription())).append(" |\n");
            }
            md.append('\n');
        }
    }

    private void appendTableDiffList(StringBuilder md, SchemaDiff schemaDiff) {
        if (schemaDiff.getTables() == null || schemaDiff.getTables().isEmpty()) {
            return;
        }
        md.append("| 对象 | 类型 | 判定 |\n| --- | --- | --- |\n");
        int limit = 0;
        for (TableDiff table : schemaDiff.getTables()) {
            if (limit >= 30) {
                break;
            }
            if (table.getChange() == null || "UNCHANGED".equals(table.getChange().name())) {
                continue;
            }
            limit++;
            md.append("| ").append(nullSafe(table.key())).append(" | ")
                    .append(table.getTableType() == null ? "-" : table.getTableType()).append(" | ")
                    .append(table.getChange()).append(" |\n");
        }
        if (limit == 0) {
            md.append("| （无差异对象） | - | - |\n");
        } else {
            md.append('\n');
        }
        md.append('\n');
    }

    // ---------------------------------------------------------------- 工具

    private Profile safeProfile(String id) {
        if (id == null) {
            return null;
        }
        try {
            return profiles.find(id).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String primaryDatabase(Profile profile) {
        if (profile == null) {
            return "-";
        }
        if (profile.getParentProfileId() != null) {
            return "-"; // 正式库名在「正式旧库」列由 formalTargetLabelFor 给出
        }
        return nullSafe(profile.getDatabase());
    }

    private static String formatDuration(long ms) {
        if (ms <= 0) {
            return "-";
        }
        if (ms < 1000) {
            return ms + " 毫秒";
        }
        return String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0);
    }

    private static String timeText(Instant instant) {
        return instant == null ? "-" : LocalDateTime.ofInstant(instant, ZoneId.systemDefault()).format(TIME);
    }

    private static String nullSafe(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    // ------------------------------------------------------------ Markdown → HTML

    /** 轻量 Markdown 渲染（标题/表格/列表/引用/代码块/粗体/行内代码），用于 HTML 与 Word 报告。 */
    static String markdownToHtml(String markdown) {
        String[] lines = markdown.split("\\R", -1);
        StringBuilder html = new StringBuilder(markdown.length() * 2);
        boolean inCode = false;
        boolean inTable = false;
        boolean inList = false;
        String listTag = "ul";
        boolean inParagraph = false;
        for (String raw : lines) {
            String line = raw == null ? "" : raw;
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                closeParagraph(html, inParagraph);
                inParagraph = false;
                if (inTable) {
                    html.append("</tbody></table>\n");
                    inTable = false;
                }
                closeList(html, inList);
                inList = false;
                html.append(inCode ? "</code></pre>\n" : "<pre><code>");
                inCode = !inCode;
                continue;
            }
            if (inCode) {
                html.append(escapeHtml(line)).append('\n');
                continue;
            }
            if (trimmed.isEmpty()) {
                closeParagraph(html, inParagraph);
                inParagraph = false;
                if (inTable) {
                    html.append("</tbody></table>\n");
                    inTable = false;
                }
                continue;
            }
            if (trimmed.matches("-{3,}|\\*{3,}")) {
                closeParagraph(html, inParagraph);
                inParagraph = false;
                html.append("<hr>\n");
                continue;
            }
            if (trimmed.startsWith("|")) {
                closeParagraph(html, inParagraph);
                inParagraph = false;
                closeList(html, inList);
                inList = false;
                if (!inTable) {
                    html.append("<table>\n");
                    inTable = true;
                    html.append("<thead><tr>");
                    for (String cell : tableCells(trimmed)) {
                        html.append("<th>").append(inline(cell)).append("</th>");
                    }
                    html.append("</tr></thead>\n<tbody>\n");
                    continue;
                }
                if (trimmed.matches("\\|\\s*[-: |]+\\|")) {
                    continue; // 分隔行
                }
                html.append("<tr>");
                for (String cell : tableCells(trimmed)) {
                    html.append("<td>").append(inline(cell)).append("</td>");
                }
                html.append("</tr>\n");
                continue;
            }
            if (inTable) {
                html.append("</tbody></table>\n");
                inTable = false;
            }
            java.util.regex.Matcher heading = HEADING.matcher(trimmed);
            if (heading.matches()) {
                closeParagraph(html, inParagraph);
                inParagraph = false;
                closeList(html, inList);
                inList = false;
                int level = Math.min(6, heading.group(1).length()) + 1; // 报告标题在模板里已是 h1
                html.append("<h").append(level).append('>')
                        .append(inline(heading.group(2)))
                        .append("</h").append(level).append(">\n");
                continue;
            }
            if (trimmed.startsWith("> ")) {
                closeParagraph(html, inParagraph);
                inParagraph = false;
                html.append("<blockquote>").append(inline(trimmed.substring(2))).append("</blockquote>\n");
                continue;
            }
            java.util.regex.Matcher ordered = ORDERED_ITEM.matcher(trimmed);
            if (trimmed.startsWith("- ")) {
                if (!inList) {
                    closeParagraph(html, inParagraph);
                    inParagraph = false;
                    html.append("<ul>\n");
                    listTag = "ul";
                    inList = true;
                }
                html.append("<li>").append(inline(trimmed.substring(2))).append("</li>\n");
                continue;
            }
            if (ordered.matches()) {
                if (!inList || !"ol".equals(listTag)) {
                    closeList(html, inList);
                    closeParagraph(html, inParagraph);
                    inParagraph = false;
                    html.append("<ol>\n");
                    listTag = "ol";
                    inList = true;
                }
                html.append("<li>").append(inline(ordered.group(2))).append("</li>\n");
                continue;
            }
            closeList(html, inList);
            inList = false;
            if (inParagraph) {
                html.append("<br>\n");
            } else {
                html.append("<p>");
                inParagraph = true;
            }
            html.append(inline(trimmed));
        }
        closeParagraph(html, inParagraph);
        if (inTable) {
            html.append("</tbody></table>\n");
        }
        if (inList) {
            html.append("</").append(listTag).append(">\n");
        }
        if (inCode) {
            html.append("</code></pre>\n");
        }
        return html.toString();
    }

    private static final java.util.regex.Pattern HEADING =
            java.util.regex.Pattern.compile("^(#{1,6})\\s+(.*)$");
    private static final java.util.regex.Pattern ORDERED_ITEM =
            java.util.regex.Pattern.compile("^(\\d+)\\.\\s+(.*)$");

    private static void closeParagraph(StringBuilder html, boolean inParagraph) {
        if (inParagraph) {
            html.append("</p>\n");
        }
    }

    private static void closeList(StringBuilder html, boolean inList) {
        if (inList) {
            html.append("</ul>\n");
        }
    }

    private static List<String> tableCells(String line) {
        String body = line.trim();
        if (body.startsWith("|")) {
            body = body.substring(1);
        }
        if (body.endsWith("|")) {
            body = body.substring(0, body.length() - 1);
        }
        List<String> cells = new java.util.ArrayList<>();
        for (String cell : body.split("\\|", -1)) {
            cells.add(cell.trim());
        }
        return cells;
    }

    private static String inline(String text) {
        String value = escapeHtml(text);
        value = value.replaceAll("\\*\\*([^*]+)\\*\\*", "<strong>$1</strong>");
        value = value.replaceAll("`([^`]+)`", "<code>$1</code>");
        return value;
    }

    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String wrapHtml(String body, String title) {
        return """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                <meta charset="UTF-8">
                <title>%s</title>
                <style>
                  body { font-family: -apple-system, "Segoe UI", "Microsoft YaHei", sans-serif; max-width: 980px;
                         margin: 32px auto; padding: 0 24px; color: #1f2937; line-height: 1.65; }
                  h1 { font-size: 24px; border-bottom: 2px solid #2563eb; padding-bottom: 8px; }
                  h2 { font-size: 18px; margin-top: 28px; color: #1d4ed8; }
                  h3 { font-size: 16px; margin-top: 20px; }
                  table { border-collapse: collapse; width: 100%%; margin: 12px 0; font-size: 13px; }
                  th, td { border: 1px solid #d1d5db; padding: 6px 10px; text-align: left; vertical-align: top; }
                  th { background: #f3f4f6; }
                  code { background: #f3f4f6; padding: 1px 5px; border-radius: 4px; font-size: 12px; }
                  pre { background: #0f172a; color: #e2e8f0; padding: 12px 16px; border-radius: 8px;
                        overflow: auto; font-size: 12px; }
                  blockquote { border-left: 4px solid #93c5fd; margin: 12px 0; padding: 4px 12px;
                               background: #eff6ff; color: #1e40af; }
                  hr { border: none; border-top: 1px solid #e5e7eb; margin: 24px 0; }
                </style>
                </head>
                <body>
                <h1>%s</h1>
                %s
                </body>
                </html>
                """.formatted(title, title, body);
    }

    private static String wrapWord(String body, String title) {
        return """
                <html xmlns:o="urn:schemas-microsoft-com:office:office"
                      xmlns:w="urn:schemas-microsoft-com:office:word"
                      xmlns="http://www.w3.org/TR/REC-html40">
                <head>
                <meta charset="UTF-8">
                <title>%s</title>
                <!--[if gte mso 9]><xml><w:WordDocument><w:View>Print</w:View></w:WordDocument></xml><![endif]-->
                <style>
                  @page { size: A4; margin: 2cm; }
                  body { font-family: "Microsoft YaHei", SimSun, serif; font-size: 10.5pt; color: #111827; }
                  h1 { font-size: 18pt; border-bottom: 1.5pt solid #2563eb; padding-bottom: 6pt; }
                  h2 { font-size: 14pt; margin-top: 18pt; color: #1d4ed8; }
                  h3 { font-size: 12pt; margin-top: 12pt; }
                  table { border-collapse: collapse; width: 100%%; font-size: 9pt; }
                  th, td { border: 0.5pt solid #9ca3af; padding: 4pt 6pt; vertical-align: top; }
                  th { background: #f3f4f6; }
                  code { font-family: Consolas, monospace; background: #f3f4f6; }
                  pre { font-family: Consolas, monospace; font-size: 8.5pt; background: #f3f4f6;
                        border: 0.5pt solid #d1d5db; padding: 6pt; }
                  blockquote { border-left: 3pt solid #93c5fd; margin: 8pt 0; padding: 2pt 8pt;
                               background: #eff6ff; color: #1e40af; }
                  hr { border: none; border-top: 0.5pt solid #e5e7eb; margin: 12pt 0; }
                </style>
                </head>
                <body>
                <h1>%s</h1>
                %s
                </body>
                </html>
                """.formatted(title, title, body);
    }
}
