package com.dbm.web.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.dbm.ddl.DataSelection;
import com.dbm.ddl.SchemaSelection;
import com.dbm.domain.Role;

/**
 * Web 层通用解析工具：请求体取值、勾选项解析、指纹计算。
 *
 * <p>控制器只依赖页面提交的「选择」结构，不把 {@code Map} 到处透传，
 * 解析集中在这里，便于单测也避免各处各写一套。</p>
 */
public final class WebSupport {

    private WebSupport() {
    }

    // ---------------------------------------------------------------- 基础取值

    /** 取字符串；缺省、空白都返回 {@code null}。 */
    public static String str(Map<String, Object> body, String key) {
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

    public static String str(Map<String, Object> body, String key, String defaultValue) {
        String value = str(body, key);
        return value == null ? defaultValue : value;
    }

    public static boolean bool(Map<String, Object> body, String key, boolean defaultValue) {
        if (body == null || body.get(key) == null) {
            return defaultValue;
        }
        Object value = body.get(key);
        if (value instanceof Boolean b) {
            return b;
        }
        String text = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return "true".equals(text) || "1".equals(text) || "yes".equals(text) || "on".equals(text);
    }

    public static int intVal(Map<String, Object> body, String key, int defaultValue) {
        if (body == null || body.get(key) == null) {
            return defaultValue;
        }
        Object value = body.get(key);
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public static long longVal(Map<String, Object> body, String key, long defaultValue) {
        if (body == null || body.get(key) == null) {
            return defaultValue;
        }
        Object value = body.get(key);
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 取字符串列表。
     *
     * @return 字段缺失时返回 {@code null}（调用方据此区分「未指定」与「显式为空」）
     */
    public static List<String> strList(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Collection<?> items)) {
            return null;
        }
        List<String> result = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item == null) {
                continue;
            }
            String text = String.valueOf(item).strip();
            if (!text.isEmpty()) {
                result.add(text);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> castMap(Map<?, ?> source) {
        if (source == null) {
            return null;
        }
        if (source instanceof LinkedHashMap<?, ?>) {
            return (Map<String, Object>) source;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null) {
                copy.put(String.valueOf(k), v);
            }
        });
        return copy;
    }

    /** 从请求体中取出子对象 {@code body[key]}。 */
    public static Map<String, Object> child(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        return value instanceof Map<?, ?> map ? castMap(map) : null;
    }

    // ------------------------------------------------------------ 选择项解析

