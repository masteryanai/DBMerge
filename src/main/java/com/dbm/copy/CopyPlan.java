package com.dbm.copy;

import java.util.ArrayList;
import java.util.List;

import lombok.Data;

/**
 * Result of the copy pre-flight check shown in the confirmation dialog.
 */
@Data
public class CopyPlan {

    /** False when at least one blocking problem exists. */
    private boolean ok = true;
    private List<String> blockingProblems = new ArrayList<>();
    private List<String> warnings = new ArrayList<>();

    private String sourceProfileName;
    private String targetProfileName;
    private String sourceDatabase;
    private String targetServer;
    private String newDatabaseName;
    private boolean databaseExists;

    private int tableCount;
    private int viewCount;
    private long estimatedRows;
    private long estimatedBytes;
    private boolean copyData;

    /** 实际采用的复制方式：PHYSICAL（备份还原）或 LOGICAL（逐表逻辑复制）。 */
    private String copyMethod;
    /** 物理复制的 .bak 路径（服务器视角）；逻辑复制为 null。 */
    private String backupFilePath;
    /** 物理复制要求源/目标在同一 SQL Server 实例；跨实例时为 false 并给出阻塞说明。 */
    private boolean sameServer;
    /** 人为可读的方式说明，直接显示在预检查面板。 */
    private String copyMethodLabel;
}
