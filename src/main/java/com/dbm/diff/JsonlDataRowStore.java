package com.dbm.diff;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.store.JsonStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import lombok.extern.slf4j.Slf4j;

/**
 * 行级差异的追加式 JSONL 存储。
 *
 * <p>每个数据比对结果一个目录 {@code <data-dir>/datadiffs/<dataDiffId>/}，
 * 其中每张表每种变更类型一个文件：
 * {@code rows-<safeTableKey>-<TYPE>.jsonl}，每行是一条完整 {@link RowDiff} JSON。
 * 写入时同步维护行起始字节偏移索引与计数，因此分页读取与计数都不必重新解析整个文件。</p>
 */
@Slf4j
@Service
public class JsonlDataRowStore implements DataRowStore {

    private static final String BASE_DIR = "datadiffs";
    private static final String FILE_PREFIX = "rows-";
    private static final String FILE_SUFFIX = ".jsonl";
    private static final int WRITE_BUFFER = 64 * 1024;

    private final JsonStore store;
    /** 行级 JSON 必须单行输出，所以复制一份关闭缩进的 mapper（JsonStore 的 mapper 带 INDENT_OUTPUT）。 */
    private final ObjectMapper lineMapper;

    /** key = dataDiffId|tableKey|TYPE 的写入句柄（仅在比对进行中存在）。 */
    private final Map<String, Handle> handles = new LinkedHashMap<>();
    /** key = dataDiffId|tableKey|TYPE 的已计数缓存（finish 后仍保留）。 */
    private final Map<String, Long> counts = new HashMap<>();
    /** key = dataDiffId|tableKey|TYPE 的已扫描偏移缓存（外部读取历史结果时使用）。 */
    private final Map<String, List<Long>> offsetsCache = new HashMap<>();

    public JsonlDataRowStore(JsonStore store) {
        this.store = store;
        this.lineMapper = store.mapper().copy().disable(SerializationFeature.INDENT_OUTPUT);
    }

