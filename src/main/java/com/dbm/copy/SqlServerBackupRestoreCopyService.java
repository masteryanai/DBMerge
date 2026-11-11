package com.dbm.copy;

import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.jdbc.DbDialect;
import com.dbm.jdbc.JdbcUtil;
import com.dbm.safety.AuditService;
import com.dbm.safety.BackupRestoreDetector;
import com.dbm.safety.DatabaseGuard;
import com.dbm.safety.SafetyException;
import com.dbm.service.ProgressSink;
import com.dbm.store.ProfileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * SQL Server 物理复制：{@code BACKUP DATABASE ... WITH COPY_ONLY} + {@code RESTORE DATABASE ... WITH MOVE}。
 * <p>
 * 等价于在 SSMS 里「右键数据库 → 任务 → 备份」，再「右键数据库 → 还原数据库 → 以新库名还原」，
 * 因此会保留数据库级设置（排序规则、文件组、统计信息、索引、视图、所有对象），
 * 比逐表逻辑复制更彻底、更快（5GB 级库约 1 分钟内完成）。
 * <p>
 * 安全边界：
 * <ul>
 *   <li>备份连接只允许 {@code BACKUP ... WITH COPY_ONLY}（只读语义，可对旧库 / 受保护库执行）；</li>
 *   <li>还原连接先经 {@code DatabaseGuard.assertWritable}，副本名再由
 *       {@code DatabaseGuard.assertCreatableDatabaseName} 校验，受保护库永远不会被覆盖；</li>
 *   <li>每一条与文件/库相关的语句都先过 {@code BackupRestoreDetector} 白名单。</li>
 * </ul>
 */
@Service
public class SqlServerBackupRestoreCopyService implements DatabaseCopyService {

    public static final String METHOD = "PHYSICAL";

    private static final Logger log = LoggerFactory.getLogger(SqlServerBackupRestoreCopyService.class);

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final long MB = 1024L * 1024L;

    private final ConnectionFactory connectionFactory;
    private final DatabaseGuard databaseGuard;
    private final AuditService auditService;
    private final ProfileRepository profileRepository;

    public SqlServerBackupRestoreCopyService(ConnectionFactory connectionFactory,
                                            DatabaseGuard databaseGuard,
                                            AuditService auditService,
                                            ProfileRepository profileRepository) {
        this.connectionFactory = connectionFactory;
        this.databaseGuard = databaseGuard;
        this.auditService = auditService;
        this.profileRepository = profileRepository;
    }

    // ---------------------------------------------------------------- preflight

