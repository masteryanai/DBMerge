package com.dbm.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.dbm.domain.ChangeType;
import com.dbm.domain.ColumnDef;
import com.dbm.domain.ColumnDiff;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintDiff;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DiffSummary;
import com.dbm.domain.FieldChange;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.IndexDiff;
import com.dbm.domain.SchemaDiff;
import com.dbm.domain.SchemaSnapshot;
import com.dbm.domain.TableDef;
import com.dbm.domain.TableDiff;

/**
 * {@link SchemaDiffService} 的单元测试：使用内存构造的新旧快照覆盖
 * 表/视图的增删改、列逐字段比较与 breaking 规则、索引与约束比较、
 * 表级变化（注释 / TABLE↔VIEW / 视图定义）以及 DiffSummary 的计数。
 */
class SchemaDiffServiceTest {

    private final SchemaDiffService service = new SchemaDiffService();

    // ------------------------------------------------------------------ 测试用例

    @Test
    @DisplayName("表集合：新增 / 删除 / 修改 / 未变化 + schema 大小写不敏感")
    void tableSetAndChangeTypes() {
        SchemaDiff diff = compare(buildOld(), buildNew());

        assertEquals(7, diff.getTables().size());
        assertEquals(ChangeType.UNCHANGED, table(diff, "dbo", "SAME").getChange());
        assertEquals(ChangeType.MODIFIED, table(diff, "dbo", "CHG").getChange());
        assertEquals(ChangeType.REMOVED, table(diff, "dbo", "REMOVED").getChange());
        assertEquals(ChangeType.ADDED, table(diff, "dbo", "ADDED").getChange());
        assertEquals(ChangeType.MODIFIED, table(diff, "dbo", "MYVIEW").getChange());
        assertEquals(ChangeType.ADDED, table(diff, "dbo", "NEWVIEW").getChange());
        assertEquals(ChangeType.MODIFIED, table(diff, "dbo", "SWAP").getChange());

        // 表 key 大小写不敏感
        assertNotNull(diff.table("DBO.SAME"));
        assertNotNull(diff.table("dbo.same"));
        assertNull(diff.table("dbo.NOT_EXISTS"));
    }

    @Test
    @DisplayName("summary：表/列/索引/约束计数与 breakingChanges")
    void summaryCounts() {
        SchemaDiff diff = compare(buildOld(), buildNew());
        DiffSummary summary = diff.getSummary();
        assertEquals(7, summary.getTablesCompared());
        assertEquals(2, summary.getTablesAdded());
        assertEquals(1, summary.getTablesRemoved());
        assertEquals(3, summary.getTablesModified());
        assertEquals(1, summary.getTablesUnchanged());

        assertEquals(1, summary.getColumnsAdded());
        assertEquals(1, summary.getColumnsRemoved());
        assertEquals(12, summary.getColumnsModified());

        assertEquals(1, summary.getIndexesAdded());
        assertEquals(1, summary.getIndexesRemoved());
        assertEquals(1, summary.getIndexesModified());

        assertEquals(1, summary.getConstraintsAdded());
        assertEquals(2, summary.getConstraintsRemoved());
        assertEquals(2, summary.getConstraintsModified());

        assertEquals(17, summary.getBreakingChanges());
        assertEquals(28, summary.totalChanges());
        assertTrue(summary.hasChanges());
    }

