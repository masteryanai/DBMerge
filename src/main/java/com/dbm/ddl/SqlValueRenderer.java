package com.dbm.ddl;

import java.util.Locale;
import java.util.regex.Pattern;

import com.dbm.domain.DbType;
import com.dbm.jdbc.DbDialect;

/**
 * 数据脚本/同步时的值字面量渲染工具。
 *
 * <p>差异结果中的值都是 {@code JdbcUtil.readValue} 归一化后的字符串，生成脚本时
 * 必须再转换回目标方言可接受的字面量，重点处理：</p>
 * <ul>
 *   <li>NULL 输出 {@code NULL}；</li>
 *   <li>二进制值 {@code 0xHEX}：SQLServer/MySQL 原样、PostgreSQL 用
 *       {@code decode('HEX','hex')}、Oracle 用 {@code HEXTORAW('HEX')}；</li>
 *   <li>被截断的二进制值（以 {@code ...} 结尾）不能用于生成脚本，调用方必须跳过该行；</li>
 *   <li>ISO 日期时间：SQLServer/MySQL 用空格分隔，Oracle 用
 *       {@code TO_DATE/TO_TIMESTAMP/TO_TIMESTAMP_TZ} 显式转换；</li>
 *   <li>SQLServer 的非 ASCII 文本加 {@code N} 前缀，避免在非 UTF-8 排序规则下乱码；</li>
 *   <li>其余字符串统一走 {@link DbDialect#literal(DbType, String)} 转义（单引号等）。</li>
 * </ul>
 */
public final class SqlValueRenderer {

    /** 0x 开头的合法十六进制串（不含截断标记）。 */
    private static final Pattern HEX = Pattern.compile("0x(?:[0-9A-Fa-f]{2})+");

    /** 带时区的 ISO 日期时间，例如 2024-01-02T03:04:05.123+08:00。 */
    private static final Pattern DATETIME_TZ = Pattern
            .compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})");

    /** 不带时区的 ISO 日期时间，例如 2024-01-02T03:04:05.123。 */
    private static final Pattern DATETIME = Pattern
            .compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?");

    private SqlValueRenderer() {
    }

    /**
     * 判断字符串是否是二进制值（0x 开头的合法十六进制串，或被截断的 0x 串）。
     */
    public static boolean isBinary(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return trimmed.startsWith("0x") && (HEX.matcher(trimmed).matches() || isTruncatedBinary(trimmed));
    }

    /**
     * 判断二进制值是否被截断（{@code JdbcUtil.readValue} 超过 64 字节时会追加 "..."）。
     * 被截断的值不能安全写回目标库。
     */
    public static boolean isTruncatedBinary(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return trimmed.startsWith("0x") && trimmed.endsWith("...");
    }

    /** 把 0xHEX 形式的二进制值解析为字节数组（调用前必须确认未被截断）。 */
    public static byte[] binaryBytes(String value) {
        String hex = value.trim().substring(2);
        if (hex.length() % 2 != 0 || !hex.matches("[0-9A-Fa-f]*")) {
            throw new IllegalArgumentException("非法的二进制字面量：" + abbreviate(value));
        }
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    /**
     * 把差异值渲染为目标方言的 SQL 字面量。
     *
     * @param dbType 目标数据库类型
     * @param value  归一化后的字符串值，null 表示 SQL NULL
     */
    public static String render(DbType dbType, String value) {
        if (value == null) {
            return "NULL";
        }
        if (dbType == null) {
            throw new IllegalArgumentException("渲染 SQL 字面量时数据库类型不能为空");
        }
        if (isBinary(value)) {
            if (isTruncatedBinary(value)) {
                throw new IllegalArgumentException("二进制值已被截断，无法渲染为 SQL 字面量");
            }
            String hex = value.trim().substring(2).toUpperCase(Locale.ROOT);
            return switch (dbType) {
                case SQLSERVER -> "0x" + hex;
                case MYSQL -> "0x" + hex;
                case POSTGRESQL -> "decode('" + hex + "', 'hex')";
                case ORACLE -> "HEXTORAW('" + hex + "')";
            };
        }
        String text = value;
        if (DATETIME_TZ.matcher(text).matches()) {
            return dateTimeLiteral(dbType, text, true);
        }
        if (DATETIME.matcher(text).matches()) {
            return dateTimeLiteral(dbType, text, false);
        }
        if (dbType == DbType.SQLSERVER && !isAsciiOnly(text)) {
            return "N" + DbDialect.literal(dbType, text);
        }
        return DbDialect.literal(dbType, text);
    }

    private static String dateTimeLiteral(DbType dbType, String text, boolean withZone) {
        String normalised = text.replace('T', ' ');
        return switch (dbType) {
            case SQLSERVER, MYSQL -> DbDialect.literal(dbType, normalised);
            case POSTGRESQL -> DbDialect.literal(dbType, text);
            case ORACLE -> {
                if (withZone) {
                    yield "TO_TIMESTAMP_TZ(" + DbDialect.literal(dbType, normalised)
                            + ", 'YYYY-MM-DD HH24:MI:SS.FF6 TZH:TZM')";
                }
                boolean fraction = normalised.indexOf('.') >= 0;
                if (fraction) {
                    yield "TO_TIMESTAMP(" + DbDialect.literal(dbType, normalised)
                            + ", 'YYYY-MM-DD HH24:MI:SS.FF6')";
                }
                yield "TO_DATE(" + DbDialect.literal(dbType, normalised) + ", 'YYYY-MM-DD HH24:MI:SS')";
            }
        };
    }

    private static boolean isAsciiOnly(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 127) {
                return false;
            }
        }
        return true;
    }

    private static String abbreviate(String value) {
        if (value == null) {
            return "null";
        }
        return value.length() <= 32 ? value : value.substring(0, 32) + "...";
    }
}
