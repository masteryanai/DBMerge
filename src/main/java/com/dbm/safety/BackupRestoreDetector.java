package com.dbm.safety;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 备份 / 还原语句白名单检测器（默认拒绝）。
 * <p>
 * 物理复制走 SQL Server 原生「BACKUP + RESTORE」，这两类语句既不是常规 DDL 也不是 DML：
 * <ul>
 *   <li>{@code BACKUP DATABASE ... TO DISK = '...' WITH COPY_ONLY} 对源库来说是<b>只读语义</b>
 *       （COPY_ONLY 不打断备份链、不修改数据），因此允许对旧库 / 受保护库执行；</li>
 *   <li>{@code RESTORE ... FROM DISK} 只允许把数据还原到<b>新建的副本库名</b>，
 *       副本名必须先通过 {@code DatabaseGuard.assertCreatableDatabaseName}（受保护库永远不行）。</li>
 * </ul>
 * 这里采用与 {@code SqlWriteDetector} 相同的「默认拒绝」思路：只放行严格匹配的语句形态，
 * 任何多余的语句、分号拼接、动态 SQL 包装都会被拒绝。
 */
public final class BackupRestoreDetector {

    private static final String IDENT = "(?:\\[[^\\]]{1,128}\\]|\"[^\"]{1,128}\"|[A-Za-z_@#][\\w@#$]{0,127})";
    private static final String SIZE_LITERAL = "\\d+\\s*(?:KB|MB|GB|TB|%)";

    private static final Pattern BACKUP = Pattern.compile(
            "(?is)^\\s*BACKUP\\s+DATABASE\\s+" + IDENT + "\\s+TO\\s+DISK\\s*=\\s*N?'(?<file>[^']{1,400})'"
                    + "(?<opts>\\s+WITH\\s+.*)?$");

    private static final Pattern BACKUP_OPTIONS = Pattern.compile(
            "(?is).*\\bCOPY_ONLY\\b.*");

    private static final Pattern RESTORE_FILELIST = Pattern.compile(
            "(?is)^\\s*RESTORE\\s+FILELISTONLY\\s+FROM\\s+DISK\\s*=\\s*N?'(?<file>[^']{1,400})'\\s*(?:WITH\\s+.*)?$");

    private static final Pattern RESTORE_DATABASE = Pattern.compile(
            "(?is)^\\s*RESTORE\\s+DATABASE\\s+" + IDENT + "\\s+FROM\\s+DISK\\s*=\\s*N?'(?<file>[^']{1,400})'"
                    + "\\s+WITH\\s+(?<opts>.+)$");

    private static final Pattern DROP_DATABASE = Pattern.compile(
            "(?is)^\\s*DROP\\s+DATABASE\\s+" + IDENT + "\\s*$");

    private static final Pattern SINGLE_USER = Pattern.compile(
            "(?is)^\\s*ALTER\\s+DATABASE\\s+" + IDENT
                    + "\\s+SET\\s+SINGLE_USER\\s+WITH\\s+ROLLBACK\\s+IMMEDIATE\\s*$");

    private static final Pattern MULTI_USER = Pattern.compile(
            "(?is)^\\s*ALTER\\s+DATABASE\\s+" + IDENT + "\\s+SET\\s+MULTI_USER\\s*$");

    private static final Pattern CREATE_SUBDIR = Pattern.compile(
            "(?is)^\\s*EXEC(?:UTE)?\\s+(?:master\\.dbo\\.)?xp_create_subdir\\s+N?'(?<file>[^']{1,400})'\\s*$");

    /** 备份时必须出现 COPY_ONLY 且不允许出现会破坏文件/备份链的选项。 */
    private static final Pattern FORBIDDEN_BACKUP_OPTIONS = Pattern.compile(
            "(?is)\\b(?:FORMAT|NOINIT\\s*,\\s*SKIP)\\b");

    private static final Pattern FORBIDDEN_RESTORE_VERBS = Pattern.compile(
            "(?is)\\b(?:EXEC(?:UTE)?|INSERT|UPDATE|DELETE|MERGE|DROP\\s+TABLE|CREATE\\s+(?:TABLE|LOGIN|USER)|"
                    + "ALTER\\s+LOGIN|GRANT|DENY|SHUTDOWN|xp_cmdshell)\\b");

