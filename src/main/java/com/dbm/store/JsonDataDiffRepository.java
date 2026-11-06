package com.dbm.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.dbm.domain.DataDiff;

/**
 * 数据比对结果的 JSON 持久化：每个结果一个目录
 * {@code <data-dir>/datadiffs/<id>/diff.json}（行级差异由
 * {@code JsonlDataRowStore} 写在同一目录下）。
 */
@Service
public class JsonDataDiffRepository implements DataDiffRepository {

    private static final String DIR = "datadiffs";
    private static final String FILE = "diff.json";

    private final JsonStore store;

    public JsonDataDiffRepository(JsonStore store) {
        this.store = store;
    }

    @Override
    public void save(DataDiff diff) {
        if (diff == null) {
            throw new IllegalArgumentException("数据比对结果不能为空");
        }
        String id = requireId(diff.getId());
        store.write(DIR + "/" + id + "/" + FILE, diff);
    }

    @Override
    public Optional<DataDiff> find(String id) {
        if (!validId(id)) {
            return Optional.empty();
        }
        String trimmed = id.trim();
        return Optional.ofNullable(store.read(DIR + "/" + trimmed + "/" + FILE, DataDiff.class, null));
    }

    @Override
    public DataDiff findRequired(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("比对结果不存在: " + id));
    }

    @Override
    public List<DataDiff> list() {
        Path root = store.path(DIR);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<DataDiff> result = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                String name = dir.getFileName().toString();
                if (!validId(name)) {
                    continue;
                }
                DataDiff diff = store.read(DIR + "/" + name + "/" + FILE, DataDiff.class, null);
                if (diff != null && diff.getId() != null) {
                    result.add(diff);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取数据比对结果目录失败: " + root, e);
        }
        result.sort(Comparator
                .comparing(DataDiff::getCreatedAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
                .thenComparing(DataDiff::getId, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
                .reversed());
        return result;
    }

    private static String requireId(String id) {
        if (!validId(id)) {
            throw new IllegalArgumentException("非法的数据比对结果 id: " + id);
        }
        return id.trim();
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
}
