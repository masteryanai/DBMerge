package com.dbm.store;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Repository;

import com.dbm.domain.MergeGuide;

/**
 * 合并引导会话的持久化：{@code <data-dir>/guides/<id>.json}，并在
 * {@code <data-dir>/guides/<id>/} 下保存每一步生成的 SQL 脚本。
 */
@Repository
public class MergeGuideRepository {

    private static final String DIR = "guides";

    private final JsonStore store;

    public MergeGuideRepository(JsonStore store) {
        this.store = store;
    }

    public void save(MergeGuide guide) {
        guide.setId(requireId(guide.getId()));
        store.write(relative(guide.getId() + ".json"), guide);
    }

    public Optional<MergeGuide> find(String id) {
        if (!validId(id)) {
            return Optional.empty();
        }
        MergeGuide guide = store.read(relative(id + ".json"), MergeGuide.class, null);
        return Optional.ofNullable(guide);
    }

    public MergeGuide findRequired(String id) {
        return find(id).orElseThrow(() ->
                new IllegalArgumentException("合并引导记录不存在: " + id));
    }

    /** 最近更新的在前。 */
    public List<MergeGuide> list() {
        List<MergeGuide> result = new ArrayList<>();
        for (String name : store.list(DIR, ".json")) {
            String id = name.substring(0, name.length() - ".json".length());
            if (!validId(id)) {
                continue;
            }
            find(id).ifPresent(result::add);
        }
        result.sort(Comparator.comparing(MergeGuide::getUpdatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return result;
    }

    public void writeScript(String id, String name, String text) {
        store.writeText(relative(requireId(id) + "/" + scriptName(name)), text);
    }

    public String readScript(String id, String name) {
        if (!validId(id)) {
            return null;
        }
        String path = relative(id + "/" + scriptName(name));
        return store.exists(path) ? store.readText(path) : null;
    }

    public boolean scriptExists(String id, String name) {
        return validId(id) && store.exists(relative(id + "/" + scriptName(name)));
    }

    public void delete(String id) {
        String safe = requireId(id);
        store.delete(relative(safe + ".json"));
        store.deleteRecursively(relative(safe));
    }

    private static String relative(String suffix) {
        return DIR + "/" + suffix;
    }

    private static String scriptName(String name) {
        String value = name == null ? "" : name.strip();
        if (!value.matches("[A-Za-z0-9._-]{1,40}")) {
            throw new IllegalArgumentException("非法的脚本文件名: " + name);
        }
        return value;
    }

    private static String requireId(String id) {
        if (!validId(id)) {
            throw new IllegalArgumentException("非法的合并引导标识: " + id);
        }
        return id;
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{4,40}");
    }
}