    /**
     * 解析表结构差异的勾选结果。
     *
     * <p>语义遵循 {@link SchemaSelection}：某个类别为 {@code null} 表示「全部改动」，
     * 空集合表示「不处理该类改动」；{@code tables} 为空表示「什么都不选」。</p>
     */
    public static SchemaSelection schemaSelection(Map<String, Object> body) {
        SchemaSelection selection = new SchemaSelection();
        // 允许直接传 {allowDrops:..}，也允许包一层 {selection:{...}}
        Map<String, Object> source = child(body, "selection");
        if (source == null) {
            source = body;
        }
        if (source == null) {
            selection.setTables(new ArrayList<>());
            return selection;
        }
        if (source.containsKey("allowDrops")) {
            selection.setAllowDrops(bool(source, "allowDrops", false));
        }
        if (source.containsKey("allowBreaking")) {
            selection.setAllowBreaking(bool(source, "allowBreaking", true));
        }
        List<SchemaSelection.TableSelection> tables = new ArrayList<>();
        Object rawTables = source.get("tables");
        if (rawTables instanceof Collection<?> items) {
            for (Object item : items) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                Map<String, Object> table = castMap(map);
                String tableKey = str(table, "tableKey");
                if (tableKey == null) {
                    continue;
                }
                SchemaSelection.TableSelection entry = new SchemaSelection.TableSelection(tableKey);
                entry.setCreateOrAlter(bool(table, "createOrAlter", true));
                entry.setColumns(nameSet(table, "columns"));
                entry.setIndexes(nameSet(table, "indexes"));
                entry.setConstraints(nameSet(table, "constraints"));
                tables.add(entry);
            }
        }
        selection.setTables(tables);
        return selection;
    }

    /** 解析数据差异的勾选结果；{@code tableKeys} 为空表示「全部有差异的表」。 */
    public static DataSelection dataSelection(Map<String, Object> body) {
        DataSelection selection = new DataSelection();
        Map<String, Object> source = child(body, "selection");
        if (source == null) {
            source = body;
        }
        if (source == null) {
            return selection;
        }
        List<String> tableKeys = strList(source, "tableKeys");
        if (tableKeys != null) {
            selection.setTableKeys(tableKeys);
        }
        if (source.containsKey("includeInserts")) {
            selection.setIncludeInserts(bool(source, "includeInserts", true));
        }
        if (source.containsKey("includeUpdates")) {
            selection.setIncludeUpdates(bool(source, "includeUpdates", true));
        }
        if (source.containsKey("includeDeletes")) {
            selection.setIncludeDeletes(bool(source, "includeDeletes", false));
        }
        if (source.containsKey("maxRowsPerTable")) {
            selection.setMaxRowsPerTable(intVal(source, "maxRowsPerTable", 0));
        }
        if (source.containsKey("singleTransaction")) {
            selection.setSingleTransaction(bool(source, "singleTransaction", false));
        }
        return selection;
    }

    /** 某类别字段缺失或为 {@code null} → {@code null}（全部）；数组 → 集合（空数组 = 不处理）。 */
    private static Set<String> nameSet(Map<String, Object> table, String key) {
        if (!table.containsKey(key)) {
            return null;
        }
        Object value = table.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Collection<?> items)) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>();
        for (Object item : items) {
            if (item == null) {
                continue;
            }
            String text = String.valueOf(item).strip();
            if (!text.isEmpty()) {
                names.add(text);
            }
        }
        return names;
    }

    // ---------------------------------------------------------------- 指纹

    /** 计算操作指纹：把多个部分用分隔符拼接后取 SHA-256 十六进制。 */
    public static String sha256(String... parts) {
        StringBuilder raw = new StringBuilder();
        if (parts != null) {
            for (String part : parts) {
                raw.append(part == null ? "" : part).append('\u0001');
            }
        }
        return sha256(raw.toString());
    }

    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }

    /** 解析脚本目标方言；未指定时用连接配置自身的数据库类型。 */
    public static com.dbm.domain.DbType dialect(Map<String, Object> body,
                                                com.dbm.domain.DbType fallback) {
        String override = str(body, "dialect");
        if (override == null) {
            return fallback;
        }
        String normalized = override.strip().toUpperCase(Locale.ROOT).replace("_", "");
        if ("MSSQL".equals(normalized)) {
            return com.dbm.domain.DbType.SQLSERVER;
        }
        if ("POSTGRES".equals(normalized) || "PGSQL".equals(normalized)) {
            return com.dbm.domain.DbType.POSTGRESQL;
        }
        try {
            return com.dbm.domain.DbType.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的数据库类型: " + override);
        }
    }

    /**
     * 页面用的连接配置摘要（只含页面需要的字段）。
     *
     * <p>刻意不直接内联 {@code Profile}：它带有 {@code Instant} 字段，
     * Thymeleaf 的 JS 内联序列化器不一定注册了 JavaTime 模块，转成字符串最稳。</p>
     */
    public static List<Map<String, Object>> profileOptions(
            List<com.dbm.domain.Profile> profiles) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (profiles == null) {
            return result;
        }
        for (com.dbm.domain.Profile profile : profiles) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", profile.getId());
            item.put("name", profile.getName());
            item.put("displayName", profile.displayName());
            item.put("role", profile.getRole() == null ? null : profile.getRole().name());
            item.put("roleLabel",
                    profile.getRole() == null ? null : profile.getRole().getDisplayName());
            item.put("dbType", profile.getDbType() == null ? null : profile.getDbType().name());
            item.put("dbTypeLabel",
                    profile.getDbType() == null ? null : profile.getDbType().getDisplayName());
            item.put("dbTypeCode",
                    profile.getDbType() == null ? null : profile.getDbType().getCode());
            item.put("database", profile.getDatabase());
            item.put("host", profile.getHost());
            item.put("port", profile.getPort());
            item.put("readOnly", profile.isReadOnly());
            item.put("url", profile.safeUrl());
            // 连接在本次作业中的类型与副本关系（合并向导只接受「旧库副本」作为待升级库）
            item.put("roleShortLabel",
                    profile.getRole() == null ? null : profile.getRole().getShortLabel());
            item.put("roleTag",
                    profile.getRole() == null ? null : profile.getRole().getTag());
            item.put("mergeTarget", profile.getRole() == Role.REPLICA && !profile.isReadOnly());
            item.put("parentProfileId", profile.getParentProfileId());
            item.put("copiedDatabase", profile.getCopiedDatabase());
            item.put("backupFilePath", profile.getBackupFilePath());
            result.add(item);
        }
        return result;
    }

    /** 把一组 SQL 折算成稳定字符串，用于同步前的二次确认指纹。 */
    public static String statementsFingerprint(List<String> sqls) {
        StringBuilder builder = new StringBuilder();
        if (sqls != null) {
            for (String sql : sqls) {
                String normalized = sql == null ? "" : sql.strip();
                builder.append(sha256(normalized)).append('\n');
            }
        }
        return sha256(builder.toString());
    }
}