    @Override
    public synchronized String begin(String dataDiffId) {
        String id = requireId(dataDiffId);
        Path dir = store.path(BASE_DIR + "/" + id);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建数据比对存储目录: " + dir, e);
        }
        return dir.toAbsolutePath().normalize().toString();
    }

    @Override
    public synchronized void append(String dataDiffId, String tableKey, RowDiff row) {
        String id = requireId(dataDiffId);
        if (row == null || row.getChange() == null) {
            throw new IllegalArgumentException("行差异不能为空");
        }
        if (row.getChange() == RowChangeType.UNCHANGED) {
            // 未变化的行只计数，不落盘
            return;
        }
        String key = key(id, tableKey, row.getChange());
        Handle handle = handles.get(key);
        if (handle == null) {
            handle = openHandle(id, tableKey, row.getChange());
            handles.put(key, handle);
            offsetsCache.remove(key);
        }
        try {
            byte[] bytes = lineMapper.writeValueAsBytes(row);
            handle.offsets.add(handle.written);
            handle.out.write(bytes);
            handle.out.write('\n');
            handle.written += bytes.length + 1L;
            handle.count++;
            counts.put(key, handle.count);
        } catch (IOException e) {
            throw new IllegalStateException("写出行差异失败: " + handle.path, e);
        }
    }

    @Override
    public synchronized List<RowDiff> read(String dataDiffId, String tableKey, RowChangeType type,
                                           int offset, int limit) {
        String id = requireId(dataDiffId);
        if (type == null || limit <= 0) {
            return List.of();
        }
        String key = key(id, tableKey, type);
        Handle handle = handles.get(key);
        if (handle != null) {
            flush(handle);
        }
        Path path = filePath(id, tableKey, type);
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        List<Long> offsets = offsets(key, path);
        int from = Math.max(offset, 0);
        if (from >= offsets.size()) {
            return List.of();
        }
        int to = Math.min(offsets.size(), from + limit);
        List<RowDiff> rows = new ArrayList<>(to - from);
        try (InputStream raw = Files.newInputStream(path)) {
            skipFully(raw, offsets.get(from));
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(raw, StandardCharsets.UTF_8), WRITE_BUFFER);
            for (int i = from; i < to; i++) {
                String line = reader.readLine();
                if (line == null) {
                    break;
                }
                if (line.isBlank()) {
                    continue;
                }
                try {
                    RowDiff row = lineMapper.readValue(line, RowDiff.class);
                    if (row != null) {
                        rows.add(row);
                    }
                } catch (JsonProcessingException e) {
                    // 崩溃残留的半行等脏数据：跳过并记录，不影响其他差异行
                    log.warn("跳过无法解析的差异行 {}:{}: {}", path.getFileName(), i, e.getOriginalMessage());
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取行差异失败: " + path, e);
        }
        return rows;
    }

    @Override
    public synchronized long count(String dataDiffId, String tableKey, RowChangeType type) {
        String id = requireId(dataDiffId);
        if (type == null) {
            return -1;
        }
        String key = key(id, tableKey, type);
        Handle handle = handles.get(key);
        if (handle != null) {
            return handle.count;
        }
        Long cached = counts.get(key);
        if (cached != null) {
            return cached;
        }
        Path dir = store.path(BASE_DIR + "/" + id);
        if (!Files.isDirectory(dir)) {
            return -1;
        }
        Path path = filePath(id, tableKey, type);
        if (!Files.isRegularFile(path)) {
            // 目录存在但该类型没有差异行
            return 0;
        }
        try {
            List<Long> offsets = scanOffsets(path);
            offsetsCache.put(key, offsets);
            counts.put(key, (long) offsets.size());
            return offsets.size();
        } catch (IOException e) {
            throw new IllegalStateException("统计行差异失败: " + path, e);
        }
    }

    @Override
    public synchronized void finish(String dataDiffId) {
        String id = requireId(dataDiffId);
        String prefix = id + "|";
        List<String> keys = new ArrayList<>();
        for (String key : handles.keySet()) {
            if (key.startsWith(prefix)) {
                keys.add(key);
            }
        }
        for (String key : keys) {
            Handle handle = handles.remove(key);
            if (handle == null) {
                continue;
            }
            try {
                handle.out.flush();
                handle.out.close();
            } catch (IOException e) {
                log.warn("关闭行差异文件失败: {}", handle.path, e);
            }
        }
    }

    // ------------------------------------------------------------------ 内部实现

    private Handle openHandle(String dataDiffId, String tableKey, RowChangeType type) {
        Path path = filePath(dataDiffId, tableKey, type);
        try {
            Files.createDirectories(path.getParent());
            List<Long> offsets = Files.isRegularFile(path) ? scanOffsets(path) : new ArrayList<>();
            long size = Files.isRegularFile(path) ? Files.size(path) : 0L;
            OutputStream out = new BufferedOutputStream(new FileOutputStream(path.toFile(), true), WRITE_BUFFER);
            return new Handle(path, out, offsets, size, offsets.size());
        } catch (IOException e) {
            throw new IllegalStateException("无法打开行差异文件: " + path, e);
        }
    }

    private List<Long> offsets(String key, Path path) {
        Handle handle = handles.get(key);
        if (handle != null) {
            return handle.offsets;
        }
        List<Long> cached = offsetsCache.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            List<Long> offsets = scanOffsets(path);
            offsetsCache.put(key, offsets);
            counts.put(key, (long) offsets.size());
            return offsets;
        } catch (IOException e) {
            throw new IllegalStateException("索引行差异文件失败: " + path, e);
        }
    }

    /** 扫描 JSONL 文件，返回每行起始字节偏移；未以换行结尾的残缺行不计入。 */
    private static List<Long> scanOffsets(Path path) throws IOException {
        List<Long> offsets = new ArrayList<>();
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[WRITE_BUFFER];
            long position = 0L;
            long lineStart = 0L;
            int read;
            while ((read = in.read(buffer)) > 0) {
                for (int i = 0; i < read; i++) {
                    position++;
                    if (buffer[i] == '\n') {
                        offsets.add(lineStart);
                        lineStart = position;
                    }
                }
            }
        }
        return offsets;
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
            } else if (in.read() >= 0) {
                remaining--;
            } else {
                return;
            }
        }
    }

    private static void flush(Handle handle) {
        try {
            handle.out.flush();
        } catch (IOException e) {
            log.warn("刷新行差异文件失败: {}", handle.path, e);
        }
    }

    private Path filePath(String dataDiffId, String tableKey, RowChangeType type) {
        return store.path(BASE_DIR + "/" + dataDiffId + "/" + FILE_PREFIX
                + safeTableKey(tableKey) + "-" + type.name() + FILE_SUFFIX);
    }

    /** 表 key 转文件系统安全名：小写，非字母数字转下划线。 */
    static String safeTableKey(String tableKey) {
        String value = tableKey == null ? "" : tableKey.trim().toLowerCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
            builder.append(safe ? c : '_');
        }
        return builder.length() == 0 ? "table" : builder.toString();
    }

    private static String key(String dataDiffId, String tableKey, RowChangeType type) {
        return dataDiffId + "|" + (tableKey == null ? "" : tableKey) + "|" + type.name();
    }

    private static String requireId(String dataDiffId) {
        if (!validId(dataDiffId)) {
            throw new IllegalArgumentException("非法的数据比对 id: " + dataDiffId);
        }
        return dataDiffId.trim();
    }

    private static boolean validId(String id) {
        if (id == null || id.isBlank() || id.length() > 128) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static final class Handle {
        private final Path path;
        private final OutputStream out;
        private final List<Long> offsets;
        private long written;
        private long count;

        private Handle(Path path, OutputStream out, List<Long> offsets, long written, long count) {
            this.path = path;
            this.out = out;
            this.offsets = offsets;
            this.written = written;
            this.count = count;
        }
    }
}
