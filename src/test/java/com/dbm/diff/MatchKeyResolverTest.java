package com.dbm.diff;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.TableDef;

/** {@link MatchKeyResolver} 的纯函数单测：业务唯一键选择规则与主键回退。 */
class MatchKeyResolverTest {

    @Test
    void choosesBusinessKeyAndExcludesIndexContainingPrimaryKey() {
        TableDef table = table("T",
                List.of(id(false), code(false), tenant(false)),
                List.of(primary("PK_T", "ID"),
                        unique("UQ_ID_CODE", "ID", "CODE"),
                        unique("UQ_CODE", "CODE")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_BUSINESS_KEY);
        assertThat(matchKey.matchIndexName()).isEqualTo("UQ_CODE");
        assertThat(matchKey.matchColumns()).containsExactly("CODE");
        assertThat(matchKey.businessKey()).isTrue();
    }

    @Test
    void compositeKeyIsMatchedAsWhole() {
        TableDef table = table("T",
                List.of(id(false), code(false), tenant(false)),
                List.of(primary("PK_T", "ID"), unique("UQ_TENANT_CODE", "TENANT", "CODE")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_BUSINESS_KEY);
        assertThat(matchKey.matchIndexName()).isEqualTo("UQ_TENANT_CODE");
        assertThat(matchKey.matchColumns()).containsExactly("TENANT", "CODE");
    }

    @Test
    void fewestColumnsWins() {
        TableDef table = table("T",
                List.of(id(false), code(false), tenant(false)),
                List.of(primary("PK_T", "ID"),
                        unique("UQ_A_TENANT_CODE", "TENANT", "CODE"),
                        unique("UQ_Z_TENANT", "TENANT")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchIndexName()).isEqualTo("UQ_Z_TENANT");
        assertThat(matchKey.matchColumns()).containsExactly("TENANT");
    }

    @Test
    void sameColumnCountFallsBackToIndexNameOrder() {
        TableDef table = table("T",
                List.of(id(false), code(false), tenant(false)),
                List.of(primary("PK_T", "ID"),
                        unique("UQ_Z_CODE", "CODE"),
                        unique("UQ_A_TENANT", "TENANT")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchIndexName()).isEqualTo("UQ_A_TENANT");
        assertThat(matchKey.matchColumns()).containsExactly("TENANT");
    }

    @Test
    void fallsBackToPrimaryKeyWhenNoQualifiedUniqueIndex() {
        TableDef table = table("T",
                List.of(id(false), code(false)),
                List.of(primary("PK_T", "ID"), unique("UQ_ID_CODE", "ID", "CODE")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_PRIMARY_KEY);
        assertThat(matchKey.matchIndexName()).isNull();
        assertThat(matchKey.matchColumns()).containsExactly("ID");
        assertThat(matchKey.businessKey()).isFalse();
    }

    @Test
    void filteredUniqueIndexIsIgnored() {
        TableDef table = table("T",
                List.of(id(false), code(false)),
                List.of(primary("PK_T", "ID"),
                        IndexDef.builder().name("UQ_CODE_FILTERED").unique(true)
                                .columns(indexColumns("CODE")).filter("CODE IS NOT NULL").build()));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_PRIMARY_KEY);
        assertThat(matchKey.matchColumns()).containsExactly("ID");
    }

    @Test
    void nullableColumnIndexIsIgnored() {
        TableDef table = table("T",
                List.of(id(false), code(true)),
                List.of(primary("PK_T", "ID"), unique("UQ_CODE", "CODE")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_PRIMARY_KEY);
        assertThat(matchKey.matchColumns()).containsExactly("ID");
    }

    @Test
    void indexColumnMissingFromBaselineIsIgnored() {
        TableDef baseline = table("T", List.of(id(false), code(false)), List.of(primary("PK_T", "ID")));
        TableDef target = table("T", List.of(id(false), code(false), tenant(false)),
                List.of(primary("PK_T", "ID"), unique("UQ_TENANT", "TENANT")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(baseline, target);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_PRIMARY_KEY);
        assertThat(matchKey.matchColumns()).containsExactly("ID");
    }

    @Test
    void primaryKeyIsUnionOfBothSides() {
        TableDef baseline = table("T", List.of(col("ID", false), col("CODE", false)),
                List.of(primary("PK_T", "ID")));
        TableDef target = table("T", List.of(col("ID", false), col("CODE", false)),
                List.of(primary("PK_T", "CODE")));

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(baseline, target);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_PRIMARY_KEY);
        assertThat(matchKey.matchColumns()).containsExactly("CODE", "ID");
    }

    @Test
    void noPrimaryKeyFallsBackToEmptyColumns() {
        TableDef table = table("T", List.of(col("CODE", false)), List.of());

        MatchKeyResolver.MatchKey matchKey = MatchKeyResolver.resolve(table, table);

        assertThat(matchKey.matchMode()).isEqualTo(MatchKeyResolver.MODE_PRIMARY_KEY);
        assertThat(matchKey.matchIndexName()).isNull();
        assertThat(matchKey.matchColumns()).isEmpty();
    }

    // ---------------------------------------------------------------- 构造

    private static TableDef table(String name, List<ColumnDef> columns, List<IndexDef> indexes) {
        return TableDef.builder()
                .schema("dbo")
                .name(name)
                .tableType("TABLE")
                .columns(new ArrayList<>(columns))
                .indexes(new ArrayList<>(indexes))
                .build();
    }

    private static ColumnDef id(boolean nullable) {
        return ColumnDef.builder().name("ID").dataType("INTEGER").rawType("int")
                .nullable(nullable).identity(true).build();
    }

    private static ColumnDef code(boolean nullable) {
        return ColumnDef.builder().name("CODE").dataType("VARCHAR").rawType("varchar(32)")
                .nullable(nullable).build();
    }

    private static ColumnDef tenant(boolean nullable) {
        return ColumnDef.builder().name("TENANT").dataType("VARCHAR").rawType("varchar(32)")
                .nullable(nullable).build();
    }

    private static ColumnDef col(String name, boolean nullable) {
        return ColumnDef.builder().name(name).dataType("VARCHAR").rawType("varchar(32)")
                .nullable(nullable).build();
    }

    private static IndexDef primary(String name, String... columns) {
        return IndexDef.builder().name(name).primary(true).unique(true)
                .columns(indexColumns(columns)).build();
    }

    private static IndexDef unique(String name, String... columns) {
        return IndexDef.builder().name(name).unique(true).columns(indexColumns(columns)).build();
    }

    private static List<IndexColumn> indexColumns(String... columns) {
        return Arrays.stream(columns)
                .map(column -> IndexColumn.builder().name(column).build())
                .toList();
    }
}
