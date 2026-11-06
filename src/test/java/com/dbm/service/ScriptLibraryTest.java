package com.dbm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.SqlScript;
import com.dbm.domain.SqlStatement;
import com.dbm.store.JsonStore;

/** 脚本库的单元测试：落盘布局、索引、读取与预览。 */
class ScriptLibraryTest {

    @TempDir
    Path tempDir;

    private JsonStore store;
    private ScriptLibrary library;

    @BeforeEach
    void setUp() {
        DbMergeProperties properties = new DbMergeProperties();
        properties.setDataDir(tempDir.toString());
        store = new JsonStore(properties);
        library = new ScriptLibrary(store);
    }

    private static SqlStatement statement(String table, SqlStatement.Kind kind,
                                          SqlStatement.Risk risk, String sql, String section) {
        return SqlStatement.builder()
                .schema("dbo")
                .table(table)
                .kind(kind)
                .risk(risk)
                .description(kind + " " + table)
                .sql(sql)
                .section(section)
                .build();
    }

    private SqlScript script(SqlScript.Kind kind, String title) {
        return SqlScript.builder()
                .kind(kind)
                .dialect(SqlScript.Dialect.SQLSERVER)
                .title(title)
                .sourceDatabase("scc")
                .targetDatabase("scc_2")
                .statements(new ArrayList<>(List.of(
                        statement("T1", SqlStatement.Kind.CREATE, SqlStatement.Risk.LOW,
                                "CREATE TABLE [dbo].[T1] (id int)", "新增表"),
                        statement("T2", SqlStatement.Kind.DROP, SqlStatement.Risk.HIGH,
                                "DROP TABLE [dbo].[T2]", "删除多余表"))))
                .warnings(new ArrayList<>(List.of("存在破坏性变更")))
                .build();
    }

    @Test
    void saveWritesJsonSqlAndIndexEntry() {
        SqlScript saved = library.save(script(SqlScript.Kind.SCHEMA, "结构脚本"));

        assertThat(saved.getId()).startsWith("sc").hasSize(14);
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getGeneratedBy()).isNotBlank();
        assertThat(store.readText("scripts/" + saved.getId() + ".json")).isNotNull();
        assertThat(store.readText("scripts/" + saved.getId() + ".sql"))
                .contains("CREATE TABLE [dbo].[T1] (id int);")
                .contains("DROP TABLE [dbo].[T2];")
                .contains("WARNINGS");
        assertThat(store.readText("scripts/index.jsonl")).contains(saved.getId());
    }

    /** 回归：JSONL 索引必须一条一行（历史上 INDENT_OUTPUT 把一条 JSON 写成多行，导致按行解析全部失败）。 */
    @Test
    void indexFileIsTrueJsonlOneLinePerEntry() {
        library.save(script(SqlScript.Kind.SCHEMA, "第一"));
        library.save(script(SqlScript.Kind.DATA, "第二"));

        String text = store.readText("scripts/index.jsonl");
        assertThat(text.split("\\R")).hasSize(2);
        assertThat(library.list()).hasSize(2);
    }

    @Test
    void dataScriptsUseDifferentIdPrefix() {
        SqlScript dataScript = library.save(script(SqlScript.Kind.DATA, "数据脚本"));
        assertThat(dataScript.getId()).startsWith("dc");
    }

    @Test
    void listReturnsRichMetadataNewestFirst() {        SqlScript first = library.save(script(SqlScript.Kind.SCHEMA, "第一个"));
        SqlScript second = library.save(script(SqlScript.Kind.DATA, "第二个"));

        List<Map<String, Object>> entries = library.list();
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).get("id")).isEqualTo(second.getId());
        assertThat(entries.get(1).get("id")).isEqualTo(first.getId());

        Map<String, Object> newest = entries.get(0);
        assertThat(newest.get("kind")).isEqualTo("DATA");
        assertThat(newest.get("dialect")).isEqualTo("SQLSERVER");
        assertThat(newest.get("statementCount")).isEqualTo(2);
        assertThat(newest.get("highRiskCount")).isEqualTo(1);
        assertThat(newest.get("warningCount")).isEqualTo(1);
        assertThat(((Number) newest.get("sizeBytes")).longValue()).isPositive();
    }

    @Test
    void loadAndTextRoundTrip() {
        SqlScript saved = library.save(script(SqlScript.Kind.SCHEMA, "往返"));
        SqlScript loaded = library.loadRequired(saved.getId());
        assertThat(loaded.getStatements()).hasSize(2);
        assertThat(loaded.getWarnings()).containsExactly("存在破坏性变更");
        assertThat(library.text(saved.getId())).contains("往返");
        assertThat(library.exists(saved.getId())).isTrue();
        assertThat(library.exists("no-such-id")).isFalse();
    }

    @Test
    void textFallsBackToRenderingWhenSqlFileIsMissing() {
        SqlScript saved = library.save(script(SqlScript.Kind.SCHEMA, "回退渲染"));
        store.delete("scripts/" + saved.getId() + ".sql");
        assertThat(store.exists("scripts/" + saved.getId() + ".sql")).isFalse();
        assertThat(library.text(saved.getId())).contains("回退渲染");
    }

    @Test
    void listRebuildsIndexWhenItIsMissing() {
        SqlScript saved = library.save(script(SqlScript.Kind.SCHEMA, "重建索引"));
        store.delete("scripts/index.jsonl");
        assertThat(store.exists("scripts/index.jsonl")).isFalse();
        List<Map<String, Object>> entries = library.list();
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).get("id")).isEqualTo(saved.getId());
        assertThat(entries.get(0).get("statementCount")).isEqualTo(2);
    }

    @Test
    void rejectsIllegalId() {
        SqlScript bad = script(SqlScript.Kind.SCHEMA, "非法编号");
        bad.setId("../escape");
        assertThatThrownBy(() -> library.save(bad))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法的脚本编号");
    }

    @Test
    void unknownScriptIsReportedInChinese() {
        assertThatThrownBy(() -> library.loadRequired("missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("脚本不存在");
        assertThat(library.text("missing")).isNull();
    }

    @Test
    void previewTruncatesStatementsWithoutWritingFiles() {
        SqlScript full = script(SqlScript.Kind.SCHEMA, "预览");
        SqlScript preview = ScriptLibrary.preview(full, 1);
        assertThat(preview.getStatements()).hasSize(1);
        assertThat(preview.getTitle()).isEqualTo("预览");

        SqlScript shorter = ScriptLibrary.preview(full, 99);
        assertThat(shorter.getStatements()).hasSize(2);

        assertThat(Files.exists(tempDir.resolve("scripts"))).isFalse();
    }
}
