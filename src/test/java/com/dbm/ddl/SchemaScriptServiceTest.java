package com.dbm.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.ChangeType;
import com.dbm.domain.ColumnDef;
import com.dbm.domain.ColumnDiff;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintDiff;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.FieldChange;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.IndexDiff;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDiff;

/**
 * 结构脚本服务单元测试：验证「旧库=期望状态」的方向映射、SchemaSelection 语义、
 * allowDrops/allowBreaking 门控与语句顺序。
 */
class SchemaScriptServiceTest {

    private final SchemaScriptServiceImpl service = new SchemaScriptServiceImpl(
            new DdlGeneratorRegistry(List.of(new SqlServerDdlGenerator(), new MySqlDdlGenerator(),
                    new PostgreSqlDdlGenerator(), new OracleDdlGenerator())),
            new DbMergeProperties());

    private static ColumnDef column(String name, String rawType, boolean nullable) {
        return ColumnDef.builder().name(name).dataType(rawType.replaceAll("\\(.*", "").toUpperCase())
                .rawType(rawType).nullable(nullable).ordinal(1).build();
    }

    private static ConstraintDef primaryKey(String name, String... columns) {
        return ConstraintDef.builder().name(name).type(ConstraintType.PRIMARY_KEY)
                .columns(List.of(columns)).build();
    }

    private static IndexDef primaryIndex(String name, String... columns) {
        List<IndexColumn> specs = new ArrayList<>();
        for (String column : columns) {
            specs.add(IndexColumn.builder().name(column).descending(false).build());
        }
        return IndexDef.builder().name(name).primary(true).unique(true).clustered(true).columns(specs).build();
    }

