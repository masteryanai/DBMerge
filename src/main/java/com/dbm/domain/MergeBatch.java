package com.dbm.domain;

import java.time.Instant;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一次「合并脚本批次」：把多次成功的合并演练（按时间顺序）串成一份完整脚本，
 * 落盘保存以便审计追溯和再次下载。
 *
 * <p>与单次演练导出的区别：批次记录会保留「由哪几次演练合成、什么时候合成、
 * 一共多少段落/语句」，可在历史记录里再次下载或删除。</p>
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class MergeBatch {

    private String id;
    private String title;

    private Instant createdAt;

    /** 参与合并导出的演练记录 id（按执行时间升序）。 */
    private List<String> runIds;

    /** 段落数 = 参与合并的演练记录条数。 */
    private int segmentCount;
    /** 脚本语句数（已按语句级归一化去重）。 */
    private int statementCount;
    /** 脚本文本行数。 */
    private int lineCount;
    /** 脚本文本字符数。 */
    private int charCount;

    /** 基准库展示名（来自各段演练，须一致）。 */
    private String baselineLabel;
    /** 演练目标库展示名（须一致）。 */
    private String targetLabel;
    /** 正式执行目标展示名（取目标副本绑定的正式旧库）。 */
    private String formalTargetLabel;

    /** 保存的脚本文件名。 */
    private String fileName;
}
