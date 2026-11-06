package com.dbm.jdbc;

import java.sql.*;
import java.util.*;

import org.slf4j.Logger;

import lombok.extern.slf4j.Slf4j;

/** Small JDBC helpers shared by every engine. */
@Slf4j
public final class JdbcUtil {

    private JdbcUtil() {
    }

    public static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // nothing useful to do
            }
        }
    }

    public static void closeQuietly(AutoCloseable... items) {
        if (items != null) {
            for (AutoCloseable c : items) {
                closeQuietly(c);
            }
        }
    }

    /** Executes a query and returns the first column of the first row, or null. */
    public static String queryString(Connection conn, String sql, Object... params) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            log.debug("查询失败，返回 null: {} -> {}", sql, e.getMessage());
            return null;
        }
    }

    public static long queryLong(Connection conn, String sql, long defaultValue, Object... params) {
        String s = queryString(conn, sql, params);
        if (s == null || s.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public static List<String> queryStrings(Connection conn, String sql, Object... params)
            throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    public static void bind(PreparedStatement ps, Object... params) throws SQLException {
        if (params == null) {
            return;
        }
        for (int i = 0; i < params.length; i++) {
            ps.setObject(i + 1, params[i]);
        }
    }

    /**
     * Reads a column as a display string, normalising timestamps and binary data
     * so values can be compared across two databases textually.
     */
    public static String readValue(ResultSet rs, int index) {
        try {
            Object o = rs.getObject(index);
            if (o == null) {
                return null;
            }
            if (o instanceof byte[] bytes) {
                return "0x" + hex(bytes, 64);
            }
            if (o instanceof java.sql.Timestamp ts) {
                return formatDateTime(ts.toLocalDateTime());
            }
            if (o instanceof java.sql.Date d) {
                return d.toLocalDate().toString();
            }
            if (o instanceof java.sql.Time t) {
                return formatTime(t.toLocalTime());
            }
            if (o instanceof java.time.LocalDateTime dt) {
                return formatDateTime(dt);
            }
            if (o instanceof java.time.LocalTime lt) {
                return formatTime(lt);
            }
            if (o instanceof java.time.LocalDate ld) {
                return ld.toString();
            }
            if (o instanceof java.time.OffsetDateTime odt) {
                return odt.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSXXX"));
            }
            if (o instanceof java.time.temporal.TemporalAccessor) {
                return o.toString();
            }
            if (o instanceof java.math.BigDecimal bd) {
                return bd.stripTrailingZeros().toPlainString();
            }
            if (o instanceof Double d) {
                return trimDouble(d);
            }
            if (o instanceof Float f) {
                return trimDouble(f.doubleValue());
            }
            return String.valueOf(o);
        } catch (SQLException e) {
            return "<error:" + e.getMessage() + ">";
        }
    }

    private static String trimDouble(double d) {
        if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
            return String.valueOf((long) d);
        }
        return String.valueOf(d);
    }

    /**
     * 把时间戳归一化成「既便于人读、又能被各方言安全解析」的文本：始终带秒，小数秒最多 7 位并去掉结尾 0。
     * <p>这样导出的 SQL 字面量和数据同步时 {@code setString} 的隐式转换都不会因为缺少秒或使用 {@code T}
     * 分隔符而失败（SQL Server 对 {@code yyyy-MM-ddTHH:mm} 这类缺秒的 ISO 串会直接报转换错误）。</p>
     */
    private static String formatDateTime(java.time.LocalDateTime dt) {
        StringBuilder sb = new StringBuilder(26);
        sb.append(dt.toLocalDate()).append(' ');
        appendClock(sb, dt.getHour(), dt.getMinute(), dt.getSecond(), dt.getNano());
        return sb.toString();
    }

    /** 时间类型（无日期部分）：HH:mm:ss[.ffffff]；小数秒最多 6 位并去掉结尾 0。 */
    private static String formatTime(java.time.LocalTime lt) {
        StringBuilder sb = new StringBuilder(16);
        appendClock(sb, lt.getHour(), lt.getMinute(), lt.getSecond(), lt.getNano());
        return sb.toString();
    }

    private static void appendClock(StringBuilder sb, int hour, int minute, int second, int nano) {
        sb.append(two(hour)).append(':').append(two(minute)).append(':').append(two(second));
        if (nano == 0) {
            return;
        }
        String frac = String.format("%09d", nano).substring(0, 7);
        int end = frac.length();
        while (end > 1 && frac.charAt(end - 1) == '0') {
            end--;
        }
        sb.append('.').append(frac, 0, end);
    }

    private static String two(int value) {
        return value < 10 ? "0" + value : String.valueOf(value);
    }

    public static String hex(byte[] bytes, int max) {
        StringBuilder b = new StringBuilder(bytes.length * 2);
        int n = Math.min(bytes.length, max);
        for (int i = 0; i < n; i++) {
            b.append(String.format("%02X", bytes[i]));
        }
        if (bytes.length > max) {
            b.append("...");
        }
        return b.toString();
    }

    /** Current database / catalog name as reported by the driver. */
    public static String currentDatabase(Connection conn) {
        try {
            String c = conn.getCatalog();
            if (c != null && !c.isBlank()) {
                return c;
            }
        } catch (SQLException ignored) {
            // fall through
        }
        try {
            String s = conn.getSchema();
            return s == null ? null : s;
        } catch (SQLException e) {
            return null;
        }
    }

    /** Executes a statement, returning the affected row count. */
    public static int execute(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    public static Logger logger() {
        return log;
    }
}
