package com.dbm.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.store.JsonStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 生成出来的 SQL 脚本库：脚本既落在磁盘上（.sql 便于直接拿走执行），
 * 也记一条索引，页面上可以列出、预览、下载。
 *
 * <p>文件布局：{@code <data-dir>/scripts/<id>.json}（结构化语句）、
 * {@code <data-dir>/scripts/<id>.sql}（渲染后的脚本文本）、
 * {@code <data-dir>/scripts/index.jsonl}（追加式索引）。</p>
 */
@Slf4j
@Service
public class ScriptLibrary {

    private static final String DIR = "scripts";
    private static final String INDEX_FILE = DIR + "/index.jsonl";
    private static final String ID_PATTERN = "[A-Za-z0-9_-]{2,64}";

    private final JsonStore store;

    public ScriptLibrary(JsonStore store) {
        this.store = store;
    }

    /** 保存脚本（自动补 id / 时间 / 生成器信息），返回同一个实例。 */
    public SqlScript save(SqlScript script) {
        if (script == null) {
            throw new IllegalArgumentException("脚本不能为空");
        }
        if (script.getId() == null || script.getId().isBlank()) {
            script.setId(newId(script.getKind() == SqlScript.Kind.DATA ? "dc" : "sc"));
        }
        if (!script.getId().matches(ID_PATTERN)) {
            throw new IllegalArgumentException("非法的脚本编号: " + script.getId());
        }
        if (script.getCreatedAt() == null) {
            script.setCreatedAt(Instant.now());
        }
        if (script.getGeneratedBy() == null || script.getGeneratedBy().isBlank()) {
            script.setGeneratedBy("DBMerge 1.0.0");
        }
        if (script.getStatements() == null) {
            script.setStatements(new ArrayList<>());
        }
        if (script.getWarnings() == null) {
            script.setWarnings(new ArrayList<>());
        }

        String id = script.getId();
        store.write(jsonPath(id), script);
        store.writeText(sqlPath(id), script.renderScript());

        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("id", id);
        meta.put("kind", script.getKind());
        meta.put("dialect", script.getDialect());
        meta.put("title", script.getTitle());
        meta.put("createdAt", script.getCreatedAt());
        meta.put("sourceDatabase", script.getSourceDatabase());
        meta.put("targetDatabase", script.getTargetDatabase());
        meta.put("statementCount", script.getStatements().size());
        meta.put("highRiskCount", countHighRisk(script));
        meta.put("warningCount", script.getWarnings().size());
        meta.put("sizeBytes", store.sizeBytes(sqlPath(id)));
        store.appendLine(INDEX_FILE, meta);
        log.info("已保存 SQL 脚本 {}（{} 条语句）", id, script.getStatements().size());
        return script;
    }

