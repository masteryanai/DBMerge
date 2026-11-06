package com.dbm.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.dbm.domain.MergeBatch;

/**
 * 「合并导出批次」的 JSON 持久化：每次合并导出一条
 * {@code <data-dir>/merge-batches/<id>.json}；导出的合并脚本放在
 * {@code <data-dir>/merge-batches/<id>.sql}。
 */
@Service
public class MergeBatchRepository {

    private static final String DIR = "merge-batches";
    private static final String SUFFIX = ".json";

    private final JsonStore store;

    public MergeBatchRepository(JsonStore store) {
        this.store = store;
    }

    public void save(MergeBatch batch) {
        if (batch == null) {
            throw new IllegalArgumentException("合并导出批次不能为空");
        }
        String id = requireId(batch.getId());
        store.write(DIR + "/" + id + SUFFIX, batch);
    }

    public Optional<MergeBatch> find(String id) {
        if (!validId(id)) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.read(DIR + "/" + id.trim() + SUFFIX, MergeBatch.class, null));
    }

    public MergeBatch findRequired(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("合并导出批次不存在: " + id));
    }

    public List<MergeBatch> list() {
        List<MergeBatch> result = new ArrayList<>();
        for (String name : store.list(DIR, SUFFIX)) {
            MergeBatch batch = store.read(DIR + "/" + name, MergeBatch.class, null);
            if (batch != null && batch.getId() != null) {
                result.add(batch);
            }
        }
        result.sort(Comparator
                .comparing(MergeBatch::getCreatedAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
                .thenComparing(MergeBatch::getId, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
                .reversed());
        return result;
    }

    public String writeScript(String id, String text) {
        String safeId = requireId(id);
        String relative = DIR + "/" + safeId + ".sql";
        store.writeText(relative, text);
        return relative;
    }

    public String readScript(String id) {
        if (!validId(id)) {
            return null;
        }
        return store.readText(DIR + "/" + id.trim() + ".sql");
    }

    public void delete(String id) {
        if (!validId(id)) {
            return;
        }
        String safeId = id.trim();
        store.delete(DIR + "/" + safeId + SUFFIX);
        store.delete(DIR + "/" + safeId + ".sql");
    }

    private static String requireId(String id) {
        if (!validId(id)) {
            throw new IllegalArgumentException("非法的合并导出批次 id: " + id);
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
