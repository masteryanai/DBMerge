package com.dbm.web;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import com.dbm.domain.Job;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.safety.DatabaseGuard;
import com.dbm.service.JobManager;
import com.dbm.store.JsonStore;
import com.dbm.store.ProfileRepository;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 仪表盘首页。
 *
 * <p>最近一次结构比对 / 数据比对直接从 {@code <data-dir>/diffs|datadiffs} 目录读取
 * JSON 文件并弹性解析（不同比对实现可能使用不同的字段名），因此本页面不依赖
 * 其他模块尚未完成的查询仓库，也不会因为缺少某类文件而报错。</p>
 */
@Controller
public class DashboardController {

    /** 差异文件里可能承载计数的嵌套对象名（按优先级）。 */
    private static final List<String> SUMMARY_CONTAINERS = List.of(
            "summary", "stats", "counts", "totals", "schemaSummary", "dataSummary",
            "schema", "data", "result", "report", "metadata", "diff", "comparison");
    private static final List<String> TIME_KEYS = List.of(
            "computedAt", "createdAt", "completedAt", "generatedAt", "capturedAt",
            "diffedAt", "time", "timestamp", "ts");
    private static final List<String> OLD_NAME_KEYS = List.of(
            "oldProfileName", "sourceProfileName", "oldName", "oldLabel", "sourceName", "from");
    private static final List<String> NEW_NAME_KEYS = List.of(
            "newProfileName", "targetProfileName", "newName", "newLabel", "targetName", "to");
    /** 差异文件里的结果标识（深链 /schema?diff= 或 /data?diff= 使用）。 */
    private static final List<String> ID_KEYS = List.of(
            "id", "diffId", "resultId", "sessionId", "fileName");
    /** 差异文件里的两侧连接 id（用于在仪表盘上补角色徽标）。 */
    private static final List<String> OLD_ID_KEYS = List.of(
            "oldProfileId", "sourceProfileId", "oldConnectionId", "sourceConnectionId");
    private static final List<String> NEW_ID_KEYS = List.of(
            "newProfileId", "targetProfileId", "newConnectionId", "targetConnectionId");

    private final ProfileRepository profiles;
    private final JobManager jobManager;
    private final JsonStore store;
    private final DatabaseGuard guard;

    /**
     * 摘要缓存上限：比对结果 JSON 往往 20MB 以上，首页每次直接解析会很慢。
     * 这里按「文件修改时间 + 文件大小」做指纹，只缓存体积很小的展示摘要（不是整个 Map），
     * 因此内存占用可控；文件被覆盖后指纹变化会自动重新解析。
     */
    private static final int SUMMARY_CACHE_MAX = 64;