    @Test
    @DisplayName("列比较：逐字段 FieldChange 与 breaking 规则")
    void columnFieldChangesAndBreakingRules() {
        SchemaDiff diff = compare(buildOld(), buildNew());
        TableDiff chg = table(diff, "dbo", "CHG");

        // rawType + nullable 变化：两个 breaking 字段
        ColumnDiff mod = column(chg, "MOD");
        assertEquals(ChangeType.MODIFIED, mod.getChange());
        assertEquals(4, mod.getFieldChanges().size());
        assertField(mod, "dataType", true);
        assertField(mod, "rawType", true);
        assertField(mod, "nullable", true);

        // 变长：rawType 变化 + 长度缩小 breaking
        ColumnDiff shrink = column(chg, "SHRINK");
        assertField(shrink, "rawType", true);
        assertField(shrink, "length", true);

        // 长度放大本身不是 breaking，但 rawType 变化是
        ColumnDiff grow = column(chg, "GROW");
        assertEquals(200, grow.getOldColumn().getLength());
        assertEquals(400, grow.getNewColumn().getLength());
        assertField(grow, "rawType", true);
        assertField(grow, "length", false);

        // 同一类型族内的 dataType 变化不 breaking，但 rawType 变化 breaking
        ColumnDiff typeInt = column(chg, "TYPEINT");
        assertField(typeInt, "dataType", false);
        assertField(typeInt, "rawType", true);

        // 跨类型族变化 breaking（dataType 与 rawType 各一个）
        ColumnDiff fam = column(chg, "FAM");
        assertField(fam, "dataType", true);
        assertField(fam, "rawType", true);

        // 默认值 / 排序规则 / 注释 / 扩展属性都不是 breaking
        assertField(column(chg, "DEF"), "defaultValue", false);
        assertField(column(chg, "COLL"), "collation", false);
        assertField(column(chg, "CMT"), "comment", false);
        assertField(column(chg, "EXTRA"), "extra", false);

        // identity / computed / generatedExpression 变化 breaking
        assertField(column(chg, "IDENT"), "identity", true);
        ColumnDiff comp = column(chg, "COMP");
        assertField(comp, "computed", true);
        assertField(comp, "generatedExpression", true);

        // 删除列 breaking（drop 字段），新增列不 breaking
        ColumnDiff gone = column(chg, "GONE");
        assertEquals(ChangeType.REMOVED, gone.getChange());
        assertField(gone, "drop", true);
        ColumnDiff newCol = column(chg, "NEWCOL");
        assertEquals(ChangeType.ADDED, newCol.getChange());
        assertTrue(newCol.getFieldChanges().isEmpty());

        // 视图列只比较名称与 rawType，缺失列视为差异
        TableDiff view = table(diff, "dbo", "MYVIEW");
        ColumnDiff viewCol = column(view, "NAME");
        assertEquals(ChangeType.MODIFIED, viewCol.getChange());
        assertField(viewCol, "rawType", false);
    }

    @Test
    @DisplayName("索引比较：字段变化 / 新增 / 删除 / 主键删除 breaking")
    void indexComparison() {
        SchemaDiff diff = compare(buildOld(), buildNew());
        TableDiff chg = table(diff, "dbo", "CHG");

        IndexDiff ixMod = index(chg, "IX_MOD");
        assertEquals(ChangeType.MODIFIED, ixMod.getChange());
        assertTrue(ixMod.getFieldChanges().stream().anyMatch(f -> "method".equals(f.getField())));
        assertTrue(ixMod.getFieldChanges().stream().anyMatch(f -> "filter".equals(f.getField())));
        assertFalse(anyBreaking(ixMod.getFieldChanges()));

        assertEquals(ChangeType.REMOVED, index(chg, "IX_GONE").getChange());
        assertFalse(anyBreaking(index(chg, "IX_GONE").getFieldChanges()));
        assertEquals(ChangeType.ADDED, index(chg, "IX_NEW").getChange());

        // 单独验证：删除主键索引是 breaking，删除普通索引不是
        SchemaDiff pkDiff = compare(snapshot(table("dbo", "T", "TABLE", List.of(col("ID", "int", false)),
                        List.of(index("PK_T", true, true, "ID")), List.of(constraint("PK_T", ConstraintType.PRIMARY_KEY, "ID")))),
                snapshot(table("dbo", "T", "TABLE", List.of(col("ID", "int", false)),
                        List.of(), List.of())));
        TableDiff pkTable = table(pkDiff, "dbo", "T");
        assertTrue(pkTable.getTableChanges().isEmpty());
        assertTrue(pkTable.getColumns().stream().noneMatch(ColumnDiff::hasBreakingChange));
        assertEquals(ChangeType.REMOVED, index(pkTable, "PK_T").getChange());
        assertEquals(ChangeType.REMOVED, constraint(pkTable, "PK_T").getChange());
        // 删除主键索引 / 主键约束都计入 summary.breakingChanges
        assertEquals(2, pkDiff.getSummary().getBreakingChanges());
    }

