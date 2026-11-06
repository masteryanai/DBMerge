package com.dbm.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.safety.AuditService;
import com.dbm.store.JsonStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 审计与安全页面：浏览 {@code <data-dir>/audit/} 下的 JSONL 审计文件。
 *
 * <p>审计文件只追加、不修改，是「源库从未被写入」的证据；这里提供只读查看、
 * 级别过滤与关键字检索，不提供任何删除或改写能力。</p>
 */
@Controller
public class AuditController {

    private static final Pattern SAFE_FILE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,120}");
    private static final List<String> LEVELS = List.of("ALL", "DENIED", "ALLOWED", "INFO", "ERROR");
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 2000;

    private final JsonStore store;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public AuditController(JsonStore store, AuditService audit) {
        this.store = store;
        this.audit = audit;
        this.mapper = store.mapper();
    }

    // ------------------------------------------------------------------- pages

    @GetMapping("/audit")
    public String page(Model model) {
        List<Map<String, Object>> files = fileViews();
        model.addAttribute("pageTitle", "审计与安全");
        model.addAttribute("breadcrumb", "系统");
        model.addAttribute("files", files);
        model.addAttribute("levels", LEVELS);
        model.addAttribute("defaultFile", files.isEmpty() ? null : files.get(0).get("name"));
        model.addAttribute("auditDir", audit.auditDir().toString());
        return "audit";
    }

    // -------------------------------------------------------------------- REST

    /** 审计文件列表（按日期倒序，最新在前）。 */
    @GetMapping("/api/audit/files")
    @ResponseBody
    public List<Map<String, Object>> files() {
        return fileViews();
    }

    /**
     * 读取并过滤审计内容。
     *
     * @param file  文件名（缺省取最新文件）
     * @param level ALL / DENIED / ALLOWED / INFO / ERROR
     * @param q     关键字（对时间、级别、动作、对象、详情、线程做包含匹配）
     * @param limit 最多返回条数（默认 200，上限 2000，取最新的 N 条）
     */
    @GetMapping("/api/audit")
    @ResponseBody
    public Map<String, Object> entries(@RequestParam(required = false) String file,
                                       @RequestParam(required = false, defaultValue = "ALL") String level,
                                       @RequestParam(required = false, defaultValue = "") String q,
                                       @RequestParam(required = false, defaultValue = "200") int limit) {
        String normalizedLevel = level == null || level.isBlank()
                ? "ALL" : level.trim().toUpperCase(Locale.ROOT);
        if (!LEVELS.contains(normalizedLevel)) {
            throw new IllegalArgumentException("未知的审计级别：" + level);
        }
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));

        List<Map<String, Object>> payload = new ArrayList<>();
        String resolvedFile = resolveFile(file);
        int totalLines = 0;
        int parseErrors = 0;
        int matched = 0;
        if (resolvedFile != null) {
            Path path = store.path("audit/" + resolvedFile);
            List<String> lines;
            try {
                lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("读取审计文件失败：" + resolvedFile, e);
            }
            String keyword = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                totalLines++;
                Map<String, Object> raw;
                try {
                    raw = mapper.readValue(line, new TypeReference<Map<String, Object>>() {
                    });
                } catch (Exception e) {
                    parseErrors++;
                    continue;
                }
                if (raw == null) {
                    continue;
                }
                String entryLevel = text(raw.get("level"));
                if (!"ALL".equals(normalizedLevel) && !normalizedLevel.equalsIgnoreCase(entryLevel)) {
                    continue;
                }
                if (!keyword.isEmpty() && !matchesKeyword(raw, keyword)) {
                    continue;
                }
                matched++;
                payload.add(entryView(raw));
            }
        }
        int from = Math.max(0, payload.size() - safeLimit);
        List<Map<String, Object>> entries = new ArrayList<>(payload.subList(from, payload.size()));
        Collections.reverse(entries); // 最新记录排在最前

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("file", resolvedFile);
        result.put("level", normalizedLevel);
        result.put("q", q == null ? "" : q.trim());
        result.put("limit", safeLimit);
        result.put("totalLines", totalLines);
        result.put("matched", matched);
        result.put("returned", entries.size());
        result.put("parseErrors", parseErrors);
        result.put("entries", entries);
        return result;
    }

    // ------------------------------------------------------------------ helpers

    private List<Map<String, Object>> fileViews() {
        List<String> names = new ArrayList<>(store.list("audit", ".jsonl"));
        Collections.reverse(names); // 文件名含日期，倒序即最新在前
        List<Map<String, Object>> out = new ArrayList<>(names.size());
        for (String name : names) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            try {
                Path path = store.path("audit/" + name);
                m.put("sizeBytes", Files.size(path));
                m.put("sizeText", WebText.bytes(Files.size(path)));
                Instant modified = Files.getLastModifiedTime(path).toInstant();
                m.put("modifiedAtText", WebText.time(modified));
            } catch (IOException e) {
                m.put("sizeBytes", 0L);
                m.put("sizeText", "—");
                m.put("modifiedAtText", "—");
            }
            out.add(m);
        }
        return out;
    }

    /** 解析目标文件；未指定时取最新文件，没有文件返回 null。 */
    private String resolveFile(String file) {
        if (file == null || file.isBlank()) {
            List<String> names = store.list("audit", ".jsonl");
            return names.isEmpty() ? null : names.get(names.size() - 1);
        }
        String name = file.trim();
        if (!SAFE_FILE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("非法的审计文件名：" + file);
        }
        if (!store.exists("audit/" + name) || !Files.isRegularFile(store.path("audit/" + name))) {
            throw new IllegalArgumentException("审计文件不存在：" + name);
        }
        return name;
    }

    private static Map<String, Object> entryView(Map<String, Object> raw) {
        Map<String, Object> m = new LinkedHashMap<>();
        String level = text(raw.get("level"));
        m.put("ts", text(raw.get("ts")));
        m.put("level", level == null ? "INFO" : level);
        m.put("levelClass", levelClass(level));
        m.put("action", text(raw.get("action")));
        m.put("target", text(raw.get("target")));
        m.put("detail", text(raw.get("detail")));
        m.put("thread", text(raw.get("thread")));
        return m;
    }

    private static String levelClass(String level) {
        if (level == null) {
            return "badge--muted";
        }
        return switch (level.toUpperCase(Locale.ROOT)) {
            case "DENIED", "ERROR" -> "badge--danger";
            case "ALLOWED" -> "badge--ok";
            case "INFO" -> "badge--info";
            default -> "badge--muted";
        };
    }

    private static boolean matchesKeyword(Map<String, Object> raw, String keyword) {
        for (String key : List.of("ts", "level", "action", "target", "detail", "thread")) {
            String value = text(raw.get(key));
            if (value != null && value.toLowerCase(Locale.ROOT).contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return null;
    }
}