    /** 摘要缓存（LRU，键 = 缓存类别前缀 + 相对路径）。 */
    private final Map<String, SummaryCacheEntry> summaryCache = Collections.synchronizedMap(
            new LinkedHashMap<String, SummaryCacheEntry>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SummaryCacheEntry> eldest) {
                    return size() > SUMMARY_CACHE_MAX;
                }
            });

    /** 单个差异文件的摘要缓存条目。 */
    private record SummaryCacheEntry(long lastModified, long size, Map<String, Object> summary) {
    }

    public DashboardController(ProfileRepository profiles, JobManager jobManager,
                               JsonStore store, DatabaseGuard guard) {
        this.profiles = profiles;
        this.jobManager = jobManager;
        this.store = store;
        this.guard = guard;
    }

    @GetMapping("/")
    public String page(Model model) {
        List<Map<String, Object>> recentDiffs = recentEntries("diffs", 5, true);
        List<Map<String, Object>> recentDataDiffs = recentDataDiffs(5);
        List<Map<String, Object>> recentJobs = JobViews.toMaps(
                jobManager.list().stream().limit(8).toList(), false);
        // 按连接 id 补角色徽标（历史结果里的名称可能带旧文案，这里统一由角色标签展示）
        List<Profile> allProfiles = profiles.findAll();
        enrichProfileRoles(recentDiffs, allProfiles);
        enrichProfileRoles(recentDataDiffs, allProfiles);

        model.addAttribute("pageTitle", "仪表盘");
        model.addAttribute("profiles", ProfileViews.views(allProfiles, guard));
        model.addAttribute("recentDiffs", recentDiffs);
        model.addAttribute("recentDataDiffs", recentDataDiffs);
        model.addAttribute("jobs", recentJobs);
        model.addAttribute("stats", buildStats(recentDiffs, recentDataDiffs));
        model.addAttribute("showSafetyBanner", true);
        return "dashboard";
    }

    /**
     * 按差异记录里的两侧连接 id 补角色短标签与徽标样式。
     * 历史结果可能保存了旧的角色文案，这里统一以当前连接的角色为准。
     */
    private static void enrichProfileRoles(List<Map<String, Object>> entries, List<Profile> allProfiles) {
        if (entries == null || entries.isEmpty() || allProfiles == null) {
            return;
        }
        Map<String, Profile> byId = new LinkedHashMap<>();
        Map<String, Profile> byName = new LinkedHashMap<>();
        for (Profile profile : allProfiles) {
            if (profile == null) {
                continue;
            }
            if (profile.getId() != null) {
                byId.put(profile.getId(), profile);
            }
            registerProfileName(byName, profile);
        }
        for (Map<String, Object> entry : entries) {
            applyRole(entry, "old", textOf(entry.get("oldProfileId")),
                    textOf(entry.get("oldName")), byId, byName);
            applyRole(entry, "new", textOf(entry.get("newProfileId")),
                    textOf(entry.get("newName")), byId, byName);
        }
    }

    /** 同时登记完整名称与去括号名称，兼容历史结果只保存名称、没有连接 id 的情况。 */
    private static void registerProfileName(Map<String, Profile> byName, Profile profile) {
        String displayName = profile.displayName();
        if (displayName == null || displayName.isBlank()) {
            return;
        }
        byName.putIfAbsent(displayName.strip(), profile);
        String stripped = ProfileViews.stripTrailingBracket(displayName);
        if (stripped != null && !stripped.isBlank()) {
            byName.putIfAbsent(stripped.strip(), profile);
        }
    }

    private static void applyRole(Map<String, Object> entry, String side, String profileId, String profileName,
                                  Map<String, Profile> byId, Map<String, Profile> byName) {
        Profile profile = profileId == null ? null : byId.get(profileId);
        if (profile == null && profileName != null) {
            profile = byName.get(profileName);
        }
        Role role = profile == null ? null : profile.getRole();
        entry.put(side + "RoleTag", role == null ? null : role.getShortLabel());
        entry.put(side + "RoleClass", role == null ? null : ProfileViews.roleClass(role.name()));
    }

    private static String textOf(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }

    // ------------------------------------------------------------------ stats

    private Map<String, Object> buildStats(List<Map<String, Object>> recentDiffs,
                                           List<Map<String, Object>> recentDataDiffs) {
        List<Job> allJobs = jobManager.list();
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("connections", profiles.findAll().size());
        stats.put("snapshots", store.list("snapshots", "").stream().filter(n -> n.endsWith(".json")).count());
        stats.put("schemaDiffs", store.list("diffs", "").stream().filter(n -> n.endsWith(".json")).count());
        stats.put("dataDiffs", countDataDiffs());
        stats.put("scripts", store.list("scripts", "").size());
        stats.put("jobs", allJobs.size());
        stats.put("activeJobs", jobManager.active().size());
        stats.put("objects", latestSnapshotObjects());
        stats.put("latestSchemaDiff", recentDiffs.isEmpty() ? null : recentDiffs.get(0));
        stats.put("latestDataDiff", recentDataDiffs.isEmpty() ? null : recentDataDiffs.get(0));
        return stats;
    }

    /** 最新快照中的对象数量（表+视图），目录为空或结构未知时返回 null。 */
    private Integer latestSnapshotObjects() {
        List<String> names = jsonFiles("snapshots");
        if (names.isEmpty()) {
            return null;
        }
        String fileName = names.get(names.size() - 1);
        Map<String, Object> cached = cachedValue("snapshot:", "snapshots/" + fileName, () -> {
            Map<String, Object> raw = readMap("snapshots/" + fileName);
            if (raw == null) {
                return null;
            }
            Integer count = countOf(find(raw, "tables", "objects", "tableDefs", "items"));
            if (count == null) {
                count = countOf(find(raw, "tableCount", "objectCount", "totalTables", "count"));
            }
            if (count == null) {
                return null;
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("objects", count);
            return summary;
        });
        if (cached == null) {
            return null;
        }
        Object value = cached.get("objects");
        return value instanceof Number ? ((Number) value).intValue() : null;
    }

    // ------------------------------------------------------------- recent files

    private List<Map<String, Object>> recentEntries(String directory, int max, boolean schema) {
        List<String> names = jsonFiles(directory);
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = names.size() - 1; i >= 0 && out.size() < max; i--) {
            String fileName = names.get(i);
            String relative = directory + "/" + fileName;
            Map<String, Object> summary = cachedValue("diff:", relative, () -> {
                Map<String, Object> raw = readMap(relative);
                return raw == null ? null : summarize(fileName, raw, schema);
            });
            if (summary == null) {
                continue;
            }
            out.add(summary);
        }
        return out;
    }

    /**
     * 最近数据比对。
     *
     * <p>数据比对实现可能把结果写成两种布局：{@code datadiffs/<id>.json} 单文件，
     * 或 {@code datadiffs/<id>/diff.json} 目录（行级明细放在同目录的 jsonl 里）。
     * 这里两种都兼容，按文件修改时间取最近若干条。</p>
     */
    private List<Map<String, Object>> recentDataDiffs(int max) {
        List<String> relatives = dataDiffEntries();
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = relatives.size() - 1; i >= 0 && out.size() < max; i--) {
            String relative = relatives.get(i);
            String display = dataDiffName(relative);
            Map<String, Object> summary = cachedValue("diff:", relative, () -> {
                Map<String, Object> raw = readMap(relative);
                return raw == null ? null : summarize(display, raw, false);
            });
            if (summary == null) {
                continue;
            }
            out.add(summary);
        }
        return out;
    }

    /** 数据比对结果条目（相对路径），按文件修改时间升序。 */
    private List<String> dataDiffEntries() {
        List<String> relatives = new ArrayList<>();
        Path directory;
        try {
            directory = store.path("datadiffs");
        } catch (Exception e) {
            return relatives;
        }
        if (!Files.isDirectory(directory)) {
            return relatives;
        }
        // JsonStore.list 只返回普通文件，这里直接遍历目录以兼容「<id>/diff.json」目录布局
        try (Stream<Path> stream = Files.list(directory)) {
            for (Path item : stream.sorted().toList()) {
                String name = item.getFileName().toString();
                if (Files.isDirectory(item)) {
                    if (Files.isRegularFile(item.resolve("diff.json"))) {
                        relatives.add("datadiffs/" + name + "/diff.json");
                    }
                } else if (name.toLowerCase(Locale.ROOT).endsWith(".json")) {
                    relatives.add("datadiffs/" + name);
                }
            }
        } catch (IOException e) {
            // 目录暂时不可读：首页降级为不展示数据比对，不影响其他内容
            return relatives;
        }
        relatives.sort(Comparator.comparingLong(this::lastModifiedOf));
        return relatives;
    }

    /** 数据比对结果数量（目录布局与单文件布局都计入）。 */
    private int countDataDiffs() {
        return dataDiffEntries().size();
    }

    private String dataDiffName(String relative) {
        String name = relative.substring(relative.lastIndexOf('/') + 1);
        if ("diff.json".equalsIgnoreCase(name)) {
            String parent = relative.substring(0, relative.lastIndexOf('/'));
            return parent.substring(parent.lastIndexOf('/') + 1);
        }
        return name.toLowerCase(Locale.ROOT).endsWith(".json")
                ? name.substring(0, name.length() - 5) : name;
    }

    private long lastModifiedOf(String relative) {
        try {
            return Files.getLastModifiedTime(store.path(relative)).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    /**
     * 按文件指纹（修改时间 + 大小）取缓存值；文件不存在或无法读取时返回 null。
     *
     * @param cachePrefix 缓存类别前缀（diff: / snapshot:），避免同名文件互相覆盖
     * @param relative    JsonStore 内的相对路径
     * @param compute     缓存未命中时的解析逻辑，返回 null 表示解析失败、不写缓存
     */
    private Map<String, Object> cachedValue(String cachePrefix, String relative,
                                            Supplier<Map<String, Object>> compute) {
        long lastModified;
        long size;
        try {
            Path path = store.path(relative);
            lastModified = Files.getLastModifiedTime(path).toMillis();
            size = Files.size(path);
        } catch (Exception e) {
            return null;
        }
        String key = cachePrefix + relative;
        SummaryCacheEntry cached = summaryCache.get(key);
        if (cached != null && cached.lastModified() == lastModified && cached.size() == size) {
            return cached.summary();
        }
        Map<String, Object> summary;
        try {
            summary = compute.get();
        } catch (Exception e) {
            // 差异文件可能正在被写入或格式异常：首页降级为不展示该条，不影响其余内容
            return null;
        }
        if (summary != null) {
            summaryCache.put(key, new SummaryCacheEntry(lastModified, size, summary));
        }
        return summary;
    }

    private List<String> jsonFiles(String directory) {
        List<String> names = new ArrayList<>();
        for (String name : store.list(directory, "")) {
            if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".json")) {
                names.add(name);
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    private Map<String, Object> summarize(String fileName, Map<String, Object> raw, boolean schema) {
        String base = fileName.endsWith(".json")
                ? fileName.substring(0, fileName.length() - 5) : fileName;
        String oldName = ProfileViews.stripTrailingBracket(firstText(raw, OLD_NAME_KEYS));
        String newName = ProfileViews.stripTrailingBracket(firstText(raw, NEW_NAME_KEYS));
        String oldProfileId = firstText(raw, OLD_ID_KEYS);
        String newProfileId = firstText(raw, NEW_ID_KEYS);
        String title = oldName != null && newName != null
                ? oldName + " → " + newName
                : base;

        // 深链标识：优先取文件内的 id（如 sd30c4ef...），否则退回文件名去扩展名
        String resultId = firstText(raw, ID_KEYS);
        if (resultId != null && resultId.endsWith(".json")) {
            resultId = resultId.substring(0, resultId.length() - 5);
        }
        if (resultId == null || resultId.isBlank()) {
            resultId = base;
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", resultId);
        m.put("file", fileName);
        m.put("title", title);
        m.put("oldName", oldName);
        m.put("newName", newName);
        m.put("oldProfileId", oldProfileId);
        m.put("newProfileId", newProfileId);
        m.put("timeText", timeText(raw));
        m.put("tables", num(raw, "tableCount", "tablesCompared", "totalTables", "comparedTables",
                "objectCount", "objects", "tableDiffs", "tables"));
        if (schema) {
            m.put("added", num(raw, "added", "addedCount", "addedTables", "newTables",
                    "tablesAdded", "onlyInNew", "newObjects"));
            m.put("removed", num(raw, "removed", "removedCount", "removedTables",
                    "droppedTables", "tablesRemoved", "onlyInOld", "removedObjects"));
            m.put("modified", num(raw, "modified", "modifiedCount", "changed", "changedCount",
                    "modifiedTables", "changedTables", "tablesModified"));
        } else {
            m.put("diffTables", num(raw, "diffTables", "changedTables", "tablesWithDiff",
                    "tablesChanged", "differingTables", "tables"));
            m.put("rowsAdded", num(raw, "rowsAdded", "addedRows", "inserts", "insertedRows",
                    "totalInserted", "inserted", "totalInserts"));
            m.put("rowsRemoved", num(raw, "rowsRemoved", "removedRows", "deletes", "deletedRows",
                    "totalDeleted", "deleted", "totalDeletes"));
            m.put("rowsChanged", num(raw, "rowsChanged", "changedRows", "updates", "updatedRows",
                    "totalUpdated", "updated", "totalUpdates"));
        }
        // 第二行展示的可读摘要（不再暴露 .json 文件名）
        m.put("summaryText", summaryText(schema, m));
        return m;
    }

    /**
     * 生成仪表盘「最近比对」行第二行的可读摘要，例如「差异 9 处 · 16 张对象」。
     * 目的：不让文件名（xxx.json）直接暴露在界面上；数据全部来自已提取的统计字段。
     */
    private static String summaryText(boolean schema, Map<String, Object> m) {
        int tables = intOf(m.get("tables"));
        if (schema) {
            int changed = intOf(m.get("added")) + intOf(m.get("removed")) + intOf(m.get("modified"));
            if (changed > 0) {
                return tables > 0 ? "差异 " + changed + " 处 · " + tables + " 张对象" : "差异 " + changed + " 处";
            }
            return tables > 0 ? tables + " 张对象 · 无差异" : "未统计到差异数据";
        }
        int diffTables = intOf(m.get("diffTables"));
        if (diffTables <= 0) {
            diffTables = tables;
        }
        int rows = intOf(m.get("rowsAdded")) + intOf(m.get("rowsRemoved")) + intOf(m.get("rowsChanged"));
        if (rows > 0) {
            return diffTables > 0 ? "行差异 " + rows + " 行 · " + diffTables + " 张表" : "行差异 " + rows + " 行";
        }
        return diffTables > 0 ? diffTables + " 张表 · 无行差异" : "未统计到行差异";
    }

    private static int intOf(Object value) {
        return value instanceof Number number ? Math.max(0, number.intValue()) : 0;
    }

    private String timeText(Map<String, Object> raw) {
        Object value = find(raw, TIME_KEYS.toArray(String[]::new));
        if (value == null) {
            return "—";
        }
        if (value instanceof Instant instant) {
            return WebText.time(instant);
        }
        String text = String.valueOf(value);
        try {
            return WebText.time(Instant.parse(text));
        } catch (Exception ignored) {
            // 不是 ISO Instant，继续尝试本地日期时间格式
        }
        try {
            return WebText.time(LocalDateTime.parse(text,
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).atZone(ZoneId.systemDefault()).toInstant());
        } catch (Exception ignored) {
            return text.length() > 24 ? text.substring(0, 24) : text;
        }
    }

    // --------------------------------------------------------------- map access

    /** 先查顶层键，再查常见嵌套对象；返回第一个非 null 值。 */
    private static Object find(Map<String, Object> raw, String... keys) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        for (String key : keys) {
            Object value = raw.get(key);
            if (value != null) {
                return value;
            }
        }
        for (String container : SUMMARY_CONTAINERS) {
            Object nested = raw.get(container);
            if (nested instanceof Map<?, ?> map) {
                for (String key : keys) {
                    Object value = map.get(key);
                    if (value != null) {
                        return value;
                    }
                }
            }
        }
        return null;
    }

    private static String firstText(Map<String, Object> raw, List<String> keys) {
        Object value = find(raw, keys.toArray(String[]::new));
        if (value instanceof String s && !s.isBlank()) {
            return s;
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return null;
    }

    private static Integer num(Map<String, Object> raw, String... keys) {
        return countOf(find(raw, keys));
    }

    /** 数字直接取值，集合取元素个数，其它类型视为未知。 */
    private static Integer countOf(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof Collection<?> collection) {
            return collection.size();
        }
        if (value instanceof Object[] array) {
            return array.length;
        }
        return null;
    }

    private Map<String, Object> readMap(String relative) {
        try {
            String json = store.readText(relative);
            if (json == null || json.isBlank()) {
                return null;
            }
            return store.mapper().readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return null;
        }
    }
}
