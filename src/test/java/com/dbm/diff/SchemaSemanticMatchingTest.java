package com.dbm.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.dbm.domain.ChangeType;
import com.dbm.domain.ColumnDef;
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
import com.dbm.service.ProgressSink;

/**
 * 验证索引 / 约束的「先按名称、再按语义签名」匹配策略。
 *
 * <p>背景：SQL Server 的 PK / DEFAULT 约束与主键索引常由系统自动命名，两个库中
 * 名字不同但定义完全一致（{@code PK__表名__随机哈希}）。若只按名称匹配，会产出
 * 大量虚假的 ADDED/REMOVED 与 breaking，需要按语义签名归并为 UNCHANGED。</p>
 */
class SchemaSemanticMatchingTest {

    private final SchemaDiffService service = new SchemaDiffService();

    @Test
    @DisplayName("不同名但语义相同：索引/约束归并为 UNCHANGED，不产生 ADDED/REMOVED 与 breaking")
    void differentNameSameSemanticsIsUnchanged() {
        SchemaSnapshot oldSnapshot = snapshot(table("dbo", "SEM",
                List.of(col("ID"), col("A"), col("B"), col("C"), col("D"), col("E")),
                List.of(
                        index("PK__SEM__OLD", true, true, true, ic("ID")),
                        index("IX_RENAME_OLD", false, false, false, ic("A")),
                        index("IX_SAMENAME", false, false, false, ic("B")),
                        index("IX_OLDONLY", false, false, false, ic("D"))),
                List.of(
                        constraint("PK__SEM__OLD", ConstraintType.PRIMARY_KEY, List.of("ID"), null),
                        constraint("DF__SEM__A__OLD", ConstraintType.DEFAULT, List.of("A"), "(0)"),
                        constraint("CK_SAME", ConstraintType.CHECK, List.of("A"), "A > 0"),
                        constraint("UQ_OLDONLY", ConstraintType.UNIQUE, List.of("D"), null))));
        SchemaSnapshot newSnapshot = snapshot(table("dbo", "SEM",
                List.of(col("ID"), col("A"), col("B"), col("C"), col("D"), col("E")),
                List.of(
                        index("PK__SEM__NEW", true, true, true, ic("ID")),
                        index("IX_RENAME_NEW", false, false, false, ic("A")),
                        index("IX_SAMENAME", false, false, false, ic("C")),
                        index("IX_NEWONLY", false, false, false, ic("E"))),
                List.of(
                        constraint("PK__SEM__NEW", ConstraintType.PRIMARY_KEY, List.of("ID"), null),
                        constraint("DF__SEM__A__NEW", ConstraintType.DEFAULT, List.of("A"), "(0)"),
                        constraint("CK_SAME", ConstraintType.CHECK, List.of("A"), "A > 1"),
                        constraint("UQ_NEWONLY", ConstraintType.UNIQUE, List.of("E"), null))));

        SchemaDiff diff = service.compare(oldSnapshot, newSnapshot, ProgressSink.NOOP);
        TableDiff sem = table(diff, "dbo", "SEM");

        // 不同名同义：主键索引与主键约束都归并为 UNCHANGED（名字取新库名字）
        IndexDiff pkIndex = index(sem, "PK__SEM__NEW");
        assertEquals(ChangeType.UNCHANGED, pkIndex.getChange());
        assertTrue(pkIndex.getFieldChanges().isEmpty());
        assertNotNull(pkIndex.getOldIndex());
        assertNotNull(pkIndex.getNewIndex());
        assertEquals(ChangeType.UNCHANGED, constraint(sem, "PK__SEM__NEW").getChange());
        assertEquals(ChangeType.UNCHANGED, constraint(sem, "DF__SEM__A__NEW").getChange());
        // 改名但语义相同的普通索引同样归并为 UNCHANGED
        assertEquals(ChangeType.UNCHANGED, index(sem, "IX_RENAME_NEW").getChange());
        // 旧名字不应作为独立对象残留
        assertNull(indexOrNull(sem, "PK__SEM__OLD"));
        assertNull(indexOrNull(sem, "IX_RENAME_OLD"));

        // 同名不同义：仍然输出 MODIFIED
        IndexDiff sameName = index(sem, "IX_SAMENAME");
        assertEquals(ChangeType.MODIFIED, sameName.getChange());
        assertTrue(sameName.getFieldChanges().stream().anyMatch(f -> "columns".equals(f.getField())));
        ConstraintDiff ck = constraint(sem, "CK_SAME");
        assertEquals(ChangeType.MODIFIED, ck.getChange());
        assertTrue(ck.getFieldChanges().stream().anyMatch(f -> "expression".equals(f.getField())));

        // 不同名不同义：才输出 ADDED / REMOVED
        assertEquals(ChangeType.REMOVED, index(sem, "IX_OLDONLY").getChange());
        assertEquals(ChangeType.ADDED, index(sem, "IX_NEWONLY").getChange());
        assertEquals(ChangeType.REMOVED, constraint(sem, "UQ_OLDONLY").getChange());
        assertEquals(ChangeType.ADDED, constraint(sem, "UQ_NEWONLY").getChange());

        DiffSummary summary = diff.getSummary();
        assertEquals(1, summary.getTablesModified());
        assertEquals(1, summary.getIndexesAdded());
        assertEquals(1, summary.getIndexesRemoved());
        assertEquals(1, summary.getIndexesModified());
        assertEquals(1, summary.getConstraintsAdded());
        assertEquals(1, summary.getConstraintsRemoved());
        assertEquals(1, summary.getConstraintsModified());
        // 语义相同的主键没有被删除，因此不应有任何 breaking
        assertEquals(0, summary.getBreakingChanges());
        assertFalse(sem.getColumns().stream().anyMatch(c -> c.getChange().isChange()));
    }

