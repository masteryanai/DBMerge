package com.dbm.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.dbm.domain.SchemaDiff;

/**
 * 结构比对结果的 JSON 持久化：每个结果一个文件
 * {@code <data-dir>/diffs/<id>.json}。
 */
@Service
public class JsonSchemaDiffRepository implements SchemaDiffRepository {

    private static final String DIR = "diffs";
    private static final String SUFFIX = ".json";

    private final JsonStore store;

    public JsonSchemaDiffRepository(JsonStore store) {
        this.store = store;
    }

    @Override
    public void save(SchemaDiff diff) {
        if (diff == null) {
            throw new IllegalArgumentException("结构比对结果不能为空");
        }
        String id = requireId(diff.getId());
        store.write(DIR + "/" + id + SUFFIX, diff);
    }

    @Override
    public Optional<SchemaDiff> find(String id) {
        if (!validId(id)) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.read(DIR + "/" + id.trim() + SUFFIX, SchemaDiff.class, null));
    }

    @Override
    public SchemaDiff findRequired(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("比对结果不存在: " + id));
    }

    @Override
    public List<SchemaDiff> list() {
        List<SchemaDiff> result = new ArrayList<>();
        for (String name : store.list(DIR, SUFFIX)) {
            SchemaDiff diff = store.read(DIR + "/" + name, SchemaDiff.class, null);
            if (diff != null && diff.getId() != null) {
                result.add(diff);
            }
        }
        result.sort(Comparator
                .comparing(SchemaDiff::getCreatedAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
                .thenComparing(SchemaDiff::getId, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
                .reversed());
        return result;
    }

    private static String requireId(String id) {
        if (!validId(id)) {
            throw new IllegalArgumentException("非法的结构比对结果 id: " + id);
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
