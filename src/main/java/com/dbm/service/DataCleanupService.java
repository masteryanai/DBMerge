package com.dbm.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.dbm.domain.DataDiff;
import com.dbm.domain.DiffSummary;
import com.dbm.domain.MergeBatch;
import com.dbm.domain.MergeGuide;
import com.dbm.domain.MergeRun;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.TableDataDiff;
import com.dbm.safety.AuditService;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.JsonStore;
import com.dbm.store.MergeBatchRepository;
import com.dbm.store.MergeGuideRepository;
import com.dbm.store.MergeRunRepository;
import com.dbm.store.SchemaDiffRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * 本地数据清理：统计工具数据目录里各类数据（比对结果、脚本、合并记录、引导、任务历史、审计日志）
 * 并支持按分类删除，用于释放磁盘空间。
 *
 * <p>只处理工具自己的元数据文件；连接配置（profiles.json）、密码与密钥
 * （secrets.json / secret.key）不在此页暴露，也无法从这里删除。删除动作本身写入审计。</p>
 */
@Slf4j
@Service
public class DataCleanupService {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern AUDIT_FILE = Pattern.compile("audit-\\d{8}\\.jsonl");

    private final JsonStore store;
    private final SchemaDiffRepository schemaDiffs;
    private final DataDiffRepository dataDiffs;
    private final MergeRunRepository runs;
    private final MergeBatchRepository batches;
    private final MergeGuideRepository guides;
    private final ScriptLibrary scripts;
    private final JobManager jobs;
    private final AuditService audit;

    public DataCleanupService(JsonStore store,
                              SchemaDiffRepository schemaDiffs,
                              DataDiffRepository dataDiffs,
                              MergeRunRepository runs,
                              MergeBatchRepository batches,
                              MergeGuideRepository guides,
                              ScriptLibrary scripts,
                              JobManager jobs,
                              AuditService audit) {
        this.store = store;
        this.schemaDiffs = schemaDiffs;
        this.dataDiffs = dataDiffs;
        this.runs = runs;
        this.batches = batches;
        this.guides = guides;
        this.scripts = scripts;
        this.jobs = jobs;
        this.audit = audit;
    }

    /** 一条可清理的数据。 */
    public record Item(String id, String title, String subtitle, String createdAtText, long bytes) {
    }

    /** 整个数据目录的清理概览。 */
    public Map<String, Object> summary() {
        long totalBytes = directorySize(store.root());
        List<Map<String, Object>> categories = new ArrayList<>();
        long reclaimable = 0;

        categories.add(category("schemaDiffs", "结构比对结果", "表结构差异快照与差异清单，删除后需要重新比对",
                schemaDiffItems(), false));
        categories.add(category("dataDiffs", "数据比对结果", "逐行数据差异与行明细（通常占用最大），删除后需要重新比对",
                dataDiffItems(), false));
        categories.add(category("scripts", "导出脚本", "各页面导出的 SQL 脚本文件与索引", scriptItems(), false));
        categories.add(category("mergeRuns", "合并演练记录", "旧版合并向导产生的演练记录与脚本", runItems(), false));
        categories.add(category("mergeBatches", "合并导出批次", "多次演练合并导出时落盘的批次记录与脚本", batchItems(), false));
        categories.add(category("guides", "合并引导会话", "合并引导的步骤记录、脚本与最终导出脚本", guideItems(), false));
        categories.add(category("jobHistory", "任务历史", "任务中心的历史记录（进行中的任务不受影响）", jobHistoryItems(), false));
        categories.add(category("snapshots", "结构快照", "比对时保存的元数据快照（一般很小）", snapshotItems(), false));

        for (Map<String, Object> c : categories) {
            if (!Boolean.TRUE.equals(c.get("protected"))) {
                reclaimable += longOf(c.get("bytes"));
            }
        }

        List<Item> auditItems = auditItems();
        Map<String, Object> auditCategory = category("audit", "审计日志", "只读连接的访问记录与安全拦截记录（建议保留）",
                auditItems, true);
        categories.add(auditCategory);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dataDir", store.root().toString());
        result.put("totalBytes", totalBytes);
        result.put("reclaimableBytes", reclaimable);
        result.put("auditBytes", longOf(auditCategory.get("bytes")));
        result.put("itemCount", categories.stream().mapToInt(c -> intOf(c.get("count"))).sum());
        result.put("runningJobs", jobs.active().size());
        result.put("categories", categories);
        return result;
    }