    @Test
    @DisplayName("约束比较：表达式 / onDelete / 新增 / 删除")
    void constraintComparison() {
        SchemaDiff diff = compare(buildOld(), buildNew());
        TableDiff chg = table(diff, "dbo", "CHG");

        ConstraintDiff ck = constraint(chg, "CK_CHG");
        assertEquals(ChangeType.MODIFIED, ck.getChange());
        assertFalse(anyBreaking(ck.getFieldChanges()));
        assertTrue(ck.getFieldChanges().stream().anyMatch(f -> "expression".equals(f.getField())));

        ConstraintDiff fk = constraint(chg, "FK_CHG");
        assertEquals(ChangeType.MODIFIED, fk.getChange());
        assertFalse(anyBreaking(fk.getFieldChanges()));
        assertTrue(fk.getFieldChanges().stream().anyMatch(f -> "onDelete".equals(f.getField())));

        assertEquals(ChangeType.REMOVED, constraint(chg, "UQ_GONE").getChange());
        assertEquals(ChangeType.ADDED, constraint(chg, "UQ_NEW").getChange());

        // 主键约束删除：删除动作本身不带字段级变化，但会计入 summary.breakingChanges
        ConstraintDiff pkGone = constraint(chg, "PK_CHG");
        assertEquals(ChangeType.REMOVED, pkGone.getChange());
        assertTrue(pkGone.getFieldChanges().isEmpty());
    }

    @Test
    @DisplayName("表级变化：注释 / TABLE↔VIEW / 视图定义")
    void tableLevelChanges() {
        SchemaDiff diff = compare(buildOld(), buildNew());

        TableDiff chg = table(diff, "dbo", "CHG");
        assertTrue(chg.getTableChanges().stream().anyMatch(f -> "comment".equals(f.getField())));
        assertFalse(chg.getTableChanges().stream()
                .filter(f -> "comment".equals(f.getField()))
                .anyMatch(FieldChange::isBreaking));

        TableDiff swap = table(diff, "dbo", "SWAP");
        FieldChange typeChange = chg(swap.getTableChanges(), "tableType");
        assertNotNull(typeChange);
        assertTrue(typeChange.isBreaking());
        assertEquals("TABLE", typeChange.getOldValue());
        assertEquals("VIEW", typeChange.getNewValue());

        TableDiff myView = table(diff, "dbo", "MYVIEW");
        FieldChange definition = chg(myView.getTableChanges(), "definition");
        assertNotNull(definition);
        assertFalse(definition.isBreaking());
        assertTrue(definition.getNewValue().contains("v2"));

        TableDiff addedView = table(diff, "dbo", "NEWVIEW");
        assertEquals(ChangeType.ADDED, addedView.getChange());
        assertTrue(addedView.getTableChanges().stream().anyMatch(f -> "definition".equals(f.getField())));
    }

    @Test
    @DisplayName("单侧表：整表带出列/索引/约束，删除表 breaking")
    void oneSidedTables() {
        SchemaDiff diff = compare(buildOld(), buildNew());

        TableDiff removed = table(diff, "dbo", "REMOVED");
        assertEquals(ChangeType.REMOVED, removed.getChange());
        assertTrue(removed.hasBreakingChange());
        assertEquals(2, removed.getColumns().size());
        assertTrue(removed.getColumns().stream().allMatch(c -> c.getChange() == ChangeType.REMOVED));
        assertTrue(removed.getIndexes().stream().allMatch(i -> i.getChange() == ChangeType.REMOVED));
        assertTrue(removed.getConstraints().stream().allMatch(c -> c.getChange() == ChangeType.REMOVED));

        TableDiff added = table(diff, "dbo", "ADDED");
        assertEquals(ChangeType.ADDED, added.getChange());
        assertFalse(added.hasBreakingChange());
        assertEquals(2, added.getColumns().size());
        assertTrue(added.getColumns().stream().allMatch(c -> c.getChange() == ChangeType.ADDED));
        assertTrue(added.getColumns().stream().noneMatch(ColumnDiff::hasBreakingChange));
    }

    @Test
    @DisplayName("元信息：id 前缀 / createdAt / durationMs / 快照信息透传")
    void resultMetadata() {
        SchemaDiff diff = compare(buildOld(), buildNew());
        assertTrue(diff.getId().startsWith("sd"), "id 应以 sd 开头: " + diff.getId());
        assertTrue(diff.getId().length() >= 18, "id 应为 sd+16 位十六进制: " + diff.getId());
        assertNotNull(diff.getCreatedAt());
        assertTrue(diff.getDurationMs() >= 0);
        assertEquals("p-old", diff.getOldProfileId());
        assertEquals("p-new", diff.getNewProfileId());
        assertEquals("旧库", diff.getOldProfileName());
        assertEquals("新库", diff.getNewProfileName());
        assertTrue(diff.getWarnings().isEmpty());
    }

