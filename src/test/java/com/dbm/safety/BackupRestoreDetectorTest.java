package com.dbm.safety;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link BackupRestoreDetector} 白名单检测器单元测试。
 * <p>
 * 这些断言就是「物理复制不会误伤正式库」的底线：只有 COPY_ONLY 备份、带 MOVE/REPLACE/RECOVERY
 * 的还原、以及针对指定副本库名的 DROP/单用户切换才会被放行。
 */
class BackupRestoreDetectorTest {

    private static final String FILE = "D:\\dbmerge-backup\\scc_copy.bak";

    @Test
    void backupWithCopyOnlyIsAllowed() {
        String sql = "BACKUP DATABASE [scc] TO DISK = N'" + FILE + "'"
                + " WITH COPY_ONLY, INIT, CHECKSUM, COMPRESSION, NAME = N'DBMerge copy'";
        assertThatCode(() -> BackupRestoreDetector.assertBackup(sql, "scc")).doesNotThrowAnyException();
    }

    @Test
    void backupWithoutCopyOnlyIsRejected() {
        String sql = "BACKUP DATABASE [scc] TO DISK = N'" + FILE + "' WITH INIT";
        assertThatThrownBy(() -> BackupRestoreDetector.assertBackup(sql, "scc"))
                .isInstanceOf(SafetyException.class)
                .hasMessageContaining("COPY_ONLY");
    }

    @Test
    void backupOfAnotherDatabaseIsRejected() {
        String sql = "BACKUP DATABASE [scc_2] TO DISK = N'" + FILE + "' WITH COPY_ONLY";
        assertThatThrownBy(() -> BackupRestoreDetector.assertBackup(sql, "scc"))
                .isInstanceOf(SafetyException.class)
                .hasMessageContaining("数据库名与预期不一致");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "BACKUP DATABASE [scc] TO DISK = N'D:\\a.bak' WITH COPY_ONLY; DROP DATABASE [scc]",
            "EXEC xp_cmdshell 'dir'",
            "BACKUP DATABASE [scc] TO DISK = N'D:\\a.bak' WITH COPY_ONLY, FORMAT",
            "BACKUP DATABASE [scc] TO DISK = N'D:\\a.bak' WITH COPY_ONLY, NOINIT, SKIP"
    })
    void dangerousBackupFormsAreRejected(String sql) {
        assertThatThrownBy(() -> BackupRestoreDetector.assertBackup(sql, "scc"))
                .isInstanceOf(SafetyException.class);
    }

    @Test
    void restoreFileListIsAllowed() {
        assertThatCode(() -> BackupRestoreDetector.assertRestoreFileList(
                "RESTORE FILELISTONLY FROM DISK = N'" + FILE + "'", FILE))
                .doesNotThrowAnyException();
    }

    @Test
    void restoreFileListWithWrongFileIsRejected() {
        assertThatThrownBy(() -> BackupRestoreDetector.assertRestoreFileList(
                "RESTORE FILELISTONLY FROM DISK = N'D:\\other.bak'", FILE))
                .isInstanceOf(SafetyException.class);
    }

    @Test
    void restoreWithMoveReplaceRecoveryIsAllowed() {
        String sql = "RESTORE DATABASE [scc_copy] FROM DISK = N'" + FILE + "'"
                + " WITH MOVE N'scc' TO N'C:\\DATA\\scc_copy.mdf',"
                + " MOVE N'scc_log' TO N'C:\\DATA\\scc_copy_log.ldf', REPLACE, RECOVERY";
        assertThatCode(() -> BackupRestoreDetector.assertRestoreDatabase(sql, "scc_copy", FILE))
                .doesNotThrowAnyException();
    }

    @Test
    void restoreWithoutMoveIsRejected() {
        String sql = "RESTORE DATABASE [scc_copy] FROM DISK = N'" + FILE + "' WITH REPLACE, RECOVERY";
        assertThatThrownBy(() -> BackupRestoreDetector.assertRestoreDatabase(sql, "scc_copy", FILE))
                .isInstanceOf(SafetyException.class)
                .hasMessageContaining("MOVE");
    }

    @Test
    void restoreWithoutReplaceIsRejected() {
        String sql = "RESTORE DATABASE [scc_copy] FROM DISK = N'" + FILE + "'"
                + " WITH MOVE N'scc' TO N'C:\\DATA\\scc_copy.mdf', RECOVERY";
        assertThatThrownBy(() -> BackupRestoreDetector.assertRestoreDatabase(sql, "scc_copy", FILE))
                .isInstanceOf(SafetyException.class)
                .hasMessageContaining("REPLACE");
    }

    @Test
    void restoreIntoAnotherDatabaseNameIsRejected() {
        String sql = "RESTORE DATABASE [scc] FROM DISK = N'" + FILE + "'"
                + " WITH MOVE N'scc' TO N'C:\\DATA\\scc.mdf', REPLACE, RECOVERY";
        assertThatThrownBy(() -> BackupRestoreDetector.assertRestoreDatabase(sql, "scc_copy", FILE))
                .isInstanceOf(SafetyException.class);
    }

    @Test
    void dropAndUserModeSwitchesAreValidated() {
        assertThatCode(() -> BackupRestoreDetector.assertDropDatabase("DROP DATABASE [scc_copy]", "scc_copy"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> BackupRestoreDetector.assertDropDatabase("DROP DATABASE [scc]", "scc_copy"))
                .isInstanceOf(SafetyException.class);
        assertThatCode(() -> BackupRestoreDetector.assertSingleUser(
                "ALTER DATABASE [scc_copy] SET SINGLE_USER WITH ROLLBACK IMMEDIATE", "scc_copy"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> BackupRestoreDetector.assertSingleUser(
                "ALTER DATABASE [scc_copy] SET SINGLE_USER", "scc_copy"))
                .isInstanceOf(SafetyException.class);
        assertThatCode(() -> BackupRestoreDetector.assertMultiUser(
                "ALTER DATABASE [scc_copy] SET MULTI_USER", "scc_copy"))
                .doesNotThrowAnyException();
    }

    @Test
    void createSubdirIsRestricted() {
        assertThatCode(() -> BackupRestoreDetector.assertCreateSubdir(
                "EXEC master.dbo.xp_create_subdir N'D:\\dbmerge-backup'", "D:\\dbmerge-backup"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> BackupRestoreDetector.assertCreateSubdir(
                "EXEC master.dbo.xp_create_subdir N'C:\\Windows'", "D:\\dbmerge-backup"))
                .isInstanceOf(SafetyException.class);
        assertThatThrownBy(() -> BackupRestoreDetector.assertCreateSubdir(
                "EXEC xp_cmdshell 'dir'", "D:\\dbmerge-backup"))
                .isInstanceOf(SafetyException.class);
    }

    @Test
    void backupStyleDetectionCoversAllAllowedForms() {
        assertThat(BackupRestoreDetector.isBackupStyleStatement(
                "BACKUP DATABASE [scc] TO DISK = N'D:\\a.bak' WITH COPY_ONLY")).isTrue();
        assertThat(BackupRestoreDetector.isBackupStyleStatement("SELECT 1")).isFalse();
        assertThat(BackupRestoreDetector.isBackupStyleStatement(null)).isFalse();
    }
}
