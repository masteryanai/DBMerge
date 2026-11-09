package com.dbm.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.dbm.config.DbMergeProperties;
import com.dbm.diff.DataRowStore;
import com.dbm.domain.ColumnValueChange;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDataDiff;

/**
 * 数据脚本服务单元测试：验证「旧库=期望状态」的数据方向、转义、NULL、二进制、
 * 日期时间、中英文、删除门控与行数/语句数上限。
 */
class DataScriptServiceTest {

    /** 测试环境下没有 DataRowStore 实现，脚本应回退到 previewRows。 */
    private static ObjectProvider<DataRowStore> emptyStore() {
        return new ObjectProvider<>() {
            @Override
            public DataRowStore getObject() {
                throw new IllegalStateException("测试环境没有数据行存储");
            }

            @Override
            public DataRowStore getObject(Object... args) {
                throw new IllegalStateException("测试环境没有数据行存储");
            }

            @Override
            public DataRowStore getIfAvailable() {
                return null;
            }

            @Override
            public DataRowStore getIfUnique() {
                return null;
            }

            @Override
            public Iterator<DataRowStore> iterator() {
                return Collections.emptyIterator();
            }
        };
    }

    private final DataScriptServiceImpl service = new DataScriptServiceImpl(new DbMergeProperties(), emptyStore());