    private BackupRestoreDetector() {
    }

    /**
     * 校验 {@code BACKUP DATABASE <expectedDb> TO DISK = '<file>' WITH ..., COPY_ONLY, ...}。
     *
     * @throws SafetyException 语句形态不合法或不是 COPY_ONLY 备份
     */
    public static void assertBackup(String sql, String expectedDatabase) {
        String text = require(sql, "备份语句");
        Matcher matcher = BACKUP.matcher(text);
        if (!matcher.matches()) {
            throw new SafetyException("拒绝执行：备份语句不在白名单内（只允许 BACKUP DATABASE ... TO DISK=... WITH COPY_ONLY）。");
        }
        String target = secondToken(text);
        requireSameDatabase(target, expectedDatabase, "备份");
        String options = matcher.group("opts");
        if (options == null || !BACKUP_OPTIONS.matcher(options).matches()) {
            throw new SafetyException("拒绝执行：物理复制的备份必须带 COPY_ONLY（避免影响正式备份链）。");
        }
        if (FORBIDDEN_BACKUP_OPTIONS.matcher(options).find()) {
            throw new SafetyException("拒绝执行：备份选项里包含 FORMAT / NOINIT,SKIP 等会覆盖备份集的组合。");
        }
        if (FORBIDDEN_RESTORE_VERBS.matcher(text).find()) {
            throw new SafetyException("拒绝执行：备份语句里出现可疑关键字。");
        }
    }

    /** 校验 {@code RESTORE FILELISTONLY FROM DISK = '<file>'}。 */
    public static void assertRestoreFileList(String sql, String expectedFile) {
        String text = require(sql, "备份文件列表语句");
        Matcher matcher = RESTORE_FILELIST.matcher(text);
        if (!matcher.matches()) {
            throw new SafetyException("拒绝执行：只允许 RESTORE FILELISTONLY FROM DISK=... 读取备份文件清单。");
        }
        requireSameFile(matcher.group("file"), expectedFile, "FILELISTONLY");
    }

    /**
     * 校验 {@code RESTORE DATABASE <expectedDb> FROM DISK = '<file>' WITH MOVE ..., REPLACE, RECOVERY}。
     * 必须带 MOVE（把文件落到目标实例的目录）且必须带 RECOVERY（还原后直接可用）。
     */
    public static void assertRestoreDatabase(String sql, String expectedDatabase, String expectedFile) {
        String text = require(sql, "还原语句");
        Matcher matcher = RESTORE_DATABASE.matcher(text);
        if (!matcher.matches()) {
            throw new SafetyException("拒绝执行：还原语句不在白名单内（只允许 RESTORE DATABASE ... FROM DISK=... WITH MOVE ...）。");
        }
        requireSameDatabase(secondToken(text), expectedDatabase, "还原");
        requireSameFile(matcher.group("file"), expectedFile, "还原");
        String options = matcher.group("opts");
        String upper = options.toUpperCase(Locale.ROOT);
        if (!upper.contains("MOVE")) {
            throw new SafetyException("拒绝执行：物理复制还原必须显式 WITH MOVE 指定新库的数据/日志文件路径。");
        }
        if (!upper.contains("RECOVERY")) {
            throw new SafetyException("拒绝执行：物理复制还原必须带 RECOVERY（还原后数据库立即可用）。");
        }
        if (!upper.contains("REPLACE")) {
            throw new SafetyException("拒绝执行：物理复制还原必须带 REPLACE 以覆盖同名的副本库文件。");
        }
        if (FORBIDDEN_RESTORE_VERBS.matcher(text).find()) {
            throw new SafetyException("拒绝执行：还原语句里出现可疑关键字。");
        }
    }

    /** 校验 {@code DROP DATABASE <expectedDb>}（仅在 dropIfExists=true 且副本名合法时调用）。 */
    public static void assertDropDatabase(String sql, String expectedDatabase) {
        String text = require(sql, "删除数据库语句");
        if (!DROP_DATABASE.matcher(text).matches()) {
            throw new SafetyException("拒绝执行：删除数据库语句不在白名单内。");
        }
        requireSameDatabase(secondToken(text), expectedDatabase, "删除数据库");
    }

