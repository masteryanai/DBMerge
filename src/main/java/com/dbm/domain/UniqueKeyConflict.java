package com.dbm.domain;

import java.util.ArrayList;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 唯一键冲突聚合：某张表的一条唯一索引上，有多少「待插入」行的唯一键值在目标库中已经存在。
 *
 * <p>这里只保存聚合信息和样例键值，行级明细在需要时按 {@code table + index + 键值} 回查，
 * 避免把几十万行冲突全部写进 diff JSON。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UniqueKeyConflict {

    /** 唯一索引名，例如 UC_M_CONNECTION_LU_TYPE。 */
    private String indexName;

    /**
     * SQL Server 筛选索引的过滤条件（{@code sys.indexes.filter_definition}），为空表示普通唯一索引。
     * 检测、脚本生成与执行都必须把它带进 WHERE，否则会误判/误伤同表其它行。
     */
    private String filter;

    /** 索引列（按索引定义顺序）。 */
    @Builder.Default
    private List<String> columns = new ArrayList<>();

    /** 该索引上的冲突行数。 */
    private long conflictRows;

    /** 一条冲突行样例（唯一键值拼接），便于界面展示。 */
    private String sampleKey;

    /**
     * 冲突键值样例列表（最多 200 条），供合并引导逐行裁决。
     * 当 {@code conflictRows > keys.size()} 时表示还有未展开的冲突行，整组裁决需按索引批量处理。
     */
    @Builder.Default
    private List<String> keys = new ArrayList<>();
}
