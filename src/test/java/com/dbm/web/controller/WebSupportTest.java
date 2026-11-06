package com.dbm.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.dbm.ddl.DataSelection;
import com.dbm.ddl.SchemaSelection;
import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;

/** Web 层请求解析工具的单元测试（不依赖 Spring 上下文）。 */
class WebSupportTest {

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length - 1; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    // ------------------------------------------------------------- 基础取值

    @Test
    void strTrimsAndTreatsBlankAsNull() {
        Map<String, Object> body = body("a", "  x  ", "b", "   ");
        assertThat(WebSupport.str(body, "a")).isEqualTo("x");
        assertThat(WebSupport.str(body, "b")).isNull();
        assertThat(WebSupport.str(body, "missing")).isNull();
        assertThat(WebSupport.str(body, "missing", "d")).isEqualTo("d");
        assertThat(WebSupport.str(null, "a")).isNull();
    }

    @Test
    void boolAcceptsCommonForms() {
        for (String truthy : List.of("true", "1", "yes", "on", "TRUE")) {
            assertThat(WebSupport.bool(body("k", truthy), "k", false)).isTrue();
        }
        for (String falsy : List.of("false", "0", "no", "off")) {
            assertThat(WebSupport.bool(body("k", falsy), "k", true)).isFalse();
        }
        assertThat(WebSupport.bool(body("k", Boolean.TRUE), "k", false)).isTrue();
        assertThat(WebSupport.bool(body(), "k", true)).isTrue();
        assertThat(WebSupport.bool(null, "k", false)).isFalse();
    }

    @Test
    void numbersFallBackOnGarbage() {
        Map<String, Object> body = body("i", "12", "j", "abc", "k", 34);
        assertThat(WebSupport.intVal(body, "i", 0)).isEqualTo(12);
        assertThat(WebSupport.intVal(body, "j", -1)).isEqualTo(-1);
        assertThat(WebSupport.intVal(body, "k", 0)).isEqualTo(34);
        assertThat(WebSupport.longVal(body("l", "9000000000"), "l", 0L)).isEqualTo(9_000_000_000L);
    }

    @Test
    void strListDistinguishesMissingFromEmpty() {
        assertThat(WebSupport.strList(body(), "keys")).isNull();
        assertThat(WebSupport.strList(body("keys", null), "keys")).isNull();
        assertThat(WebSupport.strList(body("keys", new ArrayList<>()), "keys")).isNotNull().isEmpty();
        assertThat(WebSupport.strList(body("keys", Arrays.asList(" a ", "", null, "b")), "keys"))
                .containsExactly("a", "b");
        assertThat(WebSupport.strList(body("keys", "not-a-list"), "keys")).isNull();
    }

    // ------------------------------------------------------------- 勾选解析

    @Test
    void schemaSelectionDefaultsToAllCategoriesAndNoTables() {
        SchemaSelection selection = WebSupport.schemaSelection(body());
        assertThat(selection.isAllowDrops()).isFalse();
        assertThat(selection.isAllowBreaking()).isTrue();
        assertThat(selection.getTables()).isEmpty();
        assertThat(selection.isSelected("dbo.T")).isFalse();
    }

    @Test
    void schemaSelectionAcceptsFlatBodyAndSkipsTablesWithoutKey() {
        Map<String, Object> body = body(
                "allowDrops", true,
                "allowBreaking", false,
                "tables", List.of(
                        body("tableKey", "dbo.A", "createOrAlter", false),
                        body("noKey", "x")));
        SchemaSelection selection = WebSupport.schemaSelection(body);
        assertThat(selection.isAllowDrops()).isTrue();
        assertThat(selection.isAllowBreaking()).isFalse();
        assertThat(selection.getTables()).hasSize(1);
        assertThat(selection.isSelected("dbo.A")).isTrue();
        assertThat(selection.isSelected("dbo.a")).isTrue();
        assertThat(selection.forTable("dbo.A").isCreateOrAlter()).isFalse();
    }

    @Test
    void schemaSelectionAcceptsNestedSelectionObject() {
        Map<String, Object> inner = body("tables", List.of(body("tableKey", "dbo.B")));
        Map<String, Object> body = body("selection", inner);
        SchemaSelection selection = WebSupport.schemaSelection(body);
        assertThat(selection.getTables()).hasSize(1);
        assertThat(selection.getTables().get(0).isCreateOrAlter()).isTrue();
    }

    @Test
    void schemaSelectionCategorySemanticsNullVersusEmpty() {
        Map<String, Object> allCategories = body("tables", List.of(body("tableKey", "dbo.C")));
        Map<String, Object> nothingSelected = body("tables", List.of(body(
                "tableKey", "dbo.C",
                "columns", List.of(),
                "indexes", List.of("IX_1"),
                "constraints", null)));
        SchemaSelection a = WebSupport.schemaSelection(allCategories);
        SchemaSelection b = WebSupport.schemaSelection(nothingSelected);

        // 字段缺失 → null（全部改动）
        assertThat(a.forTable("dbo.C").getColumns()).isNull();
        assertThat(a.forTable("dbo.C").getIndexes()).isNull();
        // 空数组 → 空集合（不处理该类别）
        assertThat(b.forTable("dbo.C").getColumns()).isNotNull().isEmpty();
        assertThat(b.forTable("dbo.C").getIndexes()).containsExactly("IX_1");
        // 显式 null → null（全部改动）
        assertThat(b.forTable("dbo.C").getConstraints()).isNull();
    }

