package com.dbm.diff;

import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.jdbc.ConnectionFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

/**
 * 计算「选表范围的父表闭包」：用户勾选子表时，把外键指向的父表自动补进范围，
 * 避免同步时报 FK 冲突（父行尚未写入目标库）。
 *
 * <p>当前实现支持 SQL Server（sys.foreign_keys）；其他方言返回 unsupported，
 * 前端只提示不会自动补表。</p>
 */
@Service
public class ParentTableClosureService {

    /** 范围上限，避免一次带入过多表。 */
    private static final int MAX_TABLES = 500;

    public record Result(List<String> tableKeys, List<String> added, boolean supported) {
    }

    private final ConnectionFactory connectionFactory;

    public ParentTableClosureService(ConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
    }

    public Result expand(Profile profile, List<String> tableKeys) {
        if (tableKeys == null || tableKeys.isEmpty()) {
            return new Result(List.of(), List.of(), true);
        }
        if (profile.getDbType() != DbType.SQLSERVER) {
            return new Result(new ArrayList<>(tableKeys), List.of(), false);
        }
        try (Connection connection = connectionFactory.openReadOnly(profile)) {
            Map<String, Set<String>> parents = loadParentEdges(connection);
            LinkedHashSet<String> expanded = closure(tableKeys, parents);
            List<String> added = new ArrayList<>();
            Set<String> seedLower = lower(tableKeys);
            for (String key : expanded) {
                if (!seedLower.contains(key.toLowerCase(Locale.ROOT))) {
                    added.add(key);
                }
            }
            return new Result(new ArrayList<>(expanded), added, true);
        } catch (SQLException e) {
            throw new IllegalStateException("读取外键关系失败：" + e.getMessage(), e);
        }
    }

    /** 纯 BFS 闭包：seed 里每张表向上找父表，直到没有新的父表；结果保持 seed 顺序 + 发现顺序。 */
    static LinkedHashSet<String> closure(List<String> seed, Map<String, Set<String>> parents) {
        Map<String, String> display = new LinkedHashMap<>();
        for (String key : seed) {
            display.putIfAbsent(key.toLowerCase(Locale.ROOT), key);
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String key : display.values()) {
            if (result.add(key)) {
                queue.add(key);
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.poll();
            Set<String> next = parents.get(current.toLowerCase(Locale.ROOT));
            if (next == null) {
                continue;
            }
            for (String parent : next) {
                String lower = parent.toLowerCase(Locale.ROOT);
                String existing = display.get(lower);
                String add = existing != null ? existing : parent;
                display.putIfAbsent(lower, add);
                if (result.add(add)) {
                    if (result.size() > MAX_TABLES) {
                        throw new IllegalArgumentException("自动带入父表后超过 " + MAX_TABLES
                                + " 张，请减少选择或改用整库比对。");
                    }
                    queue.add(add);
                }
            }
        }
        return result;
    }

    private Map<String, Set<String>> loadParentEdges(Connection connection) throws SQLException {
        String sql = """
                SELECT DISTINCT ps.name + '.' + p.name AS child_table,
                                rs.name + '.' + r.name AS parent_table
                FROM sys.foreign_keys f
                JOIN sys.tables p ON p.object_id = f.parent_object_id
                JOIN sys.schemas ps ON ps.schema_id = p.schema_id
                JOIN sys.tables r ON r.object_id = f.referenced_object_id
                JOIN sys.schemas rs ON rs.schema_id = r.schema_id
                """;
        Map<String, Set<String>> parents = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String child = rs.getString("child_table");
                String parent = rs.getString("parent_table");
                if (child == null || parent == null) {
                    continue;
                }
                parents.computeIfAbsent(child.toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(parent);
            }
        }
        return parents;
    }

    private static Set<String> lower(List<String> keys) {
        Set<String> out = new LinkedHashSet<>();
        for (String key : keys) {
            out.add(key.toLowerCase(Locale.ROOT));
        }
        return out;
    }
}