    @Test
    @DisplayName("空快照与空参数")
    void emptyAndInvalidInput() {
        SchemaDiff empty = compare(snapshot(), snapshot());
        assertEquals(0, empty.getTables().size());
        assertEquals(0, empty.getSummary().getTablesCompared());
        assertFalse(empty.getSummary().hasChanges());

        assertFalse(empty.getSummary().hasChanges());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.compare(null, snapshot(), null));
        assertEquals("结构比对需要新旧两个快照", e.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> service.compare(snapshot(), null, null));
    }

    // ------------------------------------------------------------------ 断言辅助

    private static boolean anyBreaking(List<FieldChange> changes) {
        return changes != null && changes.stream().anyMatch(FieldChange::isBreaking);
    }

    private static void assertField(ColumnDiff diff, String field, boolean expectedBreaking) {
        FieldChange change = chg(diff.getFieldChanges(), field);
        assertNotNull(change, "列 " + diff.getName() + " 缺少字段变化: " + field);
        assertEquals(expectedBreaking, change.isBreaking(),
                "列 " + diff.getName() + " 字段 " + field + " breaking 期望 " + expectedBreaking);
    }

    private static FieldChange chg(List<FieldChange> changes, String field) {
        for (FieldChange c : changes) {
            if (Objects.equals(c.getField(), field)) {
                return c;
            }
        }
        return null;
    }

    private static TableDiff table(SchemaDiff diff, String schema, String name) {
        TableDiff t = diff.table(schema + "." + name);
        assertNotNull(t, "缺少表比对结果: " + schema + "." + name);
        return t;
    }

    private static ColumnDiff column(TableDiff table, String name) {
        for (ColumnDiff c : table.getColumns()) {
            if (c.getName().equalsIgnoreCase(name)) {
                return c;
            }
        }
        throw new AssertionError("表 " + table.key() + " 缺少列比对结果: " + name);
    }

    private static IndexDiff index(TableDiff table, String name) {
        for (IndexDiff i : table.getIndexes()) {
            if (i.getName().equalsIgnoreCase(name)) {
                return i;
            }
        }
        throw new AssertionError("表 " + table.key() + " 缺少索引比对结果: " + name);
    }

    private static ConstraintDiff constraint(TableDiff table, String name) {
        for (ConstraintDiff c : table.getConstraints()) {
            if (c.getName().equalsIgnoreCase(name)) {
                return c;
            }
        }
        throw new AssertionError("表 " + table.key() + " 缺少约束比对结果: " + name);
    }

    // ------------------------------------------------------------------ 假数据

    private SchemaDiff compare(SchemaSnapshot oldSnapshot, SchemaSnapshot newSnapshot) {
        return service.compare(oldSnapshot, newSnapshot, null);
    }

    private static SchemaSnapshot snapshot(TableDef... tables) {
        return SchemaSnapshot.builder()
                .id("snap")
                .profileId("p-old")
                .profileName("旧库")
                .dbType(com.dbm.domain.DbType.SQLSERVER)
                .databaseName("olddb")
                .capturedAt(Instant.now())
                .tables(new ArrayList<>(List.of(tables)))
                .schemas(new ArrayList<>(List.of("dbo")))
                .build();
    }

    private static SchemaSnapshot buildOld() {
        return SchemaSnapshot.builder()
                .id("snap-old")
                .profileId("p-old")
                .profileName("旧库")
                .dbType(com.dbm.domain.DbType.SQLSERVER)
                .databaseName("olddb")
                .serverVersion("16.0")
                .capturedAt(Instant.now())
                .tables(new ArrayList<>(List.of(
                        sameTable(),
                        oldChgTable(),
                        oldRemovedTable(),
                        oldView(),
                        oldSwapTable())))
                .schemas(new ArrayList<>(List.of("dbo")))
                .build();
    }

    private static SchemaSnapshot buildNew() {
        return SchemaSnapshot.builder()
                .id("snap-new")
                .profileId("p-new")
                .profileName("新库")
                .dbType(com.dbm.domain.DbType.SQLSERVER)
                .databaseName("newdb")
                .serverVersion("16.0")
                .capturedAt(Instant.now())
                .tables(new ArrayList<>(List.of(
                        sameTable(),
                        newChgTable(),
                        newAddedTable(),
                        newView(),
                        newAddedView(),
                        newSwapView())))
                .schemas(new ArrayList<>(List.of("dbo")))
                .build();
    }

    private static TableDef sameTable() {
        return table("DBO", "SAME", "TABLE",
                List.of(col("PK", "int", false), col("NAME", "varchar(50)", true)),
                List.of(index("PK_SAME", true, true, "PK")),
                List.of(constraint("PK_SAME", ConstraintType.PRIMARY_KEY, "PK")));
    }

    private static TableDef oldChgTable() {
        List<ColumnDef> columns = List.of(
                col("MOD", "int", true),
                varchar("SHRINK", 200, true),
                varchar("GROW", 200, true),
                col("TYPEINT", "int", false),
                col("FAM", "varchar(30)", true),
                colCustom("DEF", "int", false, b -> b.defaultValue("(0)")),
                col("IDENT", "int", false),
                col("COMP", "varchar(50)", true),
                colCustom("COLL", "varchar(30)", true, b -> b.collation("Latin1_CI")),
                colCustom("CMT", "varchar(30)", true, b -> b.comment("旧注释")),
                colCustom("EXTRA", "varchar(30)", true, b -> b.extra("旧扩展")),
                col("GONE", "int", true));
        List<IndexDef> indexes = List.of(
                indexDef("IX_MOD", false, false, "BTREE", "A", null),
                indexDef("IX_GONE", false, false, "BTREE", "B", null));
        List<ConstraintDef> constraints = List.of(
                constraintExpr("CK_CHG", ConstraintType.CHECK, "V", "V > 0"),
                fk("FK_CHG", "CASCADE"),
                constraint("UQ_GONE", ConstraintType.UNIQUE, "U2"),
                constraint("PK_CHG", ConstraintType.PRIMARY_KEY, "PK"));
        return TableDef.builder().schema("dbo").name("CHG").tableType("TABLE")
                .comment("旧表注释").rowCount(10L)
                .columns(new ArrayList<>(columns)).indexes(new ArrayList<>(indexes))
                .constraints(new ArrayList<>(constraints)).definition(new ArrayList<>()).build();
    }

    private static TableDef newChgTable() {
        List<ColumnDef> columns = List.of(
                col("MOD", "varchar(20)", false),
                varchar("SHRINK", 100, true),
                varchar("GROW", 400, true),
                col("TYPEINT", "bigint", false),
                col("FAM", "decimal(10,2)", true),
                colCustom("DEF", "int", false, b -> b.defaultValue("(1)")),
                colCustom("IDENT", "int", false, b -> b.identity(true)),
                colCustom("COMP", "varchar(50)", true, b -> b.computed(true).generatedExpression("([X]+1)")),
                colCustom("COLL", "varchar(30)", true, b -> b.collation("Latin2_CI")),
                colCustom("CMT", "varchar(30)", true, b -> b.comment("新注释")),
                colCustom("EXTRA", "varchar(30)", true, b -> b.extra("新扩展")),
                col("NEWCOL", "int", true));
        List<IndexDef> indexes = List.of(
                indexDef("IX_MOD", true, false, "HASH", "A", "A IS NOT NULL"),
                indexDef("IX_NEW", false, false, "BTREE", "C", null));
        List<ConstraintDef> constraints = List.of(
                constraintExpr("CK_CHG", ConstraintType.CHECK, "V", "V >= 0"),
                fk("FK_CHG", "NO ACTION"),
                constraint("UQ_NEW", ConstraintType.UNIQUE, "U"));
        return TableDef.builder().schema("dbo").name("CHG").tableType("TABLE")
                .comment("新表注释").rowCount(12L)
                .columns(new ArrayList<>(columns)).indexes(new ArrayList<>(indexes))
                .constraints(new ArrayList<>(constraints)).definition(new ArrayList<>()).build();
    }

    private static TableDef oldRemovedTable() {
        return table("dbo", "REMOVED", "TABLE",
                List.of(col("ID", "int", false), col("NAME", "varchar(10)", true)),
                List.of(index("PK_REMOVED", true, true, "ID")),
                List.of(constraint("PK_REMOVED", ConstraintType.PRIMARY_KEY, "ID")));
    }

    private static TableDef newAddedTable() {
        return table("dbo", "ADDED", "TABLE",
                List.of(col("ID", "int", false), col("VALUE", "varchar(20)", true)),
                List.of(),
                List.of(constraint("PK_ADDED", ConstraintType.PRIMARY_KEY, "ID")));
    }

    private static TableDef oldView() {
        return TableDef.builder().schema("dbo").name("MYVIEW").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("NAME", "varchar(50)", true))))
                .indexes(new ArrayList<>()).constraints(new ArrayList<>())
                .definition(new ArrayList<>(List.of("CREATE VIEW dbo.MYVIEW AS SELECT NAME FROM T -- v1")))
                .build();
    }

    private static TableDef newView() {
        return TableDef.builder().schema("dbo").name("MYVIEW").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("NAME", "varchar(100)", true))))
                .indexes(new ArrayList<>()).constraints(new ArrayList<>())
                .definition(new ArrayList<>(List.of("CREATE VIEW dbo.MYVIEW AS SELECT NAME FROM T -- v2")))
                .build();
    }

    private static TableDef newAddedView() {
        return TableDef.builder().schema("dbo").name("NEWVIEW").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("ID", "int", false))))
                .indexes(new ArrayList<>()).constraints(new ArrayList<>())
                .definition(new ArrayList<>(List.of("CREATE VIEW dbo.NEWVIEW AS SELECT ID FROM T")))
                .build();
    }

    private static TableDef oldSwapTable() {
        return table("dbo", "SWAP", "TABLE", List.of(col("ID", "int", false)),
                List.of(), List.of());
    }

    private static TableDef newSwapView() {
        return TableDef.builder().schema("dbo").name("SWAP").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("ID", "int", false))))
                .indexes(new ArrayList<>()).constraints(new ArrayList<>())
                .definition(new ArrayList<>(List.of("CREATE VIEW dbo.SWAP AS SELECT ID FROM T")))
                .build();
    }

    private static TableDef table(String schema, String name, String tableType,
                                  List<ColumnDef> columns, List<IndexDef> indexes,
                                  List<ConstraintDef> constraints) {
        return TableDef.builder().schema(schema).name(name).tableType(tableType)
                .columns(new ArrayList<>(columns)).indexes(new ArrayList<>(indexes))
                .constraints(new ArrayList<>(constraints)).definition(new ArrayList<>()).build();
    }

    private static ColumnDef col(String name, String rawType, boolean nullable) {
        return colCustom(name, rawType, nullable, b -> { });
    }

    private static ColumnDef colCustom(String name, String rawType, boolean nullable,
                                       java.util.function.Consumer<ColumnDef.ColumnDefBuilder> custom) {
        int dot = rawType.indexOf('(');
        String dataType = dot < 0 ? rawType : rawType.substring(0, dot);
        ColumnDef.ColumnDefBuilder builder = ColumnDef.builder()
                .name(name).dataType(dataType).rawType(rawType).nullable(nullable);
        if (dot > 0) {
            String args = rawType.substring(dot + 1, rawType.length() - 1);
            if (args.contains(",")) {
                String[] parts = args.split(",");
                builder.length(Integer.parseInt(parts[0].trim()))
                        .precision(Integer.parseInt(parts[0].trim()))
                        .scale(Integer.parseInt(parts[1].trim()));
            } else {
                builder.length(Integer.parseInt(args.trim()));
            }
        }
        custom.accept(builder);
        return builder.build();
    }

    private static ColumnDef varchar(String name, int length, boolean nullable) {
        return col(name, "varchar(" + length + ")", nullable);
    }

    private static IndexDef index(String name, boolean unique, boolean primary, String... columns) {
        return indexDef(name, unique, primary, "BTREE", columns.length > 0 ? columns[0] : null, null);
    }

    private static IndexDef indexDef(String name, boolean unique, boolean primary,
                                     String method, String column, String filter) {
        return IndexDef.builder().name(name).unique(unique).primary(primary).clustered(primary)
                .method(method)
                .columns(new ArrayList<>(List.of(
                        IndexColumn.builder().name(column).descending(false).included(false).build())))
                .filter(filter)
                .build();
    }

    private static ConstraintDef constraint(String name, ConstraintType type, String column) {
        return ConstraintDef.builder().name(name).type(type)
                .columns(new ArrayList<>(List.of(column))).build();
    }

    private static ConstraintDef constraintExpr(String name, ConstraintType type, String column, String expression) {
        return ConstraintDef.builder().name(name).type(type)
                .columns(new ArrayList<>(List.of(column))).expression(expression).build();
    }

    private static ConstraintDef fk(String name, String onDelete) {
        return ConstraintDef.builder().name(name).type(ConstraintType.FOREIGN_KEY)
                .columns(new ArrayList<>(List.of("FK_COL")))
                .refSchema("dbo").refTable("REF_T")
                .refColumns(new ArrayList<>(List.of("ID")))
                .onDelete(onDelete).build();
    }
}