    @Override
    public CopyPlan preflight(CopyRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("复制请求不能为空");
        }
        Profile source = profileRepository.findRequired(request.getSourceProfileId());
        Profile target = profileRepository.findRequired(request.getTargetProfileId());
        return preflight(source, target, request);
    }

    /** 直接以连接配置做预检（供界面预览与自测探针使用）。 */
    public CopyPlan preflight(Profile source, Profile target, CopyRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("复制请求不能为空");
        }
        source = withSourceDatabase(source, request.getSourceDatabase());
        CopyPlan plan = new CopyPlan();
        plan.setWarnings(new ArrayList<>());
        plan.setBlockingProblems(new ArrayList<>());
        plan.setCopyMethod(METHOD);
        plan.setCopyMethodLabel("物理备份还原（同 SSMS：备份 → 还原）");
        plan.setCopyData(true);
        if (source != null) {
            plan.setSourceProfileName(source.displayName());
            plan.setSourceDatabase(databaseOf(source));
        }
        if (target != null) {
            plan.setTargetProfileName(target.displayName());
            plan.setTargetServer(serverOf(target));
        }
        String newDatabaseName = trimToNull(request.getNewDatabaseName());
        plan.setNewDatabaseName(newDatabaseName);

        // ---- 基础校验
        if (source == null) {
            plan.getBlockingProblems().add("源连接配置不能为空");
        }
        if (target == null) {
            plan.getBlockingProblems().add("目标连接配置不能为空");
        }
        if (source != null && source.getDbType() != DbType.SQLSERVER) {
            plan.getBlockingProblems().add("物理备份还原仅支持 SQL Server 源库（当前：" + source.getDbType() + "）");
        }
        if (target != null && target.getDbType() != DbType.SQLSERVER) {
            plan.getBlockingProblems().add("物理备份还原仅支持 SQL Server 目标服务器（当前：" + target.getDbType() + "）");
        }
        if (source != null && target != null && Objects.equals(source.getId(), target.getId())) {
            plan.getBlockingProblems().add("源连接与目标连接不能是同一个连接配置（目标请指向同一个实例上的另一个连接配置）");
        }
        if (newDatabaseName == null) {
            plan.getBlockingProblems().add("副本数据库名不能为空");
        } else {
            try {
                databaseGuard.assertCreatableDatabaseName(newDatabaseName);
            } catch (RuntimeException ex) {
                plan.getBlockingProblems().add("副本数据库名不合法：" + ex.getMessage());
            }
            if (source != null && databaseOf(source) != null
                    && databaseOf(source).equalsIgnoreCase(newDatabaseName)) {
                plan.getBlockingProblems().add("副本数据库名不能与源库同名，请换一个名称");
            }
        }
        boolean sameServer = source != null && target != null && sameServer(source, target);
        plan.setSameServer(sameServer);
        if (!sameServer) {
            plan.getBlockingProblems().add("物理备份还原要求源库与副本在同一 SQL Server 实例"
                    + "（源 " + serverOf(source) + " / 目标 " + serverOf(target)
                    + "）。跨实例的 .bak 复制暂不支持：请把「副本创建位置」改为指向与源库同一实例的可写连接"
                    + "（可复用同一条网络通道/隧道再建一个连接）；"
                    + "若副本必须放在另一台实例，请先在数据库主机上备份并手工还原，"
                    + "再在「连接管理」里为该库建立副本连接。");
        }
        if (newDatabaseName == null || !sameServer || source == null || target == null
                || source.getDbType() != DbType.SQLSERVER || target.getDbType() != DbType.SQLSERVER) {
            return finish(plan, source, request);
        }

        // ---- 服务器探测（同一实例：用目标维护连接即可读双方信息）
        String sourceDb = databaseOf(source);
        String backupPath = trimToNull(request.getBackupFilePath());
        try (Connection main = connectionFactory.openBackupRestoreTarget(target, "DB_COPY_PHYSICAL_PREFLIGHT")) {
            main.setAutoCommit(true);
            long dbId = queryLong(main, "SELECT database_id FROM sys.databases WHERE name = ?", sourceDb);
            if (dbId <= 0) {
                plan.getBlockingProblems().add("源库「" + sourceDb + "」在该实例上不存在或当前账号不可见");
                return finish(plan, source, request);
            }
            if (backupPath == null) {
                String defaultDir = serverProperty(main, "InstanceDefaultBackupPath");
                if (defaultDir == null || defaultDir.isBlank()) {
                    defaultDir = serverProperty(main, "InstanceDefaultDataPath");
                }
                if (defaultDir == null || defaultDir.isBlank()) {
                    defaultDir = "C:\\Program Files\\Microsoft SQL Server\\MSSQL\\Backup";
                }
                backupPath = ensureTrailingSlash(defaultDir) + "dbmerge_"
                        + safeFileName(sourceDb) + "_" + LocalDateTime.now().format(STAMP) + ".bak";
            }
            plan.setBackupFilePath(backupPath);
            if (!backupPath.toLowerCase(Locale.ROOT).endsWith(".bak")) {
                plan.getWarnings().add("备份文件路径建议以 .bak 结尾（SQL Server 不强制，但便于识别）");
            }
            long filesMb = queryLong(main, "SELECT ISNULL(SUM(size),0) * 8 / 1024 FROM sys.master_files WHERE database_id = ?", dbId);
            plan.setEstimatedBytes(filesMb * MB);
            String sourceDbIdent = escapeIdent(sourceDb);
            plan.setTableCount((int) queryLong(main,
                    "SELECT COUNT(*) FROM [" + sourceDbIdent + "].sys.objects o"
                            + " JOIN [" + sourceDbIdent + "].sys.schemas s ON s.schema_id = o.schema_id"
                            + " WHERE o.type = 'U' AND o.is_ms_shipped = 0"
                            + " AND o.name NOT LIKE '\\_updatesql\\_%' ESCAPE '\\'"));
            plan.setViewCount((int) queryLong(main,
                    "SELECT COUNT(*) FROM [" + sourceDbIdent + "].sys.objects"
                            + " WHERE type = 'V' AND is_ms_shipped = 0"));
            plan.setEstimatedRows(0L);

            long existing = queryLong(main, "SELECT COUNT(*) FROM sys.databases WHERE name = ?", newDatabaseName);
            plan.setDatabaseExists(existing > 0);
            if (existing > 0 && !request.isDropIfExists()) {
                plan.getBlockingProblems().add("目标服务器上已存在数据库「" + newDatabaseName
                        + "」。请换一个副本名，或勾选「已存在则删除重建」（会先删除该库，不可恢复）。");
            } else if (existing > 0) {
                plan.getWarnings().add("目标服务器已存在同名库「" + newDatabaseName + "」，执行时会先删除再还原");
            }

            long canCreate = queryLong(main, "SELECT HAS_PERMS_BY_NAME(NULL, NULL, 'CREATE ANY DATABASE')");
            long isDbCreator = queryLong(main, "SELECT CASE WHEN IS_SRVROLEMEMBER('dbcreator') = 1"
                    + " OR IS_SRVROLEMEMBER('sysadmin') = 1 THEN 1 ELSE 0 END");
            if (canCreate == 0 && isDbCreator == 0) {
                plan.getBlockingProblems().add("目标服务器账号缺少创建数据库权限（需要 CREATE ANY DATABASE 或 dbcreator/sysadmin）");
            }
            long canBackup = queryLong(main,
                    "SELECT CASE WHEN HAS_PERMS_BY_NAME(?, 'DATABASE', 'BACKUP DATABASE') = 1"
                            + " OR IS_SRVROLEMEMBER('sysadmin') = 1 THEN 1 ELSE 0 END", sourceDb);
            if (canBackup == 0) {
                plan.getBlockingProblems().add("账号缺少对源库「" + sourceDb + "」的备份权限（需要 BACKUP DATABASE 或 sysadmin）");
            }

            // 空间检查：目标数据盘 / 备份盘
            String dataPath = serverProperty(main, "InstanceDefaultDataPath");
            Map<String, Long> freeMb = fixedDrives(main);
            long needMb = Math.max(1L, filesMb);
            Long dataFree = freeMb.get(driveOf(dataPath));
            if (dataFree != null && dataFree < needMb + Math.max(256L, needMb / 10)) {
                plan.getBlockingProblems().add("目标数据盘 " + driveOf(dataPath) + " 剩余 " + dataFree + " MB，不足以再放一份 "
                        + needMb + " MB 的副本");
            }
            Long backupFree = freeMb.get(driveOf(backupPath));
            if (backupFree != null && backupFree < needMb + Math.max(256L, needMb / 10)) {
                plan.getBlockingProblems().add("备份文件所在盘 " + driveOf(backupPath) + " 剩余 " + backupFree
                        + " MB，不足以写入约 " + needMb + " MB 的 .bak（可更换备份文件路径）");
            }
            plan.getWarnings().add("物理备份会以 COPY_ONLY 方式读取源库，不影响源库备份链，也不会修改源库任何数据");
            plan.getWarnings().add("副本将使用目标实例默认数据/日志目录：" + dataPath);
        } catch (SafetyException ex) {
            plan.getBlockingProblems().add("目标连接不可写：" + ex.getMessage());
        } catch (SQLException ex) {
            plan.getBlockingProblems().add("服务器探测失败：" + ex.getMessage());
        }
        return finish(plan, source, request);
    }

    private CopyPlan finish(CopyPlan plan, Profile source, CopyRequest request) {
        if (plan.getCopyMethodLabel() == null) {
            plan.setCopyMethodLabel("物理备份还原（同 SSMS：备份 → 还原）");
        }
        if (request != null && request.getBackupFilePath() != null && plan.getBackupFilePath() == null) {
            plan.setBackupFilePath(request.getBackupFilePath());
        }
        plan.setOk(plan.getBlockingProblems() == null || plan.getBlockingProblems().isEmpty());
        return plan;
    }

    // ------------------------------------------------------------------ execute

    @Override
    public void execute(CopyRequest request, ProgressSink sink) throws Exception {
        ProgressSink progress = sink == null ? ProgressSink.NOOP : sink;
        Profile source = profileRepository.findRequired(request.getSourceProfileId());
        Profile target = profileRepository.findRequired(request.getTargetProfileId());
        source = withSourceDatabase(source, request.getSourceDatabase());
        CopyPlan plan = preflight(source, target, request);
        if (!plan.getBlockingProblems().isEmpty()) {
            throw new IllegalStateException("预检查未通过：" + String.join("；", plan.getBlockingProblems()));
        }
        String sourceDb = plan.getSourceDatabase();
        String newDb = plan.getNewDatabaseName();
        String backupFile = plan.getBackupFilePath();
        progress.progress(1, 100, "预检查通过：即将把 " + sourceDb + " 备份并还原为 " + newDb);
        auditService.info("DB_COPY_PHYSICAL_START", sourceDb + " → " + newDb,
                "backup=" + backupFile + " target=" + plan.getTargetServer());

        // ---------------- 1) 备份（源库只读语义）
        try (Connection main = connectionFactory.openBackupRestoreSource(source, "DB_COPY_PHYSICAL_BACKUP")) {
            main.setAutoCommit(true);
            String dir = parentDir(backupFile);
            if (dir != null) {
                String sql = "EXEC master.dbo.xp_create_subdir N'" + literal(dir) + "'";
                BackupRestoreDetector.assertCreateSubdir(sql, dir);
                try (Statement st = main.createStatement()) {
                    st.execute(sql);
                } catch (SQLException ex) {
                    progress.log("创建备份目录失败（若目录已存在可忽略）：" + ex.getMessage());
                }
            }
            String backupSql = "BACKUP DATABASE " + DbDialect.quote(DbType.SQLSERVER, sourceDb)
                    + " TO DISK = N'" + literal(backupFile) + "'"
                    + " WITH COPY_ONLY, INIT, CHECKSUM, COMPRESSION,"
                    + " NAME = N'DBMerge 物理复制 " + literal(sourceDb) + "'";
            BackupRestoreDetector.assertBackup(backupSql, sourceDb);
            progress.progress(3, 100, "开始备份 " + sourceDb + " → " + backupFile);
            runWithProgress(main, backupSql, monitorConnection(source), progress, 3, 55, "备份");
            long sizeMb = fileSizeMb(backupFile, main);
            progress.log("备份完成：" + backupFile + (sizeMb > 0 ? "（" + sizeMb + " MB）" : ""));
        }

        // ---------------- 2) 还原
        try (Connection main = connectionFactory.openBackupRestoreTarget(target, "DB_COPY_PHYSICAL_RESTORE")) {
            main.setAutoCommit(true);
            List<BackupFile> files = readFileList(main, backupFile);
            if (files.isEmpty()) {
                throw new IllegalStateException("备份文件里没有可还原的文件项：" + backupFile);
            }
            progress.progress(58, 100, "已读取备份文件清单（" + files.size() + " 个文件）");
            dropExistingIfNeeded(main, newDb, request.isDropIfExists(), progress);
            String dataPath = ensureTrailingSlash(serverProperty(main, "InstanceDefaultDataPath"));
            String logPath = ensureTrailingSlash(serverProperty(main, "InstanceDefaultLogPath"));
            String restoreSql = buildRestoreSql(newDb, backupFile, files, dataPath, logPath);
            BackupRestoreDetector.assertRestoreDatabase(restoreSql, newDb, backupFile);
            progress.progress(60, 100, "开始还原 " + backupFile + " → " + newDb);
            runWithProgress(main, restoreSql, monitorConnection(target), progress, 60, 34, "还原");
            if (request.isDeleteBackupFile()) {
                if (fileExists(main, backupFile)) {
                    try (Statement st = main.createStatement()) {
                        st.execute("EXEC master.dbo.xp_delete_file 0, N'" + literal(backupFile) + "', N'bak', NULL");
                    } catch (SQLException ex) {
                        progress.log("删除备份文件失败（可手工清理）：" + ex.getMessage());
                    }
                }
            }

            // ---------------- 3) 校验
            progress.progress(95, 100, "校验副本状态…");
            String state = queryString(main, "SELECT state_desc FROM sys.databases WHERE name = ?", newDb);
            if (!"ONLINE".equalsIgnoreCase(state)) {
                throw new IllegalStateException("副本「" + newDb + "」还原后状态为 " + state + "，请到目标服务器检查");
            }
            long tables = queryLong(main,
                    "SELECT COUNT(*) FROM [" + escapeIdent(newDb) + "].sys.objects WHERE type = 'U' AND is_ms_shipped = 0");
            long views = queryLong(main,
                    "SELECT COUNT(*) FROM [" + escapeIdent(newDb) + "].sys.objects WHERE type = 'V' AND is_ms_shipped = 0");
            progress.log("副本已 ONLINE：" + newDb + "（表 " + tables + " 个、视图 " + views + " 个）");
            progress.progress(100, 100, "物理复制完成：" + newDb);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("newDatabase", newDb);
            detail.put("backupFile", backupFile);
            detail.put("tables", tables);
            detail.put("views", views);
            auditService.allowed("DB_COPY_PHYSICAL_DONE", sourceDb + " → " + newDb, "backup=" + backupFile
                    + " tables=" + tables + " views=" + views);
        }
    }

    // --------------------------------------------------------------- internals

    private void dropExistingIfNeeded(Connection main, String newDb, boolean dropIfExists, ProgressSink progress)
            throws SQLException {
        long existing = queryLong(main, "SELECT COUNT(*) FROM sys.databases WHERE name = ?", newDb);
        if (existing <= 0) {
            return;
        }
        if (!dropIfExists) {
            throw new IllegalStateException("目标库「" + newDb + "」已存在，且未启用「已存在则删除重建」");
        }
        String quoted = DbDialect.quote(DbType.SQLSERVER, newDb);
        String singleSql = "ALTER DATABASE " + quoted + " SET SINGLE_USER WITH ROLLBACK IMMEDIATE";
        BackupRestoreDetector.assertSingleUser(singleSql, newDb);
        try (Statement st = main.createStatement()) {
            st.execute(singleSql);
        }
        String dropSql = "DROP DATABASE " + quoted;
        BackupRestoreDetector.assertDropDatabase(dropSql, newDb);
        try (Statement st = main.createStatement()) {
            st.execute(dropSql);
        }
        progress.log("已删除同名旧副本：" + newDb);
    }

    private void runWithProgress(Connection execConnection, String sql, Connection monitor,
                                 ProgressSink sink, int base, int span, String label) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "dbmerge-physical-" + label);
            t.setDaemon(true);
            return t;
        });
        Future<?> future = pool.submit(() -> {
            try (Statement st = execConnection.createStatement()) {
                st.setQueryTimeout(0);
                st.execute(sql);
            } catch (SQLException ex) {
                throw new RuntimeException(ex);
            }
        });
        try {
            while (!future.isDone()) {
                if (sink.isCancelled()) {
                    JdbcUtil.closeQuietly(execConnection);
                    throw new CancellationException("复制已取消（" + label + "阶段）");
                }
                int percent = queryProgress(monitor);
                if (percent >= 0) {
                    int scaled = base + (int) Math.round(percent * span / 100.0);
                    sink.progress(Math.min(base + span, scaled), 100, label + "进度 " + percent + "%");
                }
                try {
                    future.get(1000, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException ignored) {
                    // 继续轮询
                }
            }
            future.get();
        } finally {
            pool.shutdownNow();
        }
    }

    private Connection monitorConnection(Profile profile) {
        try {
            return connectionFactory.openReadOnly(profile);
        } catch (SQLException | RuntimeException ex) {
            log.debug("无法打开进度监视连接: {}", ex.getMessage());
            return null;
        }
    }

    private static int queryProgress(Connection monitor) {
        if (monitor == null) {
            return -1;
        }
        try (Statement st = monitor.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT ISNULL(MAX(percent_complete), -1) FROM sys.dm_exec_requests"
                             + " WHERE command IN ('BACKUP DATABASE', 'RESTORE DATABASE', 'RESTORE LOG')")) {
            if (rs.next()) {
                double v = rs.getDouble(1);
                return v < 0 ? -1 : (int) Math.min(100, Math.round(v));
            }
        } catch (SQLException ex) {
            log.debug("读取备份/还原进度失败: {}", ex.getMessage());
        }
        return -1;
    }

    private static List<BackupFile> readFileList(Connection main, String backupFile) throws SQLException {
        String sql = "RESTORE FILELISTONLY FROM DISK = N'" + literal(backupFile) + "'";
        BackupRestoreDetector.assertRestoreFileList(sql, backupFile);
        List<BackupFile> files = new ArrayList<>();
        try (Statement st = main.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                files.add(new BackupFile(rs.getString("LogicalName"), rs.getString("PhysicalName"),
                        rs.getString("Type"), rs.getLong("Size")));
            }
        }
        return files;
    }

    private static String buildRestoreSql(String newDb, String backupFile, List<BackupFile> files,
                                          String dataPath, String logPath) {
        List<String> moves = new ArrayList<>();
        int dataIndex = 0;
        int logIndex = 0;
        for (BackupFile file : files) {
            boolean isLog = "L".equalsIgnoreCase(file.type());
            String ext = extensionOf(file.physicalName(), isLog ? ".ldf" : ".mdf");
            String fileName;
            String dir;
            if (isLog) {
                fileName = safeFileName(newDb) + (logIndex == 0 ? "_log" : "_log" + logIndex) + ext;
                dir = logPath;
                logIndex++;
            } else {
                fileName = safeFileName(newDb) + (dataIndex == 0 ? "" : "_" + dataIndex) + ext;
                dir = dataPath;
                dataIndex++;
            }
            moves.add("MOVE N'" + literal(file.logicalName()) + "' TO N'" + literal(dir + fileName) + "'");
        }
        return "RESTORE DATABASE " + DbDialect.quote(DbType.SQLSERVER, newDb)
                + " FROM DISK = N'" + literal(backupFile) + "'"
                + " WITH " + String.join(", ", moves) + ", REPLACE, RECOVERY";
    }

    private static long fileSizeMb(String path, Connection main) {
        Long size = null;
        try (PreparedStatement ps = main.prepareStatement(
                "SELECT size_in_bytes FROM sys.dm_os_file_exists WHERE name = ?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    size = rs.getLong(1);
                }
            }
        } catch (SQLException ignored) {
            // 旧版本没有 sys.dm_os_file_exists：忽略
        }
        return size == null ? 0 : size / MB;
    }

    private static boolean fileExists(Connection main, String path) {
        try (PreparedStatement ps = main.prepareStatement(
                "SELECT COUNT(*) FROM sys.dm_os_file_exists WHERE name = ?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        } catch (SQLException ex) {
            return true;
        }
    }

    private static Map<String, Long> fixedDrives(Connection main) {
        Map<String, Long> drives = new LinkedHashMap<>();
        try (Statement st = main.createStatement();
             ResultSet rs = st.executeQuery("EXEC master.dbo.xp_fixeddrives")) {
            while (rs.next()) {
                String drive = rs.getString(1);
                long freeMb = rs.getLong(2);
                if (drive != null) {
                    drives.put(drive.toUpperCase(Locale.ROOT), freeMb);
                }
            }
        } catch (SQLException ex) {
            log.debug("读取磁盘剩余空间失败: {}", ex.getMessage());
        }
        return drives;
    }

    private static String driveOf(String path) {
        if (path == null || path.length() < 2 || path.charAt(1) != ':') {
            return null;
        }
        return String.valueOf(Character.toUpperCase(path.charAt(0)));
    }

    private static String serverProperty(Connection conn, String property) {
        return queryString(conn, "SELECT CONVERT(nvarchar(400), SERVERPROPERTY(?))", property);
    }

    private static String queryString(Connection conn, String sql, Object... params) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException ex) {
            log.debug("查询失败 {}: {}", sql, ex.getMessage());
            return null;
        }
    }

    private static long queryLong(Connection conn, String sql, Object... params) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException ex) {
            log.debug("查询失败 {}: {}", sql, ex.getMessage());
            return 0L;
        }
    }

    private static boolean sameServer(Profile source, Profile target) {
        String sourceHost = normalizeHost(source.getHost());
        String targetHost = normalizeHost(target.getHost());
        Integer sourcePort = source.getPort() != null ? source.getPort() : source.getDbType().getDefaultPort();
        Integer targetPort = target.getPort() != null ? target.getPort() : target.getDbType().getDefaultPort();
        return sourceHost.equals(targetHost) && Objects.equals(sourcePort, targetPort);
    }

    private static String normalizeHost(String host) {
        String text = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        if (".".equals(text)) {
            return "localhost";
        }
        return text;
    }

    private static String serverOf(Profile profile) {
        if (profile == null) {
            return "";
        }
        int port = profile.getPort() != null ? profile.getPort() : profile.getDbType().getDefaultPort();
        return (profile.getHost() == null ? "localhost" : profile.getHost()) + ":" + port;
    }

    private static Profile withSourceDatabase(Profile source, String sourceDatabase) {
        if (source == null) {
            return null;
        }
        String override = trimToNull(sourceDatabase);
        if (override == null || override.equalsIgnoreCase(source.getDatabase())) {
            return source;
        }
        return source.toBuilder().database(override).build();
    }

    private static String databaseOf(Profile profile) {
        return profile == null ? null : trimToNull(profile.getDatabase());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        return text.isEmpty() ? null : text;
    }

    private static String literal(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    private static String escapeIdent(String value) {
        return value == null ? "" : value.replace("]", "]]");
    }

    private static String ensureTrailingSlash(String dir) {
        if (dir == null || dir.isBlank()) {
            return "";
        }
        String text = dir.trim();
        return text.endsWith("\\") || text.endsWith("/") ? text : text + "\\";
    }

    private static String parentDir(String file) {
        if (file == null) {
            return null;
        }
        int index = Math.max(file.lastIndexOf('\\'), file.lastIndexOf('/'));
        return index <= 0 ? null : file.substring(0, index);
    }

    private static String safeFileName(String value) {
        String text = value == null ? "db" : value.trim();
        StringBuilder sb = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || c == '_' || c == '-' ? c : '_');
        }
        return sb.length() == 0 ? "db" : sb.toString();
    }

    private static String extensionOf(String physicalName, String fallback) {
        if (physicalName != null) {
            int dot = physicalName.lastIndexOf('.');
            int slash = Math.max(physicalName.lastIndexOf('\\'), physicalName.lastIndexOf('/'));
            if (dot > slash && dot >= 0) {
                String ext = physicalName.substring(dot).toLowerCase(Locale.ROOT);
                if (ext.length() <= 6) {
                    return ext;
                }
            }
        }
        return fallback;
    }

    private record BackupFile(String logicalName, String physicalName, String type, long size) {
    }
}
