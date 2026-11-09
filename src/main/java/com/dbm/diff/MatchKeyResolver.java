package com.dbm.diff;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.TableDef;
import com.dbm.metadata.KeyResolver;

/**
 * 选择数据比对的「行身份」：有合格业务唯一索引时按业务唯一键配对，否则回退主键。
 *
 * <p>业务唯一索引必须同时满足：</p>
 * <ul>
 *   <li>{@code unique == true} 且不是主键索引；</li>
 *   <li>列集合非空，不含 INCLUDE 列 / 前缀索引列；</li>
 *   <li>不包含基准表或目标表的任何主键列（含 IDENTITY 列）；</li>
 *   <li>所有列在基准表与目标表中都存在且都是 {@code NOT NULL}；</li>
 *   <li>不是 filtered 索引（{@code filter} 为空）。</li>
 * </ul>
 *
 * <p>多个候选时按「列数最少 → 索引名/列名字典序 → 第一个」选择。没有合格候选时回退
 * 目标表主键；连主键都没有时返回空列（调用方退化为全行哈希）。</p>
 *
 * <p>这是纯函数式解析器，不访问数据库，便于单元测试。</p>
 */
public final class MatchKeyResolver {

    public static final String MODE_BUSINESS_KEY = "BUSINESS_KEY";
    public static final String MODE_PRIMARY_KEY = "PRIMARY_KEY";

    private MatchKeyResolver() {
    }

    /** 解析结果；{@code matchIndexName} 只在业务键模式下非空。 */
    public record MatchKey(String matchMode, String matchIndexName, List<String> matchColumns) {

        public MatchKey {
            matchColumns = matchColumns == null ? List.of() : List.copyOf(matchColumns);
        }

        public boolean businessKey() {
            return MODE_BUSINESS_KEY.equals(matchMode);
        }
    }

    /**
     * @param baseline 基准库（期望状态，旧库）表定义
     * @param target   目标库（待升级，新库）表定义
     */
    public static MatchKey resolve(TableDef baseline, TableDef target) {
        List<String> primaryKeyColumns = primaryKeyColumns(baseline, target);
        MatchKey businessKey = bestBusinessKey(baseline, target, primaryKeyColumns);
        if (businessKey != null) {
            return businessKey;
        }
        return new MatchKey(MODE_PRIMARY_KEY, null, primaryKeyColumns);
    }

    /**
     * 基准表与目标表主键列的并集（保留目标表顺序），用于排除“含主键列”的唯一索引。
     */
    public static List<String> primaryKeyColumns(TableDef baseline, TableDef target) {
        Set<String> seen = new HashSet<>();
        List<String> result = new ArrayList<>();
        appendPrimaryKey(target, seen, result);
        appendPrimaryKey(baseline, seen, result);
        return result;
    }

    private static void appendPrimaryKey(TableDef table, Set<String> seen, List<String> result) {
        for (String column : KeyResolver.primaryKeyColumns(table)) {
            if (column == null || column.isBlank()) {
                continue;
            }
            if (seen.add(column.toUpperCase(Locale.ROOT))) {
                result.add(column);
            }
        }
    }

    private static MatchKey bestBusinessKey(TableDef baseline, TableDef target, List<String> primaryKeyColumns) {
        if (target == null || target.getIndexes() == null || baseline == null) {
            return null;
        }
        List<Candidate> candidates = new ArrayList<>();
        int ordinal = 0;
        for (IndexDef index : target.getIndexes()) {
            ordinal++;
            Candidate candidate = candidate(index, ordinal, baseline, target, primaryKeyColumns);
            if (candidate != null) {
                candidates.add(candidate);
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        candidates.sort((left, right) -> {
            int compare = Integer.compare(left.columns.size(), right.columns.size());
            if (compare != 0) {
                return compare;
            }
            compare = left.name.compareToIgnoreCase(right.name);
            if (compare != 0) {
                return compare;
            }
            compare = left.name.compareTo(right.name);
            if (compare != 0) {
                return compare;
            }
            return Integer.compare(left.ordinal, right.ordinal);
        });
        Candidate best = candidates.get(0);
        return new MatchKey(MODE_BUSINESS_KEY, best.name, best.columns);
    }

    private static Candidate candidate(IndexDef index, int ordinal, TableDef baseline, TableDef target,
                                       List<String> primaryKeyColumns) {
        if (index == null || !index.isUnique() || index.isPrimary()) {
            return null;
        }
        if (index.getFilter() != null && !index.getFilter().isBlank()) {
            // filtered 唯一索引只覆盖部分行，不能作为全表行身份
            return null;
        }
        if (index.getColumns() == null || index.getColumns().isEmpty()) {
            return null;
        }
        String name = index.getName() == null || index.getName().isBlank()
                ? "UNIQUE" + ordinal : index.getName();
        List<String> columns = new ArrayList<>(index.getColumns().size());
        Set<String> seen = new HashSet<>();
        for (IndexColumn indexColumn : index.getColumns()) {
            if (indexColumn == null || indexColumn.getName() == null || indexColumn.getName().isBlank()) {
                return null;
            }
            if (indexColumn.isIncluded() || indexColumn.getPrefixLength() != null) {
                return null;
            }
            String key = indexColumn.getName().toUpperCase(Locale.ROOT);
            if (containsIgnoreCase(primaryKeyColumns, indexColumn.getName())) {
                return null;
            }
            ColumnDef baselineColumn = baseline.column(indexColumn.getName());
            ColumnDef targetColumn = target.column(indexColumn.getName());
            if (baselineColumn == null || targetColumn == null) {
                return null;
            }
            if (baselineColumn.isNullable() || targetColumn.isNullable()) {
                return null;
            }
            if (!seen.add(key)) {
                // 同一索引里重复列没有意义，视为不合格
                return null;
            }
            // 使用目标表的真实列名（两侧大小写可能不同）
            columns.add(targetColumn.getName());
        }
        return new Candidate(name, columns, ordinal);
    }

    private static boolean containsIgnoreCase(List<String> values, String target) {
        for (String value : values) {
            if (value != null && value.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private record Candidate(String name, List<String> columns, int ordinal) {
    }
}