    @Test
    void dataSelectionDefaultsAndOverrides() {
        DataSelection defaults = WebSupport.dataSelection(body());
        assertThat(defaults.getTableKeys()).isEmpty();
        assertThat(defaults.isIncludeInserts()).isTrue();
        assertThat(defaults.isIncludeUpdates()).isTrue();
        assertThat(defaults.isIncludeDeletes()).isFalse();
        assertThat(defaults.getMaxRowsPerTable()).isZero();
        assertThat(defaults.tableSelected("anything")).isTrue();

        DataSelection custom = WebSupport.dataSelection(body(
                "tableKeys", List.of("dbo.X"),
                "includeInserts", false,
                "includeUpdates", false,
                "includeDeletes", true,
                "maxRowsPerTable", 500));
        assertThat(custom.getTableKeys()).containsExactly("dbo.X");
        assertThat(custom.isIncludeInserts()).isFalse();
        assertThat(custom.isIncludeUpdates()).isFalse();
        assertThat(custom.isIncludeDeletes()).isTrue();
        assertThat(custom.getMaxRowsPerTable()).isEqualTo(500);

        DataSelection nested = WebSupport.dataSelection(body(
                "selection", body("tableKeys", List.of("dbo.Y"))));
        assertThat(nested.getTableKeys()).containsExactly("dbo.Y");
    }

    // --------------------------------------------------------------- 指纹

    @Test
    void sha256IsStableAndSensitive() {
        String a = WebSupport.sha256("abc");
        assertThat(a).hasSize(64).isEqualTo(WebSupport.sha256("abc"));
        assertThat(a).isNotEqualTo(WebSupport.sha256("abd"));
        assertThat(WebSupport.sha256()).isEqualTo(WebSupport.sha256(""));
        // 分段哈希用 \u0001 连接，避免 "ab"+"c" 与 "a"+"bc" 撞车
        assertThat(WebSupport.sha256("ab", "c")).isNotEqualTo(WebSupport.sha256("a", "bc"));
    }

    @Test
    void statementsFingerprintChangesWithOrderAndContent() {
        List<String> first = List.of("CREATE TABLE t (a int)", "DROP TABLE u");
        assertThat(WebSupport.statementsFingerprint(first))
                .isEqualTo(WebSupport.statementsFingerprint(List.of("CREATE TABLE t (a int)", "DROP TABLE u")));
        assertThat(WebSupport.statementsFingerprint(first))
                .isNotEqualTo(WebSupport.statementsFingerprint(List.of("DROP TABLE u", "CREATE TABLE t (a int)")));
        assertThat(WebSupport.statementsFingerprint(first))
                .isNotEqualTo(WebSupport.statementsFingerprint(List.of("CREATE TABLE t (a int)")));
        assertThat(WebSupport.statementsFingerprint(null)).isEqualTo(WebSupport.sha256(""));
    }

    // ------------------------------------------------------------- 方言/页面

    @Test
    void dialectHonoursAliasesAndFallsBack() {
        assertThat(WebSupport.dialect(body(), DbType.MYSQL)).isEqualTo(DbType.MYSQL);
        assertThat(WebSupport.dialect(body("dialect", "mssql"), DbType.ORACLE)).isEqualTo(DbType.SQLSERVER);
        assertThat(WebSupport.dialect(body("dialect", "pgsql"), DbType.ORACLE)).isEqualTo(DbType.POSTGRESQL);
        assertThat(WebSupport.dialect(body("dialect", "postgres"), DbType.ORACLE)).isEqualTo(DbType.POSTGRESQL);
        assertThat(WebSupport.dialect(body("dialect", "oracle"), DbType.MYSQL)).isEqualTo(DbType.ORACLE);
        assertThat(WebSupport.dialect(body("dialect", " sql_server "), DbType.MYSQL)).isEqualTo(DbType.SQLSERVER);
        assertThatThrownBy(() -> WebSupport.dialect(body("dialect", "db2"), DbType.MYSQL))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持的数据库类型");
    }

    @Test
    void profileOptionsNeverExposePassword() {
        Profile profile = Profile.builder()
                .id("p1")
                .name("旧库")
                .role(Role.OLD)
                .dbType(DbType.SQLSERVER)
                .host("localhost")
                .port(1433)
                .database("scc")
                .username("scc")
                .readOnly(true)
                .build();
        List<Map<String, Object>> options = WebSupport.profileOptions(List.of(profile));
        assertThat(options).hasSize(1);
        Map<String, Object> item = options.get(0);
        assertThat(item).doesNotContainKey("passwordEnc");
        assertThat(item.get("id")).isEqualTo("p1");
        assertThat(item.get("role")).isEqualTo("OLD");
        assertThat(item.get("roleLabel")).isEqualTo(Role.OLD.getDisplayName());
        assertThat(item.get("roleShortLabel")).isEqualTo(Role.OLD.getShortLabel());
        assertThat(item.get("dbType")).isEqualTo("SQLSERVER");
        assertThat(item.get("readOnly")).isEqualTo(true);
        assertThat(String.valueOf(item.get("url"))).startsWith("jdbc:sqlserver://");
        assertThat(WebSupport.profileOptions(null)).isEmpty();
    }
}
