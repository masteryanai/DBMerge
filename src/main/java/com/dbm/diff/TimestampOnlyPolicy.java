package com.dbm.diff;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.dbm.domain.TableDataDiff;

/**
 * 「仅创建时间 / 修改时间不同」的判定规则。
 *
 * <p>数据比对经常出现一类表：数据内容一致，只是 {@code CREATE_DATE} / {@code MOD_DATE}
 * 这类审计时间戳列的值不同。这类差异通常不需要合并，因此提供「默认忽略仅创建/修改时间
 * 不同的表」策略。判定条件：</p>
 *
 * <ul>
 *   <li>没有新增行、没有删除行（否则说明数据本身有增删）；</li>
 *   <li>至少有一行更新，且所有变化列都命中时间戳列规则；</li>
 *   <li>比对没有被截断、没有异常。</li>
 * </ul>
 */
public final class TimestampOnlyPolicy {

    /** 常见时间戳列名（去掉分隔符、转大写后匹配）。 */
    private static final Pattern COMMON_PREFIX = Pattern.compile(
            "^(CREATE|CREATED|CREATION|INSERT|INSERTED|MOD|MODIFIED|MODIFICATION|UPDATE|UPDATED|CHANGE|CHANGED)"
                    + "(DATE|DATETIME|TIME|TIMESTAMP|TS|ON|AT)([A-Z0-9]*)$");

    /** LAST_UPDATE_DATE / LAST_MODIFIED_TIME 这类带前缀的写法。 */
    private static final Pattern LAST_PREFIX = Pattern.compile(
            "^(LAST|SYS|AUDIT|ROW|REC)(UPDATED|MODIFIED|CHANGED|CREATED|INSERTED)"
                    + "(DATE|DATETIME|TIME|TIMESTAMP|TS|ON|AT)([A-Z0-9]*)$");

    /** DATE_CREATED / TIME_MODIFIED 这类后缀写法。 */
    private static final Pattern SUFFIX = Pattern.compile(
            "^(DATE|TIME|DATETIME|TIMESTAMP|TS)(CREATED|MODIFIED|UPDATED|INSERTED|CHANGED)([A-Z0-9]*)$");

    private TimestampOnlyPolicy() {
    }

    /** 列名是否属于「创建/修改时间」类时间戳列。 */
    public static boolean isTimestampColumn(String columnName) {
        if (columnName == null) {
            return false;
        }
        String normalized = normalize(columnName);
        if (normalized.isEmpty()) {
            return false;
        }
        return COMMON_PREFIX.matcher(normalized).matches()
                || LAST_PREFIX.matcher(normalized).matches()
                || SUFFIX.matcher(normalized).matches();
    }

    /** 该表的差异是否仅为时间戳列变化（可被默认忽略）。 */
    public static boolean isOnlyTimestampDiff(TableDataDiff table) {
        if (table == null) {
            return false;
        }
        if (table.getInserted() > 0 || table.getDeleted() > 0 || table.getUpdated() <= 0) {
            return false;
        }
        if (table.isTruncated() || table.getError() != null) {
            return false;
        }
        List<String> columns = table.getUpdatedColumns();
        if (columns == null || columns.isEmpty()) {
            return false;
        }
        for (String column : columns) {
            if (!isTimestampColumn(column)) {
                return false;
            }
        }
        return true;
    }

    private static String normalize(String columnName) {
        String upper = columnName.toUpperCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder(upper.length());
        for (int i = 0; i < upper.length(); i++) {
            char ch = upper.charAt(i);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                builder.append(ch);
            }
        }
        return builder.toString();
    }
}