    /** 构造：只在旧库（REMOVED→需创建）、只在新库（ADDED→需删除）、两边都有（MODIFIED→按旧库改）。 */
    private static SchemaDiff schemaDiff() {
        List<TableDiff> tables = new ArrayList<>();

        TableDiff missing = TableDiff.builder().schema("dbo").name("T_MISSING").tableType("TABLE")
                .change(ChangeType.REMOVED).commentOld("旧库有、新库缺的表").oldRowCount(0)
                .columns(List.of(
                        ColumnDiff.builder().name("ID").change(ChangeType.REMOVED)
                                .oldColumn(ColumnDef.builder().name("ID").dataType("INT").rawType("int")
                                        .ordinal(1).nullable(false).identity(true).build()).build(),
                        ColumnDiff.builder().name("NAME").change(ChangeType.REMOVED)
                                .oldColumn(ColumnDef.builder().name("NAME").dataType("NVARCHAR")
                                        .rawType("nvarchar(50)").ordinal(2).nullable(true).comment("名称").build())
                                .build()))
                .indexes(List.of(IndexDiff.builder().name("IX_T_MISSING_NAME")
                        .change(ChangeType.REMOVED)
                        .oldIndex(IndexDef.builder().name("IX_T_MISSING_NAME").clustered(false)
                                .columns(List.of(IndexColumn.builder().name("NAME").build())).build())
                        .build()))
                .constraints(List.of(ConstraintDiff.builder().name("PK_T_MISSING")
                        .type(ConstraintType.PRIMARY_KEY).change(ChangeType.REMOVED)
                        .oldConstraint(primaryKey("PK_T_MISSING", "ID")).build()))
                .selected(true).build();

        TableDiff extra = TableDiff.builder().schema("dbo").name("T_EXTRA").tableType("TABLE")
                .change(ChangeType.ADDED).newRowCount(10)
                .columns(List.of(ColumnDiff.builder().name("ID").change(ChangeType.ADDED)
                        .newColumn(column("ID", "int", false)).build()))
                .selected(true).build();

        ColumnDef oldId = ColumnDef.builder().name("ID").dataType("BIGINT").rawType("bigint")
                .ordinal(1).nullable(false).build();
        ColumnDef newId = ColumnDef.builder().name("ID").dataType("INT").rawType("int")
                .ordinal(1).nullable(false).build();
        ColumnDef needed = ColumnDef.builder().name("NEEDED_COL").dataType("NVARCHAR")
                .rawType("nvarchar(100)").ordinal(8).nullable(true).build();
        ColumnDef obsolete = ColumnDef.builder().name("OBSOLETE_COL").dataType("INT")
                .rawType("int").ordinal(9).nullable(true).build();

        ConstraintDef oldUnique = ConstraintDef.builder().name("UQ_CHANGED_OLD")
                .type(ConstraintType.UNIQUE).columns(List.of("NEEDED_COL")).build();
        ConstraintDef oldCheck = ConstraintDef.builder().name("CK_CHANGED_NEW")
                .type(ConstraintType.CHECK).expression("([ID] > 0)").build();
        IndexDef oldIndex = IndexDef.builder().name("IX_CHANGED_OLD").clustered(false)
                .columns(List.of(IndexColumn.builder().name("NEEDED_COL").build())).build();
        IndexDef newIndex = IndexDef.builder().name("IX_CHANGED_NEW").clustered(false)
                .columns(List.of(IndexColumn.builder().name("OBSOLETE_COL").build())).build();

        TableDiff changed = TableDiff.builder().schema("dbo").name("T_CHANGED").tableType("TABLE")
                .change(ChangeType.MODIFIED).oldRowCount(1).newRowCount(1)
                .columns(List.of(
                        ColumnDiff.builder().name("ID").change(ChangeType.MODIFIED)
                                .oldColumn(oldId).newColumn(newId)
                                .fieldChanges(List.of(FieldChange.of("dataType", "数据类型",
                                        "BIGINT", "INT", true)))
                                .selected(true).build(),
                        ColumnDiff.builder().name("NEEDED_COL").change(ChangeType.REMOVED)
                                .oldColumn(needed).selected(true).build(),
                        ColumnDiff.builder().name("OBSOLETE_COL").change(ChangeType.ADDED)
                                .newColumn(obsolete).selected(true).build()))
                .indexes(List.of(
                        IndexDiff.builder().name("IX_CHANGED_OLD").change(ChangeType.REMOVED)
                                .oldIndex(oldIndex).selected(true).build(),
                        IndexDiff.builder().name("IX_CHANGED_NEW").change(ChangeType.ADDED)
                                .newIndex(newIndex).selected(true).build()))
                .constraints(List.of(
                        ConstraintDiff.builder().name("UQ_CHANGED_OLD").type(ConstraintType.UNIQUE)
                                .change(ChangeType.REMOVED).oldConstraint(oldUnique).selected(true).build(),
                        ConstraintDiff.builder().name("CK_CHANGED_NEW").type(ConstraintType.CHECK)
                                .change(ChangeType.ADDED).newConstraint(oldCheck).selected(true).build()))
                .selected(true).build();

        tables.add(missing);
        tables.add(extra);
        tables.add(changed);
        tables.add(view("V_MISSING", ChangeType.REMOVED, "SELECT 1 AS id"));
        tables.add(view("V_EXTRA", ChangeType.ADDED, "SELECT 2 AS id"));
        tables.add(view("V_CHANGED", ChangeType.MODIFIED, "SELECT 3 AS id"));
        return SchemaDiff.builder().id("probe-schema").tables(tables).warnings(new ArrayList<>()).build();
    }

    private static TableDiff view(String name, ChangeType change, String definition) {
        String field = "definition";
        FieldChange changeInfo = change == ChangeType.REMOVED
                ? FieldChange.of(field, "视图定义", definition, null, false)
                : FieldChange.of(field, "视图定义", change == ChangeType.MODIFIED ? "SELECT 0 AS id" : null,
                        definition, false);
        return TableDiff.builder().schema("dbo").name(name).tableType("VIEW").change(change)
                .tableChanges(new ArrayList<>(List.of(changeInfo))).selected(true).build();
    }

