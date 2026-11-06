package com.dbm.safety;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The safety tests: everything that must never get through a read-only
 * connection is asserted here.
 */
class SqlWriteDetectorTest {

    @ParameterizedTest
    @DisplayName("普通查询被判定为只读")
    @ValueSource(strings = {
            "SELECT 1",
            "select * from dbo.SCC_TASK where TASK_ID = 1",
            "SELECT a,b FROM t ORDER BY a",
            "SELECT COUNT(*) FROM t",
            "  \n\t SELECT 1  ",
            "SELECT N'中文' AS name",
            "SELECT 'drop table x' AS note",
            "SELECT 1 -- drop table x",
            "SELECT 1 /* delete from y */",
            "SELECT * FROM (SELECT a FROM t) x",
            "SELECT CAST(a AS VARCHAR(10)) FROM t ORDER BY 1 OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY",
            "SELECT 'it''s fine' FROM t",
            "SELECT [Order Date] FROM [dbo].[Orders]",
            "SELECT \"weird col\" FROM t",
            "SELECT `col` FROM t",
            "SELECT * FROM t WHERE a IN (SELECT a FROM u)",
            "SELECT * FROM t WITH (NOLOCK)",
    })
    void readOnlyStatements(String sql) {
        assertThat(SqlWriteDetector.classify(sql))
                .as(sql)
                .isEqualTo(SqlWriteDetector.Classification.READ_ONLY);
    }

    @ParameterizedTest
    @DisplayName("写操作被判定为 WRITE")
    @ValueSource(strings = {
            "INSERT INTO t VALUES (1)",
            "UPDATE t SET a = 1",
            "DELETE FROM t",
            "MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET a = 1",
            "TRUNCATE TABLE t",
            "DROP TABLE t",
            "CREATE TABLE t (a INT)",
            "ALTER TABLE t ADD b INT",
            "EXEC sp_helpdb",
            "EXECUTE dbo.MyProc",
            "GRANT SELECT ON t TO public",
            "BEGIN TRANSACTION",
            "SET NOCOUNT ON",
            "DECLARE @x INT",
            "USE master",
            "DBCC CHECKDB",
            "SELECT 1; DROP TABLE t",
            "SELECT 1; DELETE FROM t",
            "WITH x AS (SELECT 1 AS a) DELETE FROM t",
            "WITH x AS (SELECT 1 AS a) INSERT INTO t SELECT * FROM x",
            "WITH x AS (SELECT 1 AS a) UPDATE t SET a = 1",
            "SELECT * INTO backup_t FROM t",
            "SELECT * FROM t FOR UPDATE",
            "SELECT a FROM t WITH (UPDLOCK)",
            "  insert into t values (1)",
            "/* c */ DELETE FROM t",
            "-- c\nDROP TABLE t",
    })
    void writeStatements(String sql) {
        assertThat(SqlWriteDetector.classify(sql))
                .as(sql)
                .isEqualTo(SqlWriteDetector.Classification.WRITE);
    }

    @Test
    @DisplayName("字符串与注释中的关键字无法伪装成写操作")
    void literalsAndCommentsAreOpaque() {
        assertThat(SqlWriteDetector.isReadOnly("SELECT 'x; DROP TABLE t' FROM dual")).isTrue();
        assertThat(SqlWriteDetector.isReadOnly("SELECT 1 /* ; DELETE */ FROM t")).isTrue();
        assertThat(SqlWriteDetector.isReadOnly("SELECT '--' AS dashes FROM t")).isTrue();
    }

    @Test
    @DisplayName("CTE 查询只读，带数据修改的 CTE 被拒绝")
    void cte() {
        assertThat(SqlWriteDetector.isReadOnly(
                "WITH cte AS (SELECT id FROM t) SELECT * FROM cte")).isTrue();
        assertThat(SqlWriteDetector.isReadOnly(
                "WITH RECURSIVE cte AS (SELECT 1 AS n UNION ALL SELECT n+1 FROM cte WHERE n < 5) SELECT * FROM cte"))
                .isTrue();
        assertThat(SqlWriteDetector.isReadOnly(
                "WITH cte AS (SELECT id FROM t) INSERT INTO t2 SELECT * FROM cte")).isFalse();
    }

    @Test
    @DisplayName("空语句与 null 归类为 UNKNOWN")
    void unknown() {
        assertThat(SqlWriteDetector.classify(null)).isEqualTo(SqlWriteDetector.Classification.UNKNOWN);
        assertThat(SqlWriteDetector.classify("   ")).isEqualTo(SqlWriteDetector.Classification.UNKNOWN);
        assertThat(SqlWriteDetector.classify(";")).isEqualTo(SqlWriteDetector.Classification.UNKNOWN);
    }

    @Test
    @DisplayName("assertReadOnly 对写语句抛出异常")
    void assertReadOnly() {
        assertThatThrownBy(() -> SqlWriteDetector.assertReadOnly("DELETE FROM t"))
                .isInstanceOf(ReadOnlyViolationException.class)
                .hasMessageContaining("禁止任何写操作");
        assertThatCode(() -> SqlWriteDetector.assertReadOnly("SELECT 1")).doesNotThrowAnyException();
    }
}