    @Test
    @DisplayName("同名但被真实修改的主键索引：保持 MODIFIED 且保留 breaking 语义")
    void sameNamePrimaryIndexChangeStaysModified() {
        SchemaSnapshot oldSnapshot = snapshot(table("dbo", "PKCHG",
                List.of(col("ID"), col("ID2")),
                List.of(index("PK_MAIN", true, true, true, ic("ID"))),
                List.of(constraint("PK_MAIN", ConstraintType.PRIMARY_KEY, List.of("ID"), null))));
        SchemaSnapshot newSnapshot = snapshot(table("dbo", "PKCHG",
                List.of(col("ID"), col("ID2")),
                List.of(index("PK_MAIN", true, true, true, ic("ID2"))),
                List.of(constraint("PK_MAIN", ConstraintType.PRIMARY_KEY, List.of("ID2"), null))));

        SchemaDiff diff = service.compare(oldSnapshot, newSnapshot, ProgressSink.NOOP);
        TableDiff pk = table(diff, "dbo", "PKCHG");

        IndexDiff index = index(pk, "PK_MAIN");
        assertEquals(ChangeType.MODIFIED, index.getChange());
        FieldChange columns = index.getFieldChanges().stream()
                .filter(f -> "columns".equals(f.getField()))
                .findFirst()
                .orElseThrow();
        assertTrue(columns.isBreaking(), "主键索引列变化应保留 breaking");

        ConstraintDiff constraint = constraint(pk, "PK_MAIN");
        assertEquals(ChangeType.MODIFIED, constraint.getChange());
        assertTrue(constraint.getFieldChanges().stream().anyMatch(f -> "columns".equals(f.getField())));
        assertEquals(1, diff.getSummary().getIndexesModified());
        assertEquals(1, diff.getSummary().getConstraintsModified());
        assertEquals(0, diff.getSummary().getIndexesAdded() + diff.getSummary().getIndexesRemoved());
        assertEquals(0, diff.getSummary().getConstraintsAdded() + diff.getSummary().getConstraintsRemoved());
    }