    /** 索引列表，最新在前。 */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>();
        String text = store.readText(INDEX_FILE);
        if (text != null) {
            for (String line : text.split("\\R")) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    result.add(store.mapper().readValue(line, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    }));
                } catch (Exception e) {
                    log.debug("忽略损坏的脚本索引行: {}", e.getMessage());
                }
            }
        }
        if (result.isEmpty()) {
            result.addAll(rebuildIndexFromFiles());
        }
        java.util.Collections.reverse(result);
        return result;
    }

    public SqlScript load(String id) {
        return store.read(jsonPath(id), SqlScript.class, null);
    }

    public SqlScript loadRequired(String id) {
        SqlScript script = load(id);
        if (script == null) {
            throw new IllegalArgumentException("脚本不存在: " + id);
        }
        return script;
    }

    /** 下载用的脚本文本；源文件缺失时用结构化脚本重新渲染。 */
    public String text(String id) {
        String text = store.readText(sqlPath(id));
        if (text != null) {
            return text;
        }
        SqlScript script = load(id);
        return script == null ? null : script.renderScript();
    }

    public boolean exists(String id) {
        return id != null && id.matches(ID_PATTERN) && store.exists(jsonPath(id));
    }

    /**
     * 删除一个已导出的脚本（结构化 JSON、渲染后的 SQL，以及索引里的对应行）。
     *
     * @return 是否真的删掉了内容
     */
    public boolean delete(String id) {
        if (id == null || !id.matches(ID_PATTERN)) {
            return false;
        }
        boolean existed = store.exists(jsonPath(id)) || store.exists(sqlPath(id));
        store.delete(jsonPath(id));
        store.delete(sqlPath(id));
        rewriteIndexWithout(id);
        return existed;
    }

    /** 重写脚本索引，剔除已删除的脚本（索引是 JSONL，必须保持单行）。 */
    private void rewriteIndexWithout(String removedId) {
        List<Map<String, Object>> metas = new ArrayList<>(list());
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> meta : metas) {
            Object id = meta.get("id");
            if (id != null && removedId.equals(String.valueOf(id))) {
                continue;
            }
            try {
                sb.append(store.toJsonLine(meta)).append('\n');
            } catch (RuntimeException e) {
                log.debug("重写脚本索引时跳过一条记录: {}", e.getMessage());
            }
        }
        store.writeText(INDEX_FILE, sb.toString());
    }

    /** 返回只含前 {@code limit} 条语句的轻量脚本（用于页面预览，不落盘）。 */
    public static SqlScript preview(SqlScript script, int limit) {
        if (script == null || script.getStatements() == null) {
            return script;
        }
        if (limit <= 0 || script.getStatements().size() <= limit) {
            return script;
        }
        List<SqlStatement> head = new ArrayList<>(script.getStatements().subList(0, limit));
        return SqlScript.builder()
                .id(script.getId())
                .kind(script.getKind())
                .dialect(script.getDialect())
                .title(script.getTitle())
                .createdAt(script.getCreatedAt())
                .sourceDatabase(script.getSourceDatabase())
                .targetDatabase(script.getTargetDatabase())
                .generatedBy(script.getGeneratedBy())
                .statements(head)
                .warnings(script.getWarnings())
                .build();
    }

    private List<Map<String, Object>> rebuildIndexFromFiles() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (String name : store.list(DIR, ".json")) {
            if ("index.jsonl".equals(name)) {
                continue;
            }
            String id = name.substring(0, name.length() - ".json".length());
            SqlScript script = load(id);
            if (script == null) {
                continue;
            }
            Map<String, Object> meta = new java.util.LinkedHashMap<>();
            meta.put("id", id);
            meta.put("kind", script.getKind());
            meta.put("dialect", script.getDialect());
            meta.put("title", script.getTitle());
            meta.put("createdAt", script.getCreatedAt());
            meta.put("sourceDatabase", script.getSourceDatabase());
            meta.put("targetDatabase", script.getTargetDatabase());
            meta.put("statementCount",
                    script.getStatements() == null ? 0 : script.getStatements().size());
            meta.put("highRiskCount", countHighRisk(script));
            meta.put("warningCount", script.getWarnings() == null ? 0 : script.getWarnings().size());
            meta.put("sizeBytes", store.sizeBytes(sqlPath(id)));
            result.add(meta);
        }
        // 索引重建后按创建时间倒序，保证「最新在前」与正常索引路径一致
        result.sort((a, b) -> createdSortKey(b).compareTo(createdSortKey(a)));
        return result;
    }

    /** 排序键：Instant 统一成 ISO 文本，缺失时用空串（排最后）。 */
    private static String createdSortKey(Map<String, Object> meta) {
        Object value = meta.get("createdAt");
        if (value == null) {
            return "";
        }
        if (value instanceof Instant instant) {
            return instant.toString();
        }
        String text = String.valueOf(value);
        try {
            return Instant.parse(text).toString();
        } catch (Exception ignored) {
            return text;
        }
    }

    private static int countHighRisk(SqlScript script) {
        if (script.getStatements() == null) {
            return 0;
        }
        return (int) script.getStatements().stream()
                .filter(s -> s.getRisk() == SqlStatement.Risk.HIGH)
                .count();
    }

    private static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String jsonPath(String id) {
        return DIR + "/" + id + ".json";
    }

    private static String sqlPath(String id) {
        return DIR + "/" + id + ".sql";
    }
}