    /** 校验 {@code ALTER DATABASE <expectedDb> SET SINGLE_USER WITH ROLLBACK IMMEDIATE}。 */
    public static void assertSingleUser(String sql, String expectedDatabase) {
        String text = require(sql, "单用户切换语句");
        if (!SINGLE_USER.matcher(text).matches()) {
            throw new SafetyException("拒绝执行：单用户切换语句不在白名单内。");
        }
        requireSameDatabase(secondToken(text), expectedDatabase, "单用户切换");
    }

    /** 校验 {@code ALTER DATABASE <expectedDb> SET MULTI_USER}。 */
    public static void assertMultiUser(String sql, String expectedDatabase) {
        String text = require(sql, "多用户切换语句");
        if (!MULTI_USER.matcher(text).matches()) {
            throw new SafetyException("拒绝执行：多用户切换语句不在白名单内。");
        }
        requireSameDatabase(secondToken(text), expectedDatabase, "多用户切换");
    }

    /** 校验 {@code EXEC master.dbo.xp_create_subdir N'<dir>'}（只用于确保备份目录存在）。 */
    public static void assertCreateSubdir(String sql, String expectedDir) {
        String text = require(sql, "创建目录语句");
        Matcher matcher = CREATE_SUBDIR.matcher(text);
        if (!matcher.matches()) {
            throw new SafetyException("拒绝执行：只允许 EXEC master.dbo.xp_create_subdir N'...' 创建备份目录。");
        }
        String dir = trimPath(matcher.group("file"));
        String expected = trimPath(expectedDir);
        if (!dir.equalsIgnoreCase(expected)) {
            throw new SafetyException("拒绝执行：创建目录与预期路径不一致。");
        }
    }

    // ------------------------------------------------------------------ utils

    private static String require(String sql, String what) {
        if (sql == null || sql.isBlank()) {
            throw new SafetyException("拒绝执行：空的" + what + "。");
        }
        String text = sql.trim();
        if (text.contains(";")) {
            throw new SafetyException("拒绝执行：" + what + "不允许包含分号（禁止多语句拼接）。");
        }
        return text;
    }

    /** 取出语句中的第二个 token（数据库名）。 */
    private static String secondToken(String sql) {
        String normalized = sql.replaceAll("\\s+", " ").trim();
        String[] parts = normalized.split(" ");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].equalsIgnoreCase("DATABASE")) {
                return unquote(parts.length > i + 1 ? parts[i + 1] : "");
            }
        }
        return "";
    }

    private static String unquote(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() >= 2
                && ((text.startsWith("[") && text.endsWith("]"))
                || (text.startsWith("\"") && text.endsWith("\""))
                || (text.startsWith("'") && text.endsWith("'")))) {
            return text.substring(1, text.length() - 1);
        }
        return text;
    }

    private static void requireSameDatabase(String actual, String expected, String what) {
        String expectedText = unquote(expected);
        if (expectedText == null || expectedText.isBlank() || !actual.equalsIgnoreCase(expectedText)) {
            throw new SafetyException("拒绝执行：" + what + "语句中的数据库名与预期不一致。");
        }
    }

    private static void requireSameFile(String actual, String expected, String what) {
        if (actual == null || expected == null
                || !trimPath(actual).equalsIgnoreCase(trimPath(expected))) {
            throw new SafetyException("拒绝执行：" + what + "语句中的备份文件路径与预期不一致。");
        }
    }

    private static String trimPath(String value) {
        String text = value == null ? "" : value.trim();
        while (text.endsWith("\\")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    /** 供日志/说明使用：判断语句是否是本检测器放行的备份/还原因子。 */
    public static boolean isBackupStyleStatement(String sql) {
        if (sql == null) {
            return false;
        }
        return BACKUP.matcher(sql).matches() || RESTORE_FILELIST.matcher(sql).matches()
                || RESTORE_DATABASE.matcher(sql).matches() || DROP_DATABASE.matcher(sql).matches()
                || SINGLE_USER.matcher(sql).matches() || MULTI_USER.matcher(sql).matches()
                || CREATE_SUBDIR.matcher(sql).matches();
    }
}
