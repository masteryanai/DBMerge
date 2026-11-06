package com.dbm.ddl;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.ConflictDecision;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.RowChangeType;
import com.dbm.domain.RowDiff;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.UniqueKeyConflict;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #9：唯一键裁决对数据脚本的改写（无需数据库，走 previewRows 回退路径）。 */
class DataScriptServiceImplConflictTest {

    private final DataScriptServiceImpl service = new DataScriptServiceImpl(new DbMergeProperties(), null);

    private static DataSelection insertsOnly() {
        DataSelection selection = new DataSelection();
        selection.setIncludeInserts(true);
        selection.setIncludeUpdates(false);
        selection.setIncludeDeletes(false);
        return selection;
    }

    private static Map<String, String> row(String id, String name, String value) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("ID", id);
        values.put("NAME", name);
        values.put("VALUE", value);
        return values;
    }

    private static TableDataDiff table() {
        return table(null);
    }

    private static TableDataDiff table(String uniqueFilter) {
        UniqueKeyConflict conflict = UniqueKeyConflict.builder()
                .indexName("UX_NAME")
                .filter(uniqueFilter)
                .columns(List.of("NAME"))
                .conflictRows(1)
                .sampleKey("A")
                .keys(new ArrayList<>(List.of("A")))
                .build();
        RowDiff insert = RowDiff.builder()
                .change(RowChangeType.INSERT)
                .keyColumns(List.of("ID"))
                .keyValues(List.of("7"))
                .oldRow(row("7", "A", "x"))
                .build();
        return TableDataDiff.builder()
                .schema("dbo")
                .name("T")
                .tableType("TABLE")
                .keyColumns(List.of("ID"))
                .hasKey(true)
                .inserted(1)
                .selected(true)
                .conflicts(new ArrayList<>(List.of(conflict)))
                .previewRows(new ArrayList<>(List.of(insert)))
                .build();
    }

    private static DataDiff diff(TableDataDiff table) {
        return DataDiff.builder().id("ddtest").tables(new ArrayList<>(List.of(table))).build();
    }

    private static ConflictDecision decision(String mode, String keyValue) {
        return ConflictDecision.builder()
                .table("dbo.T")
                .indexName("UX_NAME")
                .columns(List.of("NAME"))
                .keyValue(keyValue)
                .mode(mode)
                .build();
    }

    @Test
    void updateByUkRewritesInsertIntoUpdateWithoutKeyColumns() {
        SqlScript script = service.buildScript(diff(table()), insertsOnly(), DbType.SQLSERVER,
                "TARGET", "BASELINE", List.of(decision(ConflictDecision.MODE_UPDATE_BY_UK, "A")));

        assertThat(script.getStatements()).hasSize(1);
        SqlStatement statement = script.getStatements().get(0);
        assertThat(statement.getKind()).isEqualTo(SqlStatement.Kind.UPDATE);
        assertThat(statement.getSql()).startsWith("UPDATE [dbo].[T] SET ");
        assertThat(statement.getSql()).contains("[VALUE] = 'x'");
        assertThat(statement.getSql()).doesNotContain("[ID] =");
        assertThat(statement.getSql()).contains("WHERE [NAME] = 'A'");
        assertThat(statement.getDescription()).contains("唯一键裁决");
    }

    @Test
    void remapPkEmitsDeleteAndIdentityInsertSequence() {
        SqlScript script = service.buildScript(diff(table()), insertsOnly(), DbType.SQLSERVER,
                "TARGET", "BASELINE", List.of(decision(ConflictDecision.MODE_REMAP_PK, ConflictDecision.KEY_ANY)));

        assertThat(script.getStatements()).hasSize(4);
        assertThat(script.getStatements().get(0).getKind()).isEqualTo(SqlStatement.Kind.DELETE);
        assertThat(script.getStatements().get(0).getSql()).startsWith("DELETE FROM [dbo].[T] WHERE [NAME] = 'A'");
        assertThat(script.getStatements().get(1).getSql()).isEqualTo("SET IDENTITY_INSERT [dbo].[T] ON");
        assertThat(script.getStatements().get(2).getKind()).isEqualTo(SqlStatement.Kind.INSERT);
        assertThat(script.getStatements().get(2).getSql()).contains("[ID]").contains("'7'");
        assertThat(script.getStatements().get(3).getSql()).isEqualTo("SET IDENTITY_INSERT [dbo].[T] OFF");
    }

    @Test
    void undecidedConflictRowIsSkippedWithWarning() {
        // 非空裁决列表（针对别的表）让服务进入“冲突识别”模式；本行键值在冲突样例里 -> 跳过
        ConflictDecision other = ConflictDecision.builder()
                .table("dbo.OTHER").indexName("UX_OTHER").keyValue(ConflictDecision.KEY_ANY)
                .mode(ConflictDecision.MODE_UPDATE_BY_UK).build();
        SqlScript script = service.buildScript(diff(table()), insertsOnly(), DbType.SQLSERVER,
                "TARGET", "BASELINE", List.of(other));

        assertThat(script.getStatements()).isEmpty();
        assertThat(script.getWarnings()).anyMatch(w -> w.contains("尚未裁决"));
    }

    @Test
    void filteredUniqueIndexAddsFilterPredicate() {
        SqlScript script = service.buildScript(diff(table("([PARENT] IS NULL)")), insertsOnly(), DbType.SQLSERVER,
                "TARGET", "BASELINE",
                List.of(decision(ConflictDecision.MODE_UPDATE_BY_UK, ConflictDecision.KEY_ANY)));

        assertThat(script.getStatements()).hasSize(1);
        assertThat(script.getStatements().get(0).getSql())
                .contains("WHERE [NAME] = 'A' AND ([PARENT] IS NULL)");
    }

    @Test
    void withoutDecisionsBehaviorIsUnchanged() {
        SqlScript script = service.buildScript(diff(table()), insertsOnly(), DbType.SQLSERVER, "TARGET", "BASELINE");

        assertThat(script.getStatements()).hasSize(1);
        assertThat(script.getStatements().get(0).getKind()).isEqualTo(SqlStatement.Kind.INSERT);
    }

}



