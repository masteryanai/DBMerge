package com.dbm.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** 纯 BFS 父表闭包单元测试（不连数据库）。 */
class ParentTableClosureTest {

    private static Map<String, Set<String>> edges(String... pairs) {
        Map<String, Set<String>> parents = new LinkedHashMap<>();
        for (String pair : pairs) {
            String[] parts = pair.split(">");
            // 与 loadParentEdges 一致：map key 用 child 的小写，value 保留原始大小写
            parents.computeIfAbsent(parts[0].toLowerCase(java.util.Locale.ROOT),
                    k -> new LinkedHashSet<>()).add(parts[1]);
        }
        return parents;
    }

    @Test
    void addsTransitiveParentsKeepingSeedFirst() {
        Map<String, Set<String>> parents = edges(
                "child>A", "A>B", "B>root");
        LinkedHashSet<String> result = ParentTableClosureService.closure(
                List.of("child"), parents);
        assertEquals(List.of("child", "A", "B", "root"), new ArrayList<>(result));
    }

    @Test
    void keepsSeedOrderAndDeduplicatesCaseInsensitively() {
        Map<String, Set<String>> parents = edges("dbo.child>dbo.parent");
        LinkedHashSet<String> result = ParentTableClosureService.closure(
                List.of("dbo.child", "dbo.OTHER", "DBO.CHILD"), parents);
        assertEquals(List.of("dbo.child", "dbo.OTHER", "dbo.parent"), new ArrayList<>(result));
    }

    @Test
    void handlesCycleWithoutLooping() {
        Map<String, Set<String>> parents = edges("a>b", "b>a", "b>c");
        LinkedHashSet<String> result = ParentTableClosureService.closure(List.of("a"), parents);
        assertEquals(List.of("a", "b", "c"), new ArrayList<>(result));
    }

    @Test
    void returnsSeedWhenNoParents() {
        LinkedHashSet<String> result = ParentTableClosureService.closure(
                List.of("solo"), Map.of());
        assertEquals(List.of("solo"), new ArrayList<>(result));
    }

    @Test
    void rejectsWhenClosureTooLarge() {
        Map<String, Set<String>> parents = new LinkedHashMap<>();
        for (int i = 0; i < 600; i++) {
            parents.computeIfAbsent("t" + i, k -> new LinkedHashSet<>()).add("t" + (i + 1));
        }
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ParentTableClosureService.closure(List.of("t0"), parents));
        assertTrue(ex.getMessage().contains("500"));
    }
}