    @Test
    @DisplayName("系统名在两库间被不同列复用：先名称+语义匹配，不得错配成 MODIFIED/ADDED/REMOVED")
    void recycledSystemNamesDoNotProduceNoise() {
        SchemaSnapshot oldSnapshot = snapshot(table("dbo", "RCL",
                List.of(col("A"), col("B"), col("C"), col("D"), col("ID")),
                List.of(
                        index("IX__SYS1", false, false, false, ic("C")),
                        index("IX__SYS2", false, false, false, ic("D"))),
                List.of(
                        constraint("DF__RCL__C1", ConstraintType.DEFAULT, List.of("A"), "(0)"),
                        constraint("DF__RCL__C2", ConstraintType.DEFAULT, List.of("B"), "(1)"),
                        constraint("DF__RCL__C3", ConstraintType.DEFAULT, List.of("C"), "(2)"))));
        SchemaSnapshot newSnapshot = snapshot(table("dbo", "RCL",
                List.of(col("A"), col("B"), col("C"), col("D"), col("ID")),
                List.of(
                        index("IX__SYS1", false, false, false, ic("D")),
                        index("IX__SYS2", false, false, false, ic("C"))),
                List.of(
                        constraint("DF__RCL__C1", ConstraintType.DEFAULT, List.of("B"), "(1)"),
                        constraint("DF__RCL__C2", ConstraintType.DEFAULT, List.of("C"), "(2)"),
                        constraint("DF__RCL__C3", ConstraintType.DEFAULT, List.of("A"), "(0)"))));

        SchemaDiff diff = service.compare(oldSnapshot, newSnapshot, ProgressSink.NOOP);
        TableDiff rcl = table(diff, "dbo", "RCL");

        // 索引：名字被另一列复用，但语义配对成功 → 全部 UNCHANGED，且名字取新库名字
        assertEquals(ChangeType.UNCHANGED, index(rcl, "IX__SYS1").getChange());
        assertEquals(ChangeType.UNCHANGED, index(rcl, "IX__SYS2").getChange());
        assertTrue(index(rcl, "IX__SYS1").getFieldChanges().isEmpty());
        // 约束：同样的复用场景
        assertEquals(ChangeType.UNCHANGED, constraint(rcl, "DF__RCL__C1").getChange());
        assertEquals(ChangeType.UNCHANGED, constraint(rcl, "DF__RCL__C2").getChange());
        assertEquals(ChangeType.UNCHANGED, constraint(rcl, "DF__RCL__C3").getChange());
        assertTrue(constraint(rcl, "DF__RCL__C1").getFieldChanges().isEmpty());

        DiffSummary summary = diff.getSummary();
        assertEquals(0, summary.getTablesModified());
        assertEquals(1, summary.getTablesUnchanged());
        assertEquals(0, summary.getIndexesAdded() + summary.getIndexesRemoved() + summary.getIndexesModified());
        assertEquals(0, summary.getConstraintsAdded() + summary.getConstraintsRemoved()
                + summary.getConstraintsModified());
        assertEquals(0, summary.getBreakingChanges());
        assertEquals(ChangeType.UNCHANGED, rcl.getChange());
    }

