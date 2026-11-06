package com.dbm.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 唯一键冲突的人工裁决记录，挂在一次「合并引导」上，跨重新比对保留。
 *
 * <p>指纹 = {@code 表 + 唯一索引 + 键值}；{@code keyValue = "*"} 表示整组（该索引下全部冲突行）批量裁决，
 * 单行裁决优先于整组裁决。模式：</p>
 * <ul>
 *   <li>{@code UPDATE_BY_UK} —— 目标库已有同唯一键的行：改为按唯一键增量更新该行（保留目标主键）；</li>
 *   <li>{@code REMAP_PK} —— 删除目标库该唯一键的旧行后按基准行插入（主键重映射，仅无子表外键的表允许）。</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConflictDecision {

    public static final String MODE_UPDATE_BY_UK = "UPDATE_BY_UK";
    public static final String MODE_REMAP_PK = "REMAP_PK";
    /** 整组（整个唯一索引）批量裁决。 */
    public static final String KEY_ANY = "*";

    /** dbo.TABLE_NAME */
    private String table;

    /** 唯一索引名。 */
    private String indexName;

    /** 索引列，供脚本生成使用。 */
    @Builder.Default
    private List<String> columns = new ArrayList<>();

    /** 唯一键值（与检测结果 {@code sampleKey} 同格式）；{@code "*"} 表示整组。 */
    private String keyValue;

    /** UPDATE_BY_UK / REMAP_PK。 */
    private String mode;

    private Instant decidedAt;

    public boolean batch() {
        return KEY_ANY.equals(keyValue);
    }
}
