package com.dbm.domain;

import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Data difference for one table.
 *
 * <p>Row level detail is not held in memory for large tables: the engine writes
 * every {@link RowDiff} to an append-only file and keeps only a preview here.
 * The web layer pages the file through {@code DataDiffService}.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TableDataDiff {

    private String schema;
    private String name;
    private String tableType;
    /** Columns used as the join key. */
    @Builder.Default
    private List<String> keyColumns = new ArrayList<>();
    /** PRIMARY_KEY / UNIQUE_INDEX / ALL_COLUMNS. */
    private String keySource;
    private boolean hasKey;

    /**
     * 行身份模式：{@code BUSINESS_KEY}（按合格业务唯一索引配对）或 {@code PRIMARY_KEY}。
     * <p>{@code null} 表示旧版按单一主键生成的比对结果（legacy），执行入口必须拒绝。</p>
     */
    private String matchMode;
    /** 选中作为行身份的唯一索引名；{@code PRIMARY_KEY} 模式为 {@code null}。 */
    private String matchIndexName;
    /**
     * 实际参与配对/排序的键列（业务唯一键或主键），可能为空（无键表退化为哈希）。
     */
    @Builder.Default
    private List<String> matchColumns = new ArrayList<>();
    /**
     * 目标表主键列名，用于生成 UPDATE/DELETE 的 {@code targetKey} 以及 INSERT 时排除
     * IDENTITY 主键列。可能为空（目标表没有主键）。
     */
    @Builder.Default
    private List<String> primaryKeyColumns = new ArrayList<>();
    /**
     * 目标表主键是否为 IDENTITY（自增）主键：主键列非空且全部为 identity 列时为 true。
     * <p>为 true 时 INSERT 不能写入主键列，主键由目标库生成。</p>
     */
    private boolean identityPk;

    private long oldRowCount;
    private long newRowCount;

    private long inserted;
    private long updated;
    private long deleted;
    private long unchanged;

    private long durationMs;
    private boolean truncated;
    /** Non fatal problem, e.g. unsupported column type. */
    private String error;
    /** Preview rows (first N differences), also persisted separately. */
    @Builder.Default
    private List<RowDiff> previewRows = new ArrayList<>();
    private boolean selected = true;
    /**
     * 操作人员在数据比对页勾选「忽略该表」后置为 true。
     * <p>忽略状态随比对结果一起持久化；导出脚本、同步到待升级库、合并向导都会跳过这些表，
     * 统计里仍保留原始行数并单独显示忽略数量。</p>
     */
    private boolean ignored;

    /**
     * UPDATE 行里实际发生变化的列名（去重，按发现顺序），用于判断差异是否只是时间戳。
     * <p>只记录发生变化的列；新增/删除行不会写入这里。</p>
     */
    @Builder.Default
    private List<String> updatedColumns = new ArrayList<>();

    /**
     * 该表的差异全部只是「创建时间 / 修改时间」类列的值变化：
     * 没有新增/删除行、没有截断、没有异常，且变化列都命中时间戳规则。
     * <p>用于「默认忽略仅创建/修改时间不同的表」策略，这类表通常不需要合并数据。</p>
     */
    private boolean timestampOnly;

    /**
     * 唯一键冲突：判为「待插入」的行里，唯一键值在目标库已存在的行数（v1 只覆盖插入行）。
     */
    private long conflictRows;

    /**
     * 每个唯一索引一组冲突聚合，没有冲突时为空列表。
     */
    @Builder.Default
    private List<UniqueKeyConflict> conflicts = new ArrayList<>();

    public String key() {
        return schema + "." + name;
    }

    public String displayName() {
        return key();
    }

    public long totalDiffs() {
        return inserted + updated + deleted;
    }

    public boolean hasDiff() {
        return totalDiffs() > 0;
    }
}
