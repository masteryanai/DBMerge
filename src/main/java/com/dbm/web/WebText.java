package com.dbm.web;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 页面展示用的小工具：统一时间、耗时、体积的中文格式。
 *
 * <p>模板里不做复杂的日期运算，所有给用户看的文本都先在这里格式化好，
 * 这样 Thymeleaf 页面和 AJAX JSON 能拿到完全一致的展示文本。</p>
 */
public final class WebText {

    private static final ZoneId ZONE = ZoneId.systemDefault();
    private static final DateTimeFormatter DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZONE);
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZONE);
    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZONE);
    private static final DateTimeFormatter SHORT_TIME =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZONE);

    private WebText() {
    }

    public static String time(Instant instant) {
        return instant == null ? "—" : DATE_TIME.format(instant);
    }

    public static String date(Instant instant) {
        return instant == null ? "—" : DATE.format(instant);
    }

    public static String clock(Instant instant) {
        return instant == null ? "—" : CLOCK.format(instant);
    }

    public static String shortTime(Instant instant) {
        return instant == null ? "—" : SHORT_TIME.format(instant);
    }

    /** 把毫秒数格式化成「x 毫秒 / x.x 秒 / x 分 y 秒」。 */
    public static String duration(Long millis) {
        if (millis == null) {
            return "—";
        }
        long ms = millis;
        if (ms < 1000) {
            return ms + " 毫秒";
        }
        if (ms < 60_000) {
            return String.format("%.1f 秒", ms / 1000.0);
        }
        long minutes = ms / 60_000;
        long seconds = Math.round((ms % 60_000) / 1000.0);
        return minutes + " 分 " + seconds + " 秒";
    }

    public static String bytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int index = -1;
        while (value >= 1024 && index < units.length - 1) {
            value /= 1024;
            index++;
        }
        return (value >= 100 ? String.format("%.0f", value) : String.format("%.1f", value))
                + " " + units[index];
    }

    /** 空值展示为破折号，避免页面上出现 null。 */
    public static String none(String text) {
        return text == null || text.isBlank() ? "—" : text;
    }
}
