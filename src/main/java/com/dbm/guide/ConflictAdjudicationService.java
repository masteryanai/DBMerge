package com.dbm.guide;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.dbm.domain.ConflictDecision;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.MergeGuide;
import com.dbm.domain.Profile;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.UniqueKeyConflict;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.store.DataDiffRepository;
import com.dbm.store.ProfileRepository;

/**
 * 唯一键冲突的裁决视图与落库（issue #8）。
 *
 * <p>检测结果（{@code TableDataDiff.conflicts[]}）给出「哪个索引上有多少冲突」和最多 200 个键值样例；
 * 本服务把这些样例与引导上的 {@link ConflictDecision} 对齐，得到：</p>
 * <ul>
 *   <li>每个冲突组（表 + 唯一索引）的样例键值、已裁决/未裁决状态；</li>
 *   <li>整组裁决（{@code keyValue="*"}）与单行裁决的优先级（单行覆盖整组）；</li>
 *   <li>失效裁决（重新比对后已不存在的键值）→ 标 needsReview，不阻塞执行；</li>
 *   <li>仍未裁决的冲突组 → 阻止数据合并与最终导出。</li>
 * </ul>
 */
@Service
public class ConflictAdjudicationService {

    private static final Logger log = LoggerFactory.getLogger(ConflictAdjudicationService.class);

    private final DataDiffRepository dataDiffs;
    private final ProfileRepository profiles;
    private final ConnectionFactory connections;

    public ConflictAdjudicationService(DataDiffRepository dataDiffs,
                                       ProfileRepository profiles,
                                       ConnectionFactory connections) {
        this.dataDiffs = dataDiffs;
        this.profiles = profiles;
        this.connections = connections;
    }

    /** 一个冲突组（表 + 唯一索引）。 */
    private record Group(TableDataDiff table, UniqueKeyConflict conflict) {
    }

    // ------------------------------------------------------------------ 视图