    private static Map<String, String> row(Object... keyValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], (String) keyValues[i + 1]);
        }
        return map;
    }

    /** 覆盖各种值类型的 INSERT 行：数字、单引号英文、中文、NULL、二进制、带时分秒的日期时间。 */
    private static RowDiff insertRow() {
        return RowDiff.builder().change(RowChangeType.INSERT)
                .keyColumns(List.of("ID")).keyValues(List.of("1"))
                .oldRow(row("ID", "1", "NAME", "O'Brien", "CHINESE", "中文备注",
                        "REMARK", null, "PHOTO", "0x00FF10", "CREATED_AT", "2024-01-02T03:04:05"))
                .selected(true).build();
    }

    private static RowDiff updateRow() {
        return RowDiff.builder().change(RowChangeType.UPDATE)
                .keyColumns(List.of("ID")).keyValues(List.of("2"))
                .oldRow(row("ID", "2"))
                .newRow(row("ID", "2"))
                .changes(List.of(ColumnValueChange.builder().column("NAME")
                        .oldValue("新库现值").newValue("旧库期望值").truncated(false).build()))
                .selected(true).build();
    }

    private static RowDiff deleteRow() {
        return RowDiff.builder().change(RowChangeType.DELETE)
                .keyColumns(List.of("ID")).keyValues(List.of("3"))
                .newRow(row("ID", "3"))
                .selected(true).build();
    }

    private static TableDataDiff tableDiff(List<RowDiff> previewRows, int inserted, int updated, int deleted) {
        return TableDataDiff.builder().schema("dbo").name("T_ROWS").tableType("TABLE")
                .keyColumns(List.of("ID")).keySource("PRIMARY_KEY").hasKey(true)
                .inserted(inserted).updated(updated).deleted(deleted)
                .previewRows(new ArrayList<>(previewRows)).selected(true).build();
    }

    private static DataDiff dataDiff(TableDataDiff table) {
        return DataDiff.builder().id("data-test").tables(List.of(table))
                .tablesCompared(1).tablesWithDiff(1)
                .totalInserted(table.getInserted()).totalUpdated(table.getUpdated())
                .totalDeleted(table.getDeleted()).warnings(new ArrayList<>()).build();
    }

    private static List<String> sqls(SqlScript script) {
        List<String> result = new ArrayList<>();
        for (SqlStatement statement : script.getStatements()) {
            if (statement != null && statement.isEnabled()) {
                result.add(statement.getSql());
            }
        }
        return result;
    }

    private static boolean anyContains(List<String> sqls, String keyword) {
        return sqls.stream().anyMatch(sql -> sql.contains(keyword));
    }

    @Test
    void insertShouldUseOldRowAndEscapeEveryValueType() {
        SqlScript script = service.buildScript(dataDiff(tableDiff(List.of(insertRow()), 1, 0, 0)),
                new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        List<String> sqls = sqls(script);

        assertEquals(1, sqls.size(), "应只生成一条 INSERT：" + sqls);
        String sql = sqls.get(0);
        assertTrue(sql.startsWith("INSERT INTO [dbo].[T_ROWS]"), "插入语句应使用目标方言标识符：" + sql);
        assertTrue(sql.contains("([ID], [NAME], [CHINESE], [REMARK], [PHOTO], [CREATED_AT])"),
                "列清单应保持旧库行顺序：" + sql);
        assertTrue(sql.contains("'O''Brien'"), "单引号必须转义：" + sql);
        assertTrue(sql.contains("N'中文备注'"), "SQL Server 非 ASCII 文本应加 N 前缀：" + sql);
        assertTrue(sql.contains("NULL"), "NULL 必须输出为 NULL：" + sql);
        assertTrue(sql.contains("0x00FF10"), "二进制应按 0xHEX 输出：" + sql);
        assertTrue(sql.contains("'2024-01-02 03:04:05'"), "日期时间应转为空格分隔：" + sql);
        assertEquals(SqlStatement.Kind.INSERT, script.getStatements().get(0).getKind());
        assertEquals(SqlStatement.Risk.LOW, script.getStatements().get(0).getRisk());
        assertTrue(script.getStatements().get(0).getSection().contains("T_ROWS"), "section 应包含表名");
    }

    @Test
    void updateShouldSetNewValueAndFilterByKey() {
        SqlScript script = service.buildScript(dataDiff(tableDiff(List.of(updateRow()), 0, 1, 0)),
                new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        List<String> sqls = sqls(script);

        assertEquals(1, sqls.size(), "应只生成一条 UPDATE：" + sqls);
        String sql = sqls.get(0);
        assertTrue(sql.startsWith("UPDATE [dbo].[T_ROWS] SET [NAME] = N'旧库期望值'"), "UPDATE 必须使用 newValue：" + sql);
        assertFalse(sql.contains("新库现值"), "UPDATE 不能使用 oldValue（新库现值）：" + sql);
        assertTrue(sql.endsWith("WHERE [ID] = '2'"), "UPDATE 必须按键过滤：" + sql);
        assertEquals(SqlStatement.Risk.MEDIUM, script.getStatements().get(0).getRisk());
    }

    @Test
    void deleteShouldRespectIncludeDeletes() {
        DataDiff diff = dataDiff(tableDiff(List.of(deleteRow()), 0, 0, 1));

        SqlScript withoutDeletes = service.buildScript(diff, new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        assertFalse(anyContains(sqls(withoutDeletes), "DELETE FROM"), "默认不允许删除");
        assertTrue(withoutDeletes.getWarnings().stream().anyMatch(text -> text.contains("允许删除")),
                "未删除时应提示未启用允许删除：" + withoutDeletes.getWarnings());

        DataSelection selection = new DataSelection();
        selection.setIncludeDeletes(true);
        SqlScript withDeletes = service.buildScript(diff, selection, DbType.SQLSERVER, "scc_2", "scc");
        List<String> sqls = sqls(withDeletes);
        assertEquals(1, sqls.size(), "应生成一条 DELETE：" + sqls);
        assertTrue(sqls.get(0).startsWith("DELETE FROM [dbo].[T_ROWS] WHERE [ID] = '3'"),
                "DELETE 应使用新库行键值：" + sqls.get(0));
        assertEquals(SqlStatement.Risk.HIGH, withDeletes.getStatements().get(0).getRisk());
    }

    @Test
    void truncatedBinaryShouldSkipRowWithWarning() {
        RowDiff row = RowDiff.builder().change(RowChangeType.INSERT)
                .keyColumns(List.of("ID")).keyValues(List.of("9"))
                .oldRow(row("ID", "9", "PHOTO", "0x00112233...")).selected(true).build();
        SqlScript script = service.buildScript(dataDiff(tableDiff(List.of(row), 1, 0, 0)),
                new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");

        assertTrue(sqls(script).isEmpty(), "被截断的二进制值无法安全生成脚本，应跳过该行");
        assertTrue(script.getWarnings().stream().anyMatch(text -> text.contains("已跳过该行")),
                "跳过行必须写入 warning：" + script.getWarnings());
    }

    @Test
    void maxRowsPerTableShouldLimitStatements() {
        RowDiff second = RowDiff.builder().change(RowChangeType.INSERT)
                .keyColumns(List.of("ID")).keyValues(List.of("2"))
                .oldRow(row("ID", "2", "NAME", "B")).selected(true).build();
        DataSelection selection = new DataSelection();
        selection.setMaxRowsPerTable(1);
        SqlScript script = service.buildScript(
                dataDiff(tableDiff(List.of(insertRow(), second), 2, 0, 0)),
                selection, DbType.SQLSERVER, "scc_2", "scc");

        assertEquals(1, sqls(script).size(), "maxRowsPerTable=1 时只应生成一行");
        assertTrue(script.getWarnings().stream().anyMatch(text -> text.contains("maxRowsPerTable")),
                "截断必须写入 warning：" + script.getWarnings());
    }

    @Test
    void tableSelectionShouldFilterTables() {
        DataSelection selection = new DataSelection();
        selection.setTableKeys(List.of("dbo.T_OTHER"));
        SqlScript script = service.buildScript(dataDiff(tableDiff(List.of(insertRow()), 1, 0, 0)),
                selection, DbType.SQLSERVER, "scc_2", "scc");
        assertTrue(sqls(script).isEmpty(), "未选中的表不应生成语句");
    }

    @Test
    void ignoredTablesShouldNotGenerateStatements() {
        TableDataDiff table = tableDiff(List.of(insertRow()), 1, 0, 0);
        table.setIgnored(true);
        SqlScript script = service.buildScript(dataDiff(table), new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        assertTrue(sqls(script).isEmpty(), "已忽略（ignored=true）的表不应生成数据语句");
    }

    @Test
    void singleTransactionShouldWrapStatements() {
        DataSelection selection = new DataSelection();
        selection.setSingleTransaction(true);
        SqlScript script = service.buildScript(dataDiff(tableDiff(List.of(insertRow()), 1, 0, 0)),
                selection, DbType.SQLSERVER, "scc_2", "scc");
        List<String> statements = sqls(script);
        assertTrue(statements.size() >= 3, "单事务模式应包含 BEGIN、INSERT、COMMIT：" + statements);
        assertTrue(statements.get(0).startsWith("BEGIN TRANSACTION"), "首条应为 BEGIN TRANSACTION：" + statements);
        assertTrue(statements.get(statements.size() - 1).startsWith("COMMIT"), "末条应为 COMMIT：" + statements);
        assertTrue(script.getWarnings().stream().anyMatch(w -> w.contains("整库单事务")),
                "应提示整库单事务模式：" + script.getWarnings());

        DataSelection mysql = new DataSelection();
        mysql.setSingleTransaction(true);
        List<String> mysqlStatements = sqls(service.buildScript(
                dataDiff(tableDiff(List.of(insertRow()), 1, 0, 0)), mysql, DbType.MYSQL, "scc_2", "scc"));
        assertTrue(mysqlStatements.get(0).startsWith("START TRANSACTION"), "MySQL 应使用 START TRANSACTION："
                + mysqlStatements);
    }

    @Test
    void singleTransactionDoesNotWrapEmptyScript() {
        DataSelection selection = new DataSelection();
        selection.setSingleTransaction(true);
        TableDataDiff table = tableDiff(List.of(insertRow()), 1, 0, 0);
        table.setIgnored(true);
        SqlScript script = service.buildScript(dataDiff(table), selection, DbType.SQLSERVER, "scc_2", "scc");
        assertTrue(sqls(script).isEmpty(), "没有语句时不应生成空的 BEGIN/COMMIT");
    }

    @Test
    void otherDialectsShouldRenderNativeLiterals() {
        DataDiff diff = dataDiff(tableDiff(List.of(insertRow()), 1, 0, 0));

        List<String> oracle = sqls(service.buildScript(diff, new DataSelection(), DbType.ORACLE, "scc_2", "scc"));
        assertTrue(anyContains(oracle, "HEXTORAW('00FF10')"), "Oracle 二进制应使用 HEXTORAW：" + oracle);
        assertTrue(anyContains(oracle, "TO_DATE('2024-01-02 03:04:05', 'YYYY-MM-DD HH24:MI:SS')"),
                "Oracle 日期应使用 TO_DATE：" + oracle);

        List<String> postgres = sqls(service.buildScript(diff, new DataSelection(), DbType.POSTGRESQL, "scc_2", "scc"));
        assertTrue(anyContains(postgres, "decode('00FF10', 'hex')"), "PostgreSQL 二进制应使用 decode：" + postgres);
        assertTrue(anyContains(postgres, "'2024-01-02T03:04:05'"), "PostgreSQL 日期应保留 ISO 格式：" + postgres);
        assertTrue(anyContains(postgres, "\"CHINESE\""), "PostgreSQL 应使用双引号标识符：" + postgres);

        List<String> mysql = sqls(service.buildScript(diff, new DataSelection(), DbType.MYSQL, "scc_2", "scc"));
        assertTrue(anyContains(mysql, "`T_ROWS`"), "MySQL 应使用反引号标识符：" + mysql);
        assertTrue(anyContains(mysql, "'2024-01-02 03:04:05'"), "MySQL 日期应为空格分隔：" + mysql);
    }

    @Test
    void scriptMetadataShouldBeFilled() {
        SqlScript script = service.buildScript(dataDiff(tableDiff(List.of(insertRow()), 1, 0, 0)),
                new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        assertNotNull(script.getId());
        assertEquals(SqlScript.Kind.DATA, script.getKind());
        assertEquals(SqlScript.Dialect.SQLSERVER, script.getDialect());
        assertEquals("scc_2", script.getTargetDatabase());
        assertEquals("scc", script.getSourceDatabase());
        assertNotNull(script.renderScript());
    }

    @Test
    void updateShouldLocateTargetRowByTargetKey() {
        RowDiff row = RowDiff.builder().change(RowChangeType.UPDATE)
                .keyColumns(List.of("CODE")).keyValues(List.of("A"))
                .targetKeyColumns(List.of("ID")).targetKeyValues(List.of("10"))
                .oldRow(row("ID", "1", "CODE", "A", "NAME", "旧库期望值"))
                .newRow(row("ID", "10", "CODE", "A", "NAME", "新库现值"))
                .changes(List.of(ColumnValueChange.builder().column("NAME")
                        .oldValue("新库现值").newValue("旧库期望值").truncated(false).build()))
                .selected(true).build();

        SqlScript script = service.buildScript(dataDiff(businessKeyTableDiff(List.of(row), 0, 1, 0)),
                new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        List<String> sqls = sqls(script);

        assertEquals(1, sqls.size(), "应只生成一条 UPDATE：" + sqls);
        assertTrue(sqls.get(0).endsWith("WHERE [ID] = '10'"),
                "UPDATE 必须用目标库主键定位（匹配键 CODE 不参与 WHERE）：" + sqls.get(0));
        assertFalse(sqls.get(0).contains("[CODE]"), "WHERE 不应包含业务匹配键：" + sqls.get(0));
    }

    @Test
    void deleteShouldLocateTargetRowByTargetKey() {
        RowDiff row = RowDiff.builder().change(RowChangeType.DELETE)
                .keyColumns(List.of("CODE")).keyValues(List.of("B"))
                .targetKeyColumns(List.of("ID")).targetKeyValues(List.of("20"))
                .newRow(row("ID", "20", "CODE", "B"))
                .selected(true).build();

        DataSelection selection = new DataSelection();
        selection.setIncludeDeletes(true);
        SqlScript script = service.buildScript(dataDiff(businessKeyTableDiff(List.of(row), 0, 0, 1)),
                selection, DbType.SQLSERVER, "scc_2", "scc");
        List<String> sqls = sqls(script);

        assertEquals(1, sqls.size(), "应生成一条 DELETE：" + sqls);
        assertTrue(sqls.get(0).startsWith("DELETE FROM [dbo].[T_ROWS] WHERE [ID] = '20'"),
                "DELETE 必须用目标库主键定位：" + sqls.get(0));
    }

    @Test
    void identityInsertShouldExcludePrimaryKeyColumns() {
        TableDataDiff table = TableDataDiff.builder().schema("dbo").name("T_ROWS").tableType("TABLE")
                .keyColumns(List.of("ID")).keySource("PRIMARY KEY").hasKey(true)
                .matchMode("PRIMARY_KEY").matchColumns(List.of("ID"))
                .primaryKeyColumns(List.of("ID")).identityPk(true)
                .inserted(1).updated(0).deleted(0)
                .previewRows(new ArrayList<>(List.of(insertRow()))).selected(true).build();

        SqlScript script = service.buildScript(dataDiff(table), new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        List<String> sqls = sqls(script);

        assertEquals(1, sqls.size(), "应只生成一条 INSERT：" + sqls);
        assertFalse(sqls.get(0).contains("[ID]"), "IDENTITY 主键必须由目标库生成，列清单不能包含 [ID]：" + sqls.get(0));
        assertTrue(sqls.get(0).startsWith("INSERT INTO [dbo].[T_ROWS] ([NAME], [CHINESE], [REMARK], [PHOTO], [CREATED_AT])"),
                "其余列应保持旧库行顺序：" + sqls.get(0));
    }

    @Test
    void sectionShouldMentionMatchKey() {
        SqlScript business = service.buildScript(dataDiff(businessKeyTableDiff(List.of(updateRow()), 0, 1, 0)),
                new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        assertTrue(business.getStatements().get(0).getSection().contains("匹配依据：唯一键 UQ_T_ROWS_CODE(CODE)"),
                "表头注释应写明业务唯一键匹配依据：" + business.getStatements().get(0).getSection());

        TableDataDiff primaryTable = TableDataDiff.builder().schema("dbo").name("T_ROWS").tableType("TABLE")
                .keyColumns(List.of("ID")).keySource("PRIMARY KEY").hasKey(true)
                .matchMode("PRIMARY_KEY").matchColumns(List.of("ID"))
                .primaryKeyColumns(List.of("ID")).identityPk(false)
                .inserted(0).updated(1).deleted(0)
                .previewRows(new ArrayList<>(List.of(updateRow()))).selected(true).build();
        SqlScript primary = service.buildScript(dataDiff(primaryTable),
                new DataSelection(), DbType.SQLSERVER, "scc_2", "scc");
        assertTrue(primary.getStatements().get(0).getSection().contains("匹配依据：主键(ID)"),
                "表头注释应写明主键匹配依据：" + primary.getStatements().get(0).getSection());
    }

    /** 业务唯一键模式：以 CODE 配对，目标库主键 ID 用于定位。 */
    private static TableDataDiff businessKeyTableDiff(List<RowDiff> previewRows, int inserted, int updated, int deleted) {
        return TableDataDiff.builder().schema("dbo").name("T_ROWS").tableType("TABLE")
                .keyColumns(List.of("CODE")).keySource("UNIQUE KEY").hasKey(true)
                .matchMode("BUSINESS_KEY").matchIndexName("UQ_T_ROWS_CODE").matchColumns(List.of("CODE"))
                .primaryKeyColumns(List.of("ID")).identityPk(false)
                .inserted(inserted).updated(updated).deleted(deleted)
                .previewRows(new ArrayList<>(previewRows)).selected(true).build();
    }
}