    @Test
    @DisplayName("视图定义仅空白/换行/大小写不同：视为 UNCHANGED，不误报 definition 变更")
    void viewDefinitionFormattingOnlyIsUnchanged() {
        TableDef oldView = TableDef.builder()
                .schema("dbo").name("V_WS").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("A"))))
                .definition(new ArrayList<>(List.of("CREATE VIEW V_WS (A) AS\r\n\tSELECT A", "  FROM T")))
                .build();
        TableDef newView = TableDef.builder()
                .schema("dbo").name("V_WS").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("A"))))
                .definition(new ArrayList<>(List.of("create view v_ws (a) as", "select a from t")))
                .build();

        SchemaDiff diff = service.compare(snapshot(oldView), snapshot(newView), ProgressSink.NOOP);
        TableDiff view = table(diff, "dbo", "V_WS");
        assertEquals(ChangeType.UNCHANGED, view.getChange());
        assertTrue(view.getTableChanges().isEmpty(), "格式差异不应产生 tableChanges");
        assertEquals(1, diff.getSummary().getTablesUnchanged());
        assertEquals(0, diff.getSummary().getTablesModified());
    }

    @Test
    @DisplayName("视图定义仅头部视图名写法不同（架构前缀/方括号/空白）：视为 UNCHANGED")
    void viewDefinitionHeaderNameStyleOnlyIsUnchanged() {
        TableDef oldView = TableDef.builder()
                .schema("dbo").name("V_HDR").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("A"))))
                .definition(new ArrayList<>(List.of(
                        "CREATE VIEW V_HDR (A) AS\nSELECT A FROM T;")))
                .build();
        TableDef newView = TableDef.builder()
                .schema("dbo").name("V_HDR").tableType("VIEW")
                .columns(new ArrayList<>(List.of(col("A"))))
                .definition(new ArrayList<>(List.of(
                        "CREATE   VIEW [dbo].[V_HDR] (A) AS\nSELECT A FROM T")))
                .build();

        SchemaDiff diff = service.compare(snapshot(oldView), snapshot(newView), ProgressSink.NOOP);
        TableDiff view = table(diff, "dbo", "V_HDR");
        assertEquals(ChangeType.UNCHANGED, view.getChange(), "头部视图名写法差异不应算变更");
        assertTrue(view.getTableChanges().isEmpty());
    }

    // ------------------------------------------------------------------ 构造辅助

    private static SchemaSnapshot snapshot(TableDef... tables) {
        return SchemaSnapshot.builder()
                .id("snap-probe")
                .profileId("p1")
                .profileName("probe")
                .dbType(com.dbm.domain.DbType.SQLSERVER)
                .databaseName("db")
                .capturedAt(Instant.now())
                .durationMs(0)
                .tables(new ArrayList<>(List.of(tables)))
                .build();
    }

    private static TableDef table(String schema, String name, List<ColumnDef> columns,
            List<IndexDef> indexes, List<ConstraintDef> constraints) {
        return TableDef.builder()
                .schema(schema)
                .name(name)
                .tableType("TABLE")
                .columns(columns)
                .indexes(indexes)
                .constraints(constraints)
                .build();
    }

    private static ColumnDef col(String name) {
        return ColumnDef.builder()
                .name(name)
                .dataType("INTEGER")
                .rawType("int")
                .nullable(true)
                .build();
    }

    private static IndexColumn ic(String name) {
        return IndexColumn.builder().name(name).build();
    }

    private static IndexDef index(String name, boolean primary, boolean unique, boolean clustered,
            IndexColumn... columns) {
        return IndexDef.builder()
                .name(name)
                .primary(primary)
                .unique(unique)
                .clustered(clustered)
                .method("BTREE")
                .columns(new ArrayList<>(List.of(columns)))
                .build();
    }

    private static ConstraintDef constraint(String name, ConstraintType type, List<String> columns,
            String expression) {
        return ConstraintDef.builder()
                .name(name)
                .type(type)
                .columns(new ArrayList<>(columns))
                .expression(expression)
                .build();
    }

    private static TableDiff table(SchemaDiff diff, String schema, String name) {
        TableDiff table = diff.table(schema + "." + name);
        assertNotNull(table, "缺少表 " + schema + "." + name);
        return table;
    }

    private static IndexDiff index(TableDiff table, String name) {
        for (IndexDiff candidate : table.getIndexes()) {
            if (name.equalsIgnoreCase(candidate.getName())) {
                return candidate;
            }
        }
        throw new AssertionError("缺少索引 " + name);
    }

    private static IndexDiff indexOrNull(TableDiff table, String name) {
        for (IndexDiff candidate : table.getIndexes()) {
            if (name.equalsIgnoreCase(candidate.getName())) {
                return candidate;
            }
        }
        return null;
    }

    private static ConstraintDiff constraint(TableDiff table, String name) {
        for (ConstraintDiff candidate : table.getConstraints()) {
            if (name.equalsIgnoreCase(candidate.getName())) {
                return candidate;
            }
        }
        throw new AssertionError("缺少约束 " + name);
    }
}
