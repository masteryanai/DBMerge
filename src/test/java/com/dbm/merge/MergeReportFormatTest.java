package com.dbm.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.MergeBatch;
import com.dbm.store.JsonStore;
import com.dbm.store.MergeBatchRepository;

/**
 * 演练报告格式（Markdown / HTML / Word）与「合并导出批次」持久化的单元测试。
 */
class MergeReportFormatTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("报告格式解析：默认 Markdown，支持 md/html/doc，非法值报错")
    void formatParsing() {
        assertEquals(MergeReportService.Format.MARKDOWN, MergeReportService.Format.of(null));
        assertEquals(MergeReportService.Format.MARKDOWN, MergeReportService.Format.of(""));
        assertEquals(MergeReportService.Format.MARKDOWN, MergeReportService.Format.of("md"));
        assertEquals(MergeReportService.Format.MARKDOWN, MergeReportService.Format.of("MARKDOWN"));
        assertEquals(MergeReportService.Format.HTML, MergeReportService.Format.of("html"));
        assertEquals(MergeReportService.Format.WORD, MergeReportService.Format.of("doc"));
        assertEquals("md", MergeReportService.Format.MARKDOWN.getExt());
        assertEquals("html", MergeReportService.Format.HTML.getExt());
        assertEquals("doc", MergeReportService.Format.WORD.getExt());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MergeReportService.Format.of("pdf"));
        assertTrue(e.getMessage().contains("不支持的报告格式"));
    }

    @Test
    @DisplayName("Markdown 渲染：标题、表格、粗体、列表、代码块")
    void markdownToHtmlRendersCommonBlocks() {
        String markdown = String.join("\n",
                "# 报告标题",
                "",
                "## 1. 基本信息",
                "",
                "| 项目 | 内容 |",
                "| --- | --- |",
                "| 演练编号 | **mr123** |",
                "",
                "- 第一项",
                "- 第二项",
                "",
                "```sql",
                "ALTER TABLE [dbo].[T] ADD [C] int;",
                "```",
                "",
                "> 引用说明");

        String html = MergeReportService.markdownToHtml(markdown);
        assertTrue(html.contains("<h2>报告标题</h2>"));
        assertTrue(html.contains("<h3>1. 基本信息</h3>"));
        assertTrue(html.contains("<table>"));
        assertTrue(html.contains("<th>项目</th>"));
        assertTrue(html.contains("<strong>mr123</strong>"));
        assertTrue(html.contains("<ul>"));
        assertTrue(html.contains("<li>第一项</li>"));
        assertTrue(html.contains("<pre><code>"));
        assertTrue(html.contains("ALTER TABLE [dbo].[T] ADD [C] int;"));
        assertTrue(html.contains("<blockquote>引用说明</blockquote>"));
    }

    @Test
    @DisplayName("Markdown 渲染：空行分隔的两张表格各自独立（不把第二张表头并入第一张表体）")
    void markdownToHtmlSeparatesAdjacentTables() {
        String markdown = String.join("\n",
                "| 风险 | 语句说明 |",
                "| --- | --- |",
                "| HIGH | 新增列 |",
                "",
                "| 对象 | 类型 | 判定 |",
                "| --- | --- | --- |",
                "| dbo.T | TABLE | MODIFIED |");

        String html = MergeReportService.markdownToHtml(markdown);
        assertEquals(2, countOccurrences(html, "<table>"));
        assertTrue(html.contains("<th>对象</th>"));
        assertTrue(html.contains("<td>dbo.T</td>"));
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int index = text.indexOf(token);
        while (index >= 0) {
            count++;
            index = text.indexOf(token, index + token.length());
        }
        return count;
    }

    @Test
    @DisplayName("Markdown 渲染：转义 HTML 特殊字符，避免报告被注入")
    void markdownToHtmlEscapesHtml() {
        String html = MergeReportService.markdownToHtml("危险内容 <script>alert(1)</script> & 换行");
        assertTrue(html.contains("&lt;script&gt;"));
        assertTrue(html.contains("&amp;"));
        assertEquals(false, html.contains("<script>alert(1)</script>"));
    }

    @Test
    @DisplayName("合并导出批次：保存元数据与脚本、列表、读取、删除")
    void batchRepositoryRoundTrip() {
        DbMergeProperties properties = new DbMergeProperties();
        properties.setDataDir(tempDir.toString());
        JsonStore store = new JsonStore(properties);
        MergeBatchRepository batches = new MergeBatchRepository(store);

        MergeBatch batch = MergeBatch.builder()
                .id("mb0000000000001")
                .title("合并导出批次 · 2 段")
                .createdAt(Instant.parse("2026-02-01T10:00:00Z"))
                .runIds(List.of("mr000000000001", "mr000000000002"))
                .segmentCount(2)
                .statementCount(18)
                .lineCount(64)
                .charCount(2048)
                .baselineLabel("scc_2 · scc_2")
                .targetLabel("dbm_test_m3 · dbm_test_m3")
                .formalTargetLabel("scc（正式旧库，由 DBA 执行；执行前请先备份）")
                .fileName("dbmerge-merge-combined-mb0000000000001.sql")
                .build();
        batches.writeScript(batch.getId(), "-- 合并脚本\nSELECT 1;\n");
        batches.save(batch);

        MergeBatch loaded = batches.findRequired(batch.getId());
        assertEquals(2, loaded.getSegmentCount());
        assertEquals(18, loaded.getStatementCount());
        assertEquals(List.of("mr000000000001", "mr000000000002"), loaded.getRunIds());
        assertNotNull(batches.readScript(batch.getId()));
        assertTrue(batches.readScript(batch.getId()).contains("SELECT 1;"));
        assertEquals(1, batches.list().size());

        batches.delete(batch.getId());
        assertTrue(batches.find(batch.getId()).isEmpty());
        assertEquals(null, batches.readScript(batch.getId()));
    }
}