    private static List<String> sqls(List<SqlStatement> statements) {
        List<String> result = new ArrayList<>();
        for (SqlStatement statement : statements) {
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
    void defaultSelectionShouldCreateMissingObjectsButNeverDrop() {
        List<String> sqls = sqls(service.planStatements(schemaDiff(), new SchemaSelection(), DbType.SQLSERVER));

        assertTrue(anyContains(sqls, "CREATE TABLE [dbo].[T_MISSING]"), "缺少新增表语句");
        assertTrue(anyContains(sqls, "ADD [NEEDED_COL]"), "缺少补充缺失列语句");
        assertTrue(anyContains(sqls, "CREATE INDEX [IX_CHANGED_OLD]"), "缺少补充缺失索引语句");
        assertTrue(anyContains(sqls, "CREATE VIEW [dbo].[V_MISSING]"), "缺少新增视图语句");
        assertTrue(anyContains(sqls, "CREATE OR ALTER VIEW [dbo].[V_CHANGED]"), "缺少更新视图语句");
        assertTrue(anyContains(sqls, "ALTER COLUMN [ID] bigint NOT NULL"), "缺少按基准库（期望）定义修改列的语句");
        assertFalse(sqls.stream().anyMatch(sql -> sql.contains("DROP ")), "默认不允许删除，不应出现 DROP");
    }

    @Test
    void allowDropsShouldProduceDropStatements() {
        SchemaSelection selection = new SchemaSelection();
        selection.setAllowDrops(true);
        List<String> sqls = sqls(service.planStatements(schemaDiff(), selection, DbType.SQLSERVER));

        assertTrue(anyContains(sqls, "DROP TABLE [dbo].[T_EXTRA]"), "缺少删除多余表语句");
        assertTrue(anyContains(sqls, "DROP COLUMN [OBSOLETE_COL]"), "缺少删除多余列语句");
        assertTrue(anyContains(sqls, "DROP INDEX [IX_CHANGED_NEW]"), "缺少删除多余索引语句");
        assertTrue(anyContains(sqls, "DROP CONSTRAINT [CK_CHANGED_NEW]"), "缺少删除多余约束语句");
        assertTrue(anyContains(sqls, "DROP VIEW [dbo].[V_EXTRA]"), "缺少删除多余视图语句");
    }

    @Test
    void emptySelectionCategoriesShouldSkipThatCategory() {
        SchemaSelection.TableSelection tableSelection = new SchemaSelection.TableSelection("dbo.t_changed");
        tableSelection.setColumns(Set.of());
        tableSelection.setIndexes(Set.of());
        tableSelection.setConstraints(Set.of());
        SchemaSelection selection = new SchemaSelection();
        selection.setTables(List.of(tableSelection));

        List<String> sqls = sqls(service.planStatements(schemaDiff(), selection, DbType.SQLSERVER));
        assertTrue(sqls.stream().noneMatch(sql -> sql.contains("T_MISSING")), "未选中的表不应生成语句");
        assertTrue(sqls.stream().noneMatch(sql -> sql.contains("T_EXTRA")), "未选中的表不应生成语句");
        assertTrue(sqls.stream().noneMatch(sql -> sql.contains("ALTER COLUMN [ID]")), "columns 空集不应处理列");
        assertTrue(sqls.stream().noneMatch(sql -> sql.contains("IX_CHANGED_OLD")), "indexes 空集不应处理索引");
        assertTrue(sqls.stream().noneMatch(sql -> sql.contains("UQ_CHANGED_OLD")), "constraints 空集不应处理约束");
    }

    @Test
    void emptyTableListMeansAllTables() {
        SchemaSelection selection = new SchemaSelection();
        selection.setTables(new ArrayList<>());
        List<String> sqls = sqls(service.planStatements(schemaDiff(), selection, DbType.SQLSERVER));
        assertTrue(anyContains(sqls, "CREATE TABLE [dbo].[T_MISSING]"), "空表清单应视为全部表");
    }

    @Test
    void disallowBreakingShouldSkipDestructiveChangesWithWarnings() {
        SchemaSelection selection = new SchemaSelection();
        selection.setAllowBreaking(false);
        List<String> sqls = sqls(service.planStatements(schemaDiff(), selection, DbType.SQLSERVER));
        SchemaScriptService.ScriptSummary summary = service.summarize(schemaDiff(), selection, DbType.SQLSERVER);

        assertFalse(sqls.stream().anyMatch(sql -> sql.contains("DROP ")), "未允许破坏性变更时不应出现 DROP");
        assertTrue(sqls.stream().noneMatch(sql -> sql.contains("ALTER COLUMN [ID]")),
                "未允许破坏性变更时应跳过 breaking 列修改");
        assertTrue(anyContains(sqls, "CREATE TABLE [dbo].[T_MISSING]"), "新增类语句仍应生成");
        assertFalse(summary.warnings().isEmpty(), "被跳过的变更必须写入 warning");
        assertTrue(summary.warnings().stream().anyMatch(text -> text.contains("破坏性")),
                "warning 应说明破坏性变更被跳过：" + summary.warnings());
    }

    @Test
    void modifiedConstraintRebuildOnlyNeedsAllowBreaking() {
        List<TableDiff> tables = new ArrayList<>();
        ConstraintDef current = ConstraintDef.builder().name("CK_T_STATUS").type(ConstraintType.CHECK)
                .expression("([STATUS] IN ('OLD'))").build();
        ConstraintDef expected = ConstraintDef.builder().name("CK_T_STATUS").type(ConstraintType.CHECK)
                .expression("([STATUS] IN ('NEW'))").build();
        tables.add(TableDiff.builder().schema("dbo").name("T_CONSTRAINT").tableType("TABLE")
                .change(ChangeType.MODIFIED).oldRowCount(1).newRowCount(1)
                .constraints(List.of(ConstraintDiff.builder().name("CK_T_STATUS")
                        .type(ConstraintType.CHECK).change(ChangeType.MODIFIED)
                        .oldConstraint(expected).newConstraint(current).selected(true).build()))
                .selected(true).build());
        SchemaDiff diff = SchemaDiff.builder().id("probe-constraint")
                .tables(tables).warnings(new ArrayList<>()).build();

        // 默认配置：允许删除对象=关闭，允许破坏性变更=开启（界面默认）
        SchemaSelection selection = new SchemaSelection();
        List<String> sqls = sqls(service.planStatements(diff, selection, DbType.SQLSERVER));

        assertTrue(anyContains(sqls, "DROP CONSTRAINT [CK_T_STATUS]"),
                "MODIFIED 约束应先删除待升级库定义：" + sqls);
        assertTrue(anyContains(sqls, "ADD CONSTRAINT [CK_T_STATUS]"),
                "MODIFIED 约束应按基准库定义补建：" + sqls);
        assertEquals(2, sqls.size(), "应恰好生成 DROP + ADD 两条语句：" + sqls);
    }

    @Test
    void modifiedConstraintRebuildIsSkippedWithoutAllowBreaking() {
        List<TableDiff> tables = new ArrayList<>();
        ConstraintDef current = ConstraintDef.builder().name("CK_T_STATUS").type(ConstraintType.CHECK)
                .expression("([STATUS] IN ('OLD'))").build();
        ConstraintDef expected = ConstraintDef.builder().name("CK_T_STATUS").type(ConstraintType.CHECK)
                .expression("([STATUS] IN ('NEW'))").build();
        tables.add(TableDiff.builder().schema("dbo").name("T_CONSTRAINT").tableType("TABLE")
                .change(ChangeType.MODIFIED).oldRowCount(1).newRowCount(1)
                .constraints(List.of(ConstraintDiff.builder().name("CK_T_STATUS")
                        .type(ConstraintType.CHECK).change(ChangeType.MODIFIED)
                        .oldConstraint(expected).newConstraint(current).selected(true).build()))
                .selected(true).build());
        SchemaDiff diff = SchemaDiff.builder().id("probe-constraint")
                .tables(tables).warnings(new ArrayList<>()).build();

        SchemaSelection selection = new SchemaSelection();
        selection.setAllowBreaking(false);
        List<String> sqls = sqls(service.planStatements(diff, selection, DbType.SQLSERVER));
        SchemaScriptService.ScriptSummary summary = service.summarize(diff, selection, DbType.SQLSERVER);

        assertTrue(sqls.isEmpty(), "未允许破坏性变更时不应生成重建语句：" + sqls);
        assertTrue(summary.warnings().stream().anyMatch(text -> text.contains("破坏性")),
                "warning 应说明被破坏性变更开关跳过：" + summary.warnings());
    }

    @Test
    void summarizeShouldCountStatementsAndHighRisk() {        SchemaScriptService.ScriptSummary summary = service.summarize(schemaDiff(), new SchemaSelection(),
                DbType.SQLSERVER);
        assertTrue(summary.statementCount() > 0, "语句数应大于 0");
        assertTrue(summary.highRiskCount() >= 1, "类型收窄的修改列属于 HIGH 风险");
        assertTrue(summary.tableCount() >= 4, "应覆盖缺失表、多余表、变更表与视图");
    }

    @Test
    void buildScriptShouldReturnRenderableSqlScript() {
        SqlScript script = service.buildScript(schemaDiff(), new SchemaSelection(), DbType.SQLSERVER,
                "scc_2", "scc");

        assertNotNull(script);
        assertEquals(SqlScript.Kind.SCHEMA, script.getKind());
        assertEquals(SqlScript.Dialect.SQLSERVER, script.getDialect());
        assertEquals("scc_2", script.getTargetDatabase());
        assertEquals("scc", script.getSourceDatabase());
        assertFalse(script.getStatements().isEmpty(), "脚本应包含语句");
        String text = script.renderScript();
        assertNotNull(text);
        assertTrue(text.contains("CREATE TABLE"), "渲染文本应包含 DDL：" + text);
    }
}
