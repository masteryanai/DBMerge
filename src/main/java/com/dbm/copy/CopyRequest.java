package com.dbm.copy;

import lombok.Data;

/**
 * Request for "copy a database into a brand-new database" —— 与 SSMS 的
 * 「备份数据库 → 还原成另一个库」等价（SQL Server 原生 BACKUP + RESTORE）。
 *
 * <p>该功能只用于生成「安全副本」：源库始终以只读方式访问（COPY_ONLY 备份），
 * 所有写操作只发生在目标服务器上新建的副本库。</p>
 */
@Data
public class CopyRequest {

    /** Read-only profile the data is copied FROM. */
    private String sourceProfileId;
    /**
     * Optional database name on the source profile. When set, the source
     * connection is opened against this database instead of the profile's
     * default one — so one connection profile can copy any database on its
     * server (for example the production DB or a previously created copy).
     */
    private String sourceDatabase;
    /** Writable profile whose server hosts the new database (usually the new DB profile). */
    private String targetProfileId;
    /** Newly named database to create on the target server. */
    private String newDatabaseName;

    /**
     * 备份文件在 SQL Server 上的路径（服务器视角）。
     * 为空时自动使用实例默认备份目录 + {@code dbmerge_<库名>_<时间戳>.bak}。
     */
    private String backupFilePath;

    /** 还原成功后是否删除 .bak 文件（默认保留，便于回滚与归档）。 */
    private boolean deleteBackupFile = false;

    /** Recreate the database if it already exists (DROP DATABASE first — dangerous). */
    private boolean dropIfExists = false;
}