    /**
     * 删除某个分类下的数据。
     *
     * @param category 分类 key（见 {@link #summary()}）
     * @param ids      要删除的条目 id；为空且 {@code all} 为 true 时删除该分类全部
     * @param all      是否清空整个分类
     */
    public Map<String, Object> delete(String category, List<String> ids, boolean all) {
        String key = category == null ? "" : category.trim();
        List<String> targets = safeIds(ids);
        long freed = 0;
        int deleted = 0;

        switch (key) {
            case "schemaDiffs" -> {
                for (String id : all ? idsOf(schemaDiffItems()) : targets) {
                    long size = store.sizeBytes("diffs/" + id + ".json");
                    store.delete("diffs/" + id + ".json");
                    freed += size;
                    deleted++;
                }
            }
            case "dataDiffs" -> {
                for (String id : all ? idsOf(dataDiffItems()) : targets) {
                    long size = directorySize(store.path("datadiffs/" + id));
                    store.deleteRecursively("datadiffs/" + id);
                    freed += size;
                    deleted++;
                }
            }
            case "scripts" -> {
                for (String id : all ? idsOf(scriptItems()) : targets) {
                    long size = store.sizeBytes("scripts/" + id + ".json")
                            + store.sizeBytes("scripts/" + id + ".sql");
                    if (scripts.delete(id)) {
                        deleted++;
                        freed += size;
                    }
                }
            }
            case "mergeRuns" -> {
                for (String id : all ? idsOf(runItems()) : targets) {
                    long size = store.sizeBytes("merge-runs/" + id + ".json")
                            + store.sizeBytes("merge-runs/" + id + ".sql");
                    runs.delete(id);
                    freed += size;
                    deleted++;
                }
            }
            case "mergeBatches" -> {
                for (String id : all ? idsOf(batchItems()) : targets) {
                    long size = store.sizeBytes("merge-batches/" + id + ".json")
                            + store.sizeBytes("merge-batches/" + id + ".sql");
                    batches.delete(id);
                    freed += size;
                    deleted++;
                }
            }
            case "guides" -> {
                for (String id : all ? idsOf(guideItems()) : targets) {
                    long size = directorySize(store.path("guides/" + id))
                            + store.sizeBytes("guides/" + id + ".json");
                    guides.delete(id);
                    freed += size;
                    deleted++;
                }
            }
            case "jobHistory" -> {
                if (all || targets.contains("history") || targets.isEmpty()) {
                    long size = Math.max(0, store.sizeBytes("history.jsonl"));
                    int cleared = jobs.clearFinishedHistory();
                    if (cleared > 0 || size > 0) {
                        freed += size;
                        deleted += Math.max(cleared, 1);
                    }
                }
            }
            case "snapshots" -> {
                for (String id : all ? idsOf(snapshotItems()) : targets) {
                    long size = store.sizeBytes("snapshots/" + id);
                    store.delete("snapshots/" + id);
                    freed += size;
                    deleted++;
                }
            }
            case "audit" -> {
                List<String> files = all ? idsOf(auditItems()) : targets;
                for (String name : files) {
                    if (!AUDIT_FILE.matcher(name).matches()) {
                        continue;
                    }
                    long size = store.sizeBytes("audit/" + name);
                    store.delete("audit/" + name);
                    freed += size;
                    deleted++;
                }
            }
            default -> throw new IllegalArgumentException("未知的数据分类: " + category);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("category", key);
        result.put("deleted", deleted);
        result.put("freedBytes", freed);
        log.info("数据清理: 分类={} 删除={} 项，释放 {} 字节", key, deleted, freed);
        audit.info("DATA_CLEANUP", key, "删除 " + deleted + " 项，释放 " + freed + " 字节");
        return result;
    }

    /** 一键清理所有「可清理」分类（默认保留审计日志）。 */
    public Map<String, Object> purge(boolean includeAudit) {
        long freed = 0;
        int deleted = 0;
        List<String> keys = new ArrayList<>(List.of(
                "dataDiffs", "schemaDiffs", "scripts", "mergeRuns", "mergeBatches", "guides", "jobHistory", "snapshots"));
        if (includeAudit) {
            keys.add("audit");
        }
        for (String key : keys) {
            Map<String, Object> one = delete(key, List.of(), true);
            freed += longOf(one.get("freedBytes"));
            deleted += intOf(one.get("deleted"));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("deleted", deleted);
        result.put("freedBytes", freed);
        result.put("includeAudit", includeAudit);
        return result;
    }

    // ---------------------------------------------------------------- items

    private List<Item> schemaDiffItems() {
        List<Item> items = new ArrayList<>();
        for (SchemaDiff diff : schemaDiffs.list()) {
            if (diff.getId() == null) {
                continue;
            }
            DiffSummary summary = diff.getSummary();
            int changed = summary == null ? 0 : summary.totalChanges();
            int compared = summary == null ? 0 : summary.getTablesCompared();
            items.add(new Item(diff.getId(),
                    label(diff.getOldProfileName(), diff.getNewProfileName()),
                    "比对对象 " + compared + " · 差异 " + changed + " 处",
                    timeText(diff.getCreatedAt()),
                    store.sizeBytes("diffs/" + diff.getId() + ".json")));
        }
        return items;
    }

    private List<Item> dataDiffItems() {
        List<Item> items = new ArrayList<>();
        for (DataDiff diff : dataDiffs.list()) {
            if (diff.getId() == null) {
                continue;
            }
            long rowDiffs = safe(diff.getTables()).stream().mapToLong(TableDataDiff::totalDiffs).sum();
            items.add(new Item(diff.getId(),
                    label(diff.getOldProfileName(), diff.getNewProfileName()),
                    "比对表 " + diff.getTablesCompared() + " · 差异表 " + diff.getTablesWithDiff()
                            + " · 行差异 " + rowDiffs,
                    timeText(diff.getCreatedAt()),
                    directorySize(store.path("datadiffs/" + diff.getId()))));
        }
        return items;
    }

    private List<Item> scriptItems() {
        List<Item> items = new ArrayList<>();
        for (Map<String, Object> meta : scripts.list()) {
            Object idValue = meta.get("id");
            if (idValue == null) {
                continue;
            }
            String id = String.valueOf(idValue);
            Object title = meta.get("title");
            Object kind = meta.get("kind");
            items.add(new Item(id,
                    title == null ? id : String.valueOf(title),
                    "类型 " + (kind == null ? "-" : String.valueOf(kind))
                            + " · 语句 " + meta.getOrDefault("statementCount", 0)
                            + (meta.get("targetDatabase") == null ? "" : " · 目标库 " + meta.get("targetDatabase")),
                    timeText(parseInstant(meta.get("createdAt"))),
                    longOf(meta.get("sizeBytes"))));
        }
        return items;
    }

    private List<Item> runItems() {
        List<Item> items = new ArrayList<>();
        for (MergeRun run : runs.list()) {
            items.add(new Item(run.getId(),
                    run.getTitle() == null ? run.getId() : run.getTitle(),
                    "基准 " + nullSafe(run.getBaselineDatabase()) + " → 目标 " + nullSafe(run.getTargetDatabase())
                            + " · " + nullSafe(run.getStatus()),
                    timeText(run.getCreatedAt()),
                    store.sizeBytes("merge-runs/" + run.getId() + ".json")
                            + store.sizeBytes("merge-runs/" + run.getId() + ".sql")));
        }
        return items;
    }

    private List<Item> batchItems() {
        List<Item> items = new ArrayList<>();
        for (MergeBatch batch : batches.list()) {
            items.add(new Item(batch.getId(),
                    batch.getFileName() == null ? batch.getId() : batch.getFileName(),
                    "段落 " + batch.getSegmentCount() + " · 语句 " + batch.getStatementCount()
                            + " · 正式目标 " + nullSafe(batch.getFormalTargetLabel()),
                    timeText(batch.getCreatedAt()),
                    store.sizeBytes("merge-batches/" + batch.getId() + ".json")
                            + store.sizeBytes("merge-batches/" + batch.getId() + ".sql")));
        }
        return items;
    }

    private List<Item> guideItems() {
        List<Item> items = new ArrayList<>();
        for (MergeGuide guide : guides.list()) {
            items.add(new Item(guide.getId(),
                    "合并引导 · " + nullSafe(guide.getTargetDatabase()),
                    "方式 " + nullSafe(guide.getMode()) + " · 阶段 " + nullSafe(guide.getStage())
                            + " · 状态 " + nullSafe(guide.getStatus()),
                    timeText(guide.getUpdatedAt() == null ? guide.getCreatedAt() : guide.getUpdatedAt()),
                    directorySize(store.path("guides/" + guide.getId()))
                            + store.sizeBytes("guides/" + guide.getId() + ".json")));
        }
        return items;
    }

    private List<Item> jobHistoryItems() {
        List<Item> items = new ArrayList<>();
        long bytes = store.sizeBytes("history.jsonl");
        if (bytes <= 0 && jobs.list().isEmpty()) {
            return items;
        }
        items.add(new Item("history", "任务历史记录",
                "共 " + jobs.list().size() + " 条（含进行中任务）；只清理已完成的记录",
                "", bytes));
        return items;
    }

    private List<Item> snapshotItems() {
        List<Item> items = new ArrayList<>();
        for (String name : store.list("snapshots", null)) {
            items.add(new Item(name, name, "结构快照", "",
                    store.sizeBytes("snapshots/" + name)));
        }
        return items;
    }

    private List<Item> auditItems() {
        List<Item> items = new ArrayList<>();
        for (String name : store.list("audit", ".jsonl")) {
            if (!AUDIT_FILE.matcher(name).matches()) {
                continue;
            }
            String date = name.substring("audit-".length(), "audit-".length() + 8);
            String text = date.substring(0, 4) + "-" + date.substring(4, 6) + "-" + date.substring(6, 8);
            items.add(new Item(name, "审计日志 " + text, "按天写入，建议保留用于追溯",
                    text, store.sizeBytes("audit/" + name)));
        }
        return items;
    }

    // ------------------------------------------------------------- helpers

    private static Map<String, Object> category(String key, String label, String description,
                                                List<Item> items, boolean protectedCategory) {
        long bytes = items.stream().mapToLong(Item::bytes).sum();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("key", key);
        map.put("label", label);
        map.put("description", description);
        map.put("protected", protectedCategory);
        map.put("count", items.size());
        map.put("bytes", bytes);
        List<Map<String, Object>> list = new ArrayList<>();
        for (Item item : items) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", item.id());
            one.put("title", item.title());
            one.put("subtitle", item.subtitle());
            one.put("createdAtText", item.createdAtText());
            one.put("bytes", item.bytes());
            list.add(one);
        }
        map.put("items", list);
        return map;
    }

    private static List<String> idsOf(List<Item> items) {
        List<String> ids = new ArrayList<>();
        for (Item item : items) {
            ids.add(item.id());
        }
        return ids;
    }

    private static List<String> safeIds(List<String> ids) {
        List<String> result = new ArrayList<>();
        if (ids == null) {
            return result;
        }
        for (String id : ids) {
            if (id == null) {
                continue;
            }
            String trimmed = id.trim();
            if (ID.matcher(trimmed).matches()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static String label(String oldName, String newName) {
        return nullSafe(oldName) + " → " + nullSafe(newName);
    }

    private static String timeText(Instant instant) {
        return instant == null ? "" : TS.format(instant);
    }

    private static Instant parseInstant(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return value instanceof Instant instant ? instant : Instant.parse(String.valueOf(value));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long directorySize(Path path) {
        if (path == null || !Files.exists(path)) {
            return 0;
        }
        if (Files.isRegularFile(path)) {
            try {
                return Files.size(path);
            } catch (IOException e) {
                return 0;
            }
        }
        try (Stream<Path> walk = Files.walk(path)) {
            return walk.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    private static <T> List<T> safe(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static String nullSafe(Object value) {
        return value == null ? "-" : String.valueOf(value);
    }

    private static long longOf(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
