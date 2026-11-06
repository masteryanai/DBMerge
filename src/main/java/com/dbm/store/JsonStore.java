package com.dbm.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.dbm.config.DbMergeProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

/**
 * Tiny JSON file store used for all of the tool's own metadata.
 *
 * <p>The tool keeps <strong>no</strong> metadata in the inspected databases, so
 * it never has to create a table anywhere. Every file is written atomically
 * (temp file + move) so a crash can never leave a half-written document.</p>
 */
@Slf4j
@Component
public class JsonStore {

    private final Path root;
    private final ObjectMapper mapper;
    /** 单行 JSON（JSONL）专用：不能带缩进，否则一行会被写成多行，追加式文件无法按行解析。 */
    private final ObjectMapper lineMapper;

    public JsonStore(DbMergeProperties properties) {
        this.root = properties.dataPath();
        this.mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(SerializationFeature.INDENT_OUTPUT)
                .serializationInclusion(JsonInclude.Include.NON_NULL)
                .build();
        this.lineMapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(SerializationFeature.INDENT_OUTPUT)
                .serializationInclusion(JsonInclude.Include.NON_NULL)
                .build();
    }

    @PostConstruct
    void init() {
        try {
            Files.createDirectories(root);
            for (String dir : List.of("snapshots", "diffs", "datadiffs", "scripts", "audit")) {
                Files.createDirectories(root.resolve(dir));
            }
            log.info("DBMerge 数据目录: {}", root);
        } catch (IOException e) {
            throw new IllegalStateException("无法初始化数据目录 " + root, e);
        }
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    public Path root() {
        return root;
    }

    public Path path(String relative) {
        Path p = root.resolve(relative).normalize();
        if (!p.startsWith(root)) {
            throw new IllegalArgumentException("非法的数据路径: " + relative);
        }
        return p;
    }

    /** Reads a document, returning {@code defaultValue} when absent. */
    public <T> T read(String relative, TypeReference<T> type, T defaultValue) {
        Path p = path(relative);
        if (!Files.exists(p)) {
            return defaultValue;
        }
        try {
            return mapper.readValue(Files.readString(p, StandardCharsets.UTF_8), type);
        } catch (IOException e) {
            log.error("读取 {} 失败: {}", p, e.getMessage());
            throw new IllegalStateException("读取数据文件失败: " + relative, e);
        }
    }

    /** Reads a document into a concrete class. */
    public <T> T read(String relative, Class<T> type, T defaultValue) {
        Path p = path(relative);
        if (!Files.exists(p)) {
            return defaultValue;
        }
        try {
            return mapper.readValue(Files.readString(p, StandardCharsets.UTF_8), type);
        } catch (IOException e) {
            log.error("读取 {} 失败: {}", p, e.getMessage());
            throw new IllegalStateException("读取数据文件失败: " + relative, e);
        }
    }

    /** Atomically writes a document. */
    public void write(String relative, Object value) {
        Path p = path(relative);
        try {
            Files.createDirectories(p.getParent());
            byte[] bytes = mapper.writeValueAsBytes(value);
            Path tmp = Files.createTempFile(p.getParent(), p.getFileName().toString(), ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("写入数据文件失败: " + relative, e);
        }
    }

    /** Writes raw text (used for generated .sql files). */
    public void writeText(String relative, String text) {
        Path p = path(relative);
        try {
            Files.createDirectories(p.getParent());
            Path tmp = Files.createTempFile(p.getParent(), p.getFileName().toString(), ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("写入文本文件失败: " + relative, e);
        }
    }

    public String readText(String relative) {
        Path p = path(relative);
        if (!Files.exists(p)) {
            return null;
        }
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取文本文件失败: " + relative, e);
        }
    }

    /** Appends one JSON line to an append-only file (single line, no pretty printing). */
    public void appendLine(String relative, Object value) {
        Path p = path(relative);
        try {
            Files.createDirectories(p.getParent());
            String line = lineMapper.writeValueAsString(value);
            Files.writeString(p, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.error("追加写入 {} 失败: {}", p, e.getMessage());
        }
    }

    /** Serialises a value to a single-line JSON string (for JSONL rewrite). */
    public String toJsonLine(Object value) {
        try {
            return lineMapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException("序列化数据失败", e);
        }
    }

    public List<String> list(String directory, String suffix) {
        Path dir = path(directory);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> suffix == null || n.endsWith(suffix))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    public boolean exists(String relative) {
        return Files.exists(path(relative));
    }

    public void delete(String relative) {
        try {
            Files.deleteIfExists(path(relative));
        } catch (IOException e) {
            log.warn("删除 {} 失败: {}", relative, e.getMessage());
        }
    }

    public void deleteRecursively(String relative) {
        Path p = path(relative);
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException e) {
                    log.warn("删除 {} 失败: {}", f, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("删除目录 {} 失败: {}", p, e.getMessage());
        }
    }

    public long sizeBytes(String relative) {
        Path p = path(relative);
        if (!Files.isRegularFile(p)) {
            return 0;
        }
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }
}
