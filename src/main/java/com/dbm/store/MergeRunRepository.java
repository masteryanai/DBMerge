package com.dbm.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.dbm.domain.MergeRun;

/**
 * 合并向导记录的 JSON 持久化：每次合并一条
 * {@code <data-dir>/merge-runs/<id>.json}；导出的正式脚本放在
 * {@code <data-dir>/merge-runs/<id>.sql}。
 */
@Service
public class MergeRunRepository {

    private static final String DIR = "merge-runs";
    private static final String SUFFIX = ".json";

    private final JsonStore store;

    public MergeRunRepository(JsonStore store) {
        this.store = store;
    }

    public void save(MergeRun run) {
        if (run == null) {
            throw new IllegalArgumentException("合并记录不能为空");
        }
        String id = requireId(run.getId());
        store.write(DIR + "/" + id + SUFFIX, run);
    }

    public Optional<MergeRun> find(String id) {
        if (!validId(id)) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.read(DIR + "/" + id.trim() + SUFFIX, MergeRun.class, null));
    }

    public MergeRun findRequired(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("合并记录不存在: " + id));
    }

    public List<MergeRun> list() {
        List<MergeRun> result = new ArrayList<>();
        for (String name : store.list(DIR, SUFFIX)) {
            MergeRun run = store.read(DIR + "/" + name, MergeRun.class, null);
            if (run != null && run.getId() != null) {
                result.add(run);
            }
        }
        result.sort(Comparator
                .comparing(MergeRun::getCreatedAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
                .thenComparing(MergeRun::getId, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
                .reversed());
        return result;
    }

    /** 保存导出的正式合并脚本（.sql），返回相对路径。 */
    public String writeScript(String id, String text) {
        String safeId = requireId(id);
        String relative = DIR + "/" + safeId + ".sql";
        store.writeText(relative, text);
        return relative;
    }

    /** 读取导出的正式合并脚本；未导出时返回 null。 */
    public String readScript(String id) {
        if (!validId(id)) {
            return null;
        }
        return store.readText(DIR + "/" + id.trim() + ".sql");
    }

    /** 删除合并记录及其导出的脚本文件。 */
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
            throw new IllegalArgumentException("非法的合并记录 id: " + id);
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
