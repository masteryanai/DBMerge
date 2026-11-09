package com.dbm.diff;

import com.dbm.domain.DataDiff;
import com.dbm.domain.TableDataDiff;

import java.util.List;

/**
 * 旧版比对结果拦截。
 *
 * <p>历史版本按主键逐行比对，旧结果的 JSON 里没有 {@code matchMode}；这类结果无法区分
 * “IDENTITY 主键重排”与真实增删改，继续执行会改写目标库的主键。这里统一拒绝，
 * 要求重新比对，而不是静默按主键兼容。</p>
 */
public final class DataDiffLegacyGuard {

    /** 旧版结果统一提示文案。 */
    public static final String MESSAGE = "该比对结果由旧版按主键生成，请重新比对后再执行";

    private DataDiffLegacyGuard() {
    }

    /** 校验整份比对结果由当前版本生成；旧版结果直接拒绝。 */
    public static void requireCurrent(DataDiff diff) {
        if (diff == null) {
            throw new IllegalArgumentException("数据差异不能为空，请先执行数据比对");
        }
        if (diff.getMatchMode() == null) {
            throw new IllegalArgumentException(MESSAGE);
        }
        List<TableDataDiff> tables = diff.getTables();
        if (tables == null) {
            return;
        }
        for (TableDataDiff table : tables) {
            if (table == null) {
                continue;
            }
            // error/view 等没有参与行比对的结果表允许 matchMode 为空
            if (table.getMatchMode() == null && table.hasDiff()) {
                throw new IllegalArgumentException(MESSAGE);
            }
        }
    }
}
