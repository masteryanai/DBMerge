package com.dbm.safety;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

import org.springframework.stereotype.Component;

import com.dbm.config.DbMergeProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

/**
 * Append-only audit trail. Every connection attempt, every executed write
 * statement and every rejected safety violation is recorded in
 * {@code <data-dir>/audit/audit-yyyyMMdd.jsonl}.
 *
 * <p>The audit log is the evidence that the original database was never
 * modified, so it is never truncated by the application.</p>
 */
@Slf4j
@Component
public class AuditService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final Path auditDir;
    private final ObjectMapper mapper;
    private final Object lock = new Object();

    public AuditService(DbMergeProperties properties) {
        this.auditDir = properties.resolveData("audit");
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @PostConstruct
    void init() {
        try {
            Files.createDirectories(auditDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建审计日志目录 " + auditDir, e);
        }
    }

    /** Records a rejected operation (the most important entries). */
    public void denied(String action, String target, String reason) {
        write("DENIED", action, target, reason);
    }

    public void allowed(String action, String target, String detail) {
        write("ALLOWED", action, target, detail);
    }

    public void info(String action, String target, String detail) {
        write("INFO", action, target, detail);
    }

    public void error(String action, String target, String detail) {
        write("ERROR", action, target, detail);
    }

    private void write(String level, String action, String target, String detail) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ts", ZonedDateTime.now().format(TS));
        entry.put("level", level);
        entry.put("action", action);
        entry.put("target", target);
        entry.put("detail", detail);
        entry.put("thread", Thread.currentThread().getName());
        String line;
        try {
            line = mapper.writeValueAsString(entry);
        } catch (Exception e) {
            line = "{\"ts\":\"" + entry.get("ts") + "\",\"level\":\"" + level
                    + "\",\"action\":\"" + action + "\",\"detail\":\"<unserializable>\"}";
        }
        if ("DENIED".equals(level) || "ERROR".equals(level)) {
            log.warn("审计 {} {} -> {} : {}", level, action, target, detail);
        } else {
            log.debug("审计 {} {} -> {} : {}", level, action, target, detail);
        }
        Path file = auditDir.resolve("audit-" + LocalDate.now().format(DAY) + ".jsonl");
        synchronized (lock) {
            try {
                Files.writeString(file, line + System.lineSeparator(),
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                log.error("写入审计日志失败 {}: {}", file, e.getMessage());
            }
        }
    }

    /** @return the audit directory (used by the audit viewer page). */
    public Path auditDir() {
        return auditDir;
    }
}