    public Map<String, Object> view(MergeGuide guide) {
        List<Group> groups = groups(guide);
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> currentFingerprints = new LinkedHashSet<>();
        long totalRows = 0;
        long sampledKeys = 0;
        long decidedKeys = 0;
        int undecidedGroups = 0;

        for (Group group : groups) {
            UniqueKeyConflict conflict = group.conflict();
            List<String> keys = conflict.getKeys() == null ? List.of() : conflict.getKeys();
            ConflictDecision batch = findDecision(guide, group, ConflictDecision.KEY_ANY);
            List<Map<String, Object>> entries = new ArrayList<>();
            List<String> undecided = new ArrayList<>();
            for (String key : keys) {
                ConflictDecision decision = findDecision(guide, group, key);
                currentFingerprints.add(fingerprint(group.table().key(), conflict.getIndexName(), key));
                if (decision != null) {
                    decidedKeys++;
                } else if (batch == null) {
                    undecided.add(key);
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("keyValue", key);
                entry.put("mode", decision == null ? null : decision.getMode());
                entry.put("decidedAt", decision == null ? null : decision.getDecidedAt());
                entries.add(entry);
            }
            long remaining = Math.max(0, conflict.getConflictRows() - keys.size());
            if (batch != null) {
                currentFingerprints.add(fingerprint(group.table().key(), conflict.getIndexName(),
                        ConflictDecision.KEY_ANY));
            }
            boolean covered = groupCovered(group.table(), conflict, safeDecisions(guide));
            if (!covered) {
                undecidedGroups++;
            }
            totalRows += conflict.getConflictRows();
            sampledKeys += keys.size();

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("table", group.table().key());
            row.put("indexName", conflict.getIndexName());
            row.put("columns", conflict.getColumns());
            row.put("conflictRows", conflict.getConflictRows());
            row.put("sampledKeys", keys.size());
            row.put("sampleKey", conflict.getSampleKey());
            row.put("keys", entries);
            row.put("batchMode", batch == null ? null : batch.getMode());
            row.put("batchDecidedAt", batch == null ? null : batch.getDecidedAt());
            row.put("undecidedKeys", undecided);
            row.put("remainingUndecidedRows", batch == null ? remaining : 0);
            row.put("decided", covered);
            out.add(row);
        }

        List<Map<String, Object>> stale = new ArrayList<>();
        for (ConflictDecision decision : safeDecisions(guide)) {
            String fp = fingerprint(decision.getTable(), decision.getIndexName(), decision.getKeyValue());
            if (!currentFingerprints.contains(fp)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("table", decision.getTable());
                item.put("indexName", decision.getIndexName());
                item.put("keyValue", decision.getKeyValue());
                item.put("mode", decision.getMode());
                item.put("reason", "本次比对结果里找不到该键值，需复核");
                stale.add(item);
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("groups", out.size());
        summary.put("conflictRows", totalRows);
        summary.put("sampledKeys", sampledKeys);
        summary.put("decidedKeys", decidedKeys);
        summary.put("undecidedGroups", undecidedGroups);
        summary.put("staleDecisions", stale.size());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("guideId", guide.getId());
        result.put("dataDiffId", guide.getDataDiffId());
        result.put("summary", summary);
        result.put("groups", out);
        result.put("staleDecisions", stale);
        result.put("warnings", guide.getWarnings());
        return result;
    }

    /** 未裁决的冲突组标签（{@code table / index}），空表示可以执行合并。 */
    public List<String> undecidedIndexLabels(MergeGuide guide) {
        List<String> labels = new ArrayList<>();
        for (Group group : groups(guide)) {
            if (!groupCovered(group.table(), group.conflict(), safeDecisions(guide))) {
                labels.add(group.table().key() + " / " + group.conflict().getIndexName());
            }
        }
        return labels;
    }

    /**
     * 该冲突组是否已全部裁决：有整组裁决，或样例键值全部裁决且没有超出样例的剩余冲突行。
     */
    static boolean groupCovered(TableDataDiff table, UniqueKeyConflict conflict,
                                List<ConflictDecision> decisions) {
        if (conflict == null || conflict.getConflictRows() <= 0 || table == null) {
            return true;
        }
        List<ConflictDecision> current = decisions == null ? List.of() : decisions;
        boolean batch = current.stream().anyMatch(d -> sameTarget(d, table.key(),
                conflict.getIndexName(), ConflictDecision.KEY_ANY));
        if (batch) {
            return true;
        }
        List<String> keys = conflict.getKeys() == null ? List.of() : conflict.getKeys();
        boolean allKeysDecided = keys.stream().allMatch(key -> current.stream()
                .anyMatch(d -> sameTarget(d, table.key(), conflict.getIndexName(), key)));
        long remaining = Math.max(0, conflict.getConflictRows() - keys.size());
        return allKeysDecided && remaining == 0;
    }

    public boolean hasConflicts(MergeGuide guide) {
        return groups(guide).stream().anyMatch(g -> g.conflict().getConflictRows() > 0);
    }

    // ------------------------------------------------------------------ 裁决

    public void decide(MergeGuide guide, Map<String, Object> body) {
        String table = str(body.get("table"));
        String indexName = str(body.get("indexName"));
        String mode = str(body.get("mode"));
        if (table == null || indexName == null) {
            throw new IllegalArgumentException("缺少 table 或 indexName。");
        }
        if (!ConflictDecision.MODE_UPDATE_BY_UK.equals(mode) && !ConflictDecision.MODE_REMAP_PK.equals(mode)) {
            throw new IllegalArgumentException("mode 只支持 UPDATE_BY_UK 或 REMAP_PK。");
        }
        Group group = groups(guide).stream()
                .filter(g -> g.table().key().equalsIgnoreCase(table)
                        && g.conflict().getIndexName().equalsIgnoreCase(indexName))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("该唯一键冲突不在本次检测结果中：" + table + " / " + indexName));

        if (ConflictDecision.MODE_REMAP_PK.equals(mode)) {
            String reason = pkRemapBlockedReason(guide, table);
            if (reason != null) {
                throw new IllegalArgumentException("该表不能使用「主键重映射」：" + reason);
            }
        }

        boolean batch = bool(body.get("batch"), false);
        List<String> currentKeys = group.conflict().getKeys() == null ? List.of() : group.conflict().getKeys();
        List<String> requested = strList(body.get("keyValues"));
        List<String> targets;
        if (batch) {
            targets = List.of(ConflictDecision.KEY_ANY);
        } else {
            if (requested.isEmpty()) {
                throw new IllegalArgumentException("请选择要裁决的键值，或使用整组裁决。");
            }
            for (String key : requested) {
                if (!currentKeys.contains(key)) {
                    throw new IllegalArgumentException("键值不在本次冲突样例中（可能冲突行超过样例上限），请改用整组裁决："
                            + key);
                }
            }
            targets = requested;
        }

        if (guide.getConflictDecisions() == null) {
            guide.setConflictDecisions(new ArrayList<>());
        }
        List<ConflictDecision> decisions = guide.getConflictDecisions();
        for (String key : targets) {
            decisions.removeIf(d -> sameTarget(d, table, indexName, key));
            decisions.add(ConflictDecision.builder()
                    .table(table)
                    .indexName(indexName)
                    .columns(new ArrayList<>(group.conflict().getColumns() == null
                            ? List.of() : group.conflict().getColumns()))
                    .keyValue(key)
                    .mode(mode)
                    .decidedAt(Instant.now())
                    .build());
        }
        guide.setConflictCheckedAt(Instant.now());
    }

    /** 清空某组/某键的裁决（撤销）。 */
    public int clear(MergeGuide guide, Map<String, Object> body) {
        String table = str(body.get("table"));
        String indexName = str(body.get("indexName"));
        String keyValue = str(body.get("keyValue"));
        if (guide.getConflictDecisions() == null) {
            return 0;
        }
        int before = guide.getConflictDecisions().size();
        guide.getConflictDecisions().removeIf(d -> (table == null || d.getTable().equalsIgnoreCase(table))
                && (indexName == null || d.getIndexName().equalsIgnoreCase(indexName))
                && (keyValue == null || d.getKeyValue().equals(keyValue)));
        return before - guide.getConflictDecisions().size();
    }

    // ------------------------------------------------------------------ 内部

    private List<Group> groups(MergeGuide guide) {
        if (guide == null || guide.getDataDiffId() == null) {
            return List.of();
        }
        DataDiff diff = dataDiffs.find(guide.getDataDiffId()).orElse(null);
        if (diff == null || diff.getTables() == null) {
            return List.of();
        }
        List<Group> groups = new ArrayList<>();
        for (TableDataDiff table : diff.getTables()) {
            if (table == null || table.getConflicts() == null) {
                continue;
            }
            for (UniqueKeyConflict conflict : table.getConflicts()) {
                if (conflict != null && conflict.getConflictRows() > 0) {
                    groups.add(new Group(table, conflict));
                }
            }
        }
        return groups;
    }

    private static List<ConflictDecision> safeDecisions(MergeGuide guide) {
        return guide.getConflictDecisions() == null ? List.of() : guide.getConflictDecisions();
    }

    private static ConflictDecision findDecision(MergeGuide guide, Group group, String keyValue) {
        for (ConflictDecision decision : safeDecisions(guide)) {
            if (sameTarget(decision, group.table().key(), group.conflict().getIndexName(), keyValue)) {
                return decision;
            }
        }
        return null;
    }

    private static boolean sameTarget(ConflictDecision decision, String table, String indexName, String keyValue) {
        return table != null && indexName != null && keyValue != null
                && decision.getTable() != null && decision.getIndexName() != null
                && decision.getKeyValue() != null
                && decision.getTable().equalsIgnoreCase(table)
                && decision.getIndexName().equalsIgnoreCase(indexName)
                && decision.getKeyValue().equals(keyValue);
    }

    static String fingerprint(String table, String indexName, String keyValue) {
        return (table == null ? "" : table.toLowerCase(Locale.ROOT))
                + "|" + (indexName == null ? "" : indexName.toLowerCase(Locale.ROOT))
                + "|" + (keyValue == null ? "" : keyValue);
    }

    /**
     * 「主键重映射」需要删除目标库旧行后重新插入，只有无子表外键引用的表才允许。
     *
     * @return 不允许的原因；{@code null} 表示允许
     */
    private String pkRemapBlockedReason(MergeGuide guide, String table) {
        if (guide.getTargetProfileId() == null) {
            return "引导缺少目标库连接。";
        }
        Profile target = profiles.find(guide.getTargetProfileId()).orElse(null);
        if (target == null) {
            return "目标库连接不存在。";
        }
        if (target.getDbType() != DbType.SQLSERVER) {
            return null;
        }
        String qualified = table;
        try (Connection connection = connections.openReadOnly(target);
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(1) FROM sys.foreign_keys WHERE referenced_object_id = OBJECT_ID(?)")) {
            statement.setString(1, qualified);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    return "该表被 " + rs.getInt(1) + " 个外键引用，重映射前必须先处理子表数据。";
                }
            }
            return null;
        } catch (Exception ex) {
            log.warn("检查主键重映射外键失败（{}）：{}", qualified, ex.toString());
            return "无法确认该表是否被外键引用：" + ex.getMessage();
        }
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }

    private static boolean bool(Object value, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return "true".equalsIgnoreCase(String.valueOf(value)) || "1".equals(String.valueOf(value));
    }

    private static List<String> strList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                String text = str(item);
                if (text != null) {
                    out.add(text);
                }
            }
        } else if (value != null) {
            String text = str(value);
            if (text != null) {
                out.add(text);
            }
        }
        return out;
    }
}
