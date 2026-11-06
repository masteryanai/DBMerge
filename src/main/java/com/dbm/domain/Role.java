package com.dbm.domain;

/**
 * 连接配置在本次升级作业中的「用途类型」。
 *
 * <p>三种业务类型 + 一种自由用途：</p>
 * <ul>
 *   <li>{@link #OLD} 正式旧库（升级目标）：工具内永远只读，禁止直接合并。</li>
 *   <li>{@link #NEW} 升级后新库（增量基准）：结构与数据比对的基准（期望状态），只读参考。</li>
 *   <li>{@link #REPLICA} 旧库副本（验证用）：由「备份还原副本」产生，绑定正式旧库，允许在界面直接合并演练。</li>
 *   <li>{@link #OTHER} 其他连接：不参与合并的自由连接。</li>
 * </ul>
 */
public enum Role {

    /** 正式旧库（升级目标）：只读，不允许写入，也不允许直接合并。 */
    OLD("正式旧库（升级目标）", "正式旧库", "旧"),
    /** 升级后的新库：比对基准（期望状态）。 */
    NEW("升级后新库（增量基准）", "升级后新库", "新"),
    /** 备份还原出来的旧库副本：可以在界面上直接执行合并演练。 */
    REPLICA("旧库副本（验证用）", "旧库副本", "副本"),
    /** 其他自由连接。 */
    OTHER("其他连接", "其他连接", "其它");

    private final String displayName;
    private final String shortLabel;
    private final String tag;

    Role(String displayName, String shortLabel, String tag) {
        this.displayName = displayName;
        this.shortLabel = shortLabel;
        this.tag = tag;
    }

    public String getDisplayName() {
        return displayName;
    }

    /** 徽标短文案：正式旧库 / 升级后新库 / 旧库副本 / 其他连接。 */
    public String getShortLabel() {
        return shortLabel;
    }

    /** 单字前缀，用于「[旧] scc」这类标签。 */
    public String getTag() {
        return tag;
    }

    /** 正式旧库：永远只读（不能作为任何写操作目标）。 */
    public boolean isSource() {
        return this == OLD;
    }

    /** 是否允许作为「合并演练」的写入目标：只有旧库副本可以。 */
    public boolean isMergeTarget() {
        return this == REPLICA;
    }
}
