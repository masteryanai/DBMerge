package com.dbm.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 元数据读取器公用归一化逻辑的纯单元测试（不连数据库）。
 */
class MetaSupportTest {

    @Test
    @DisplayName("trimToNull / upper 处理空白与空串")
    void trimAndUpper() {
        assertThat(MetaSupport.trimToNull(null)).isNull();
        assertThat(MetaSupport.trimToNull("   ")).isNull();
        assertThat(MetaSupport.trimToNull(" \t dbo \n")).isEqualTo("dbo");
        assertThat(MetaSupport.upper(null)).isNull();
        assertThat(MetaSupport.upper(" ")).isNull();
        assertThat(MetaSupport.upper("nvarchar")).isEqualTo("NVARCHAR");
    }

    @Test
    @DisplayName("containsIgnoreCase 忽略大小写")
    void containsIgnoreCase() {
        assertThat(MetaSupport.containsIgnoreCase("AUTO_INCREMENT", "auto_increment")).isTrue();
        assertThat(MetaSupport.containsIgnoreCase("default_generated", "GENERATED")).isTrue();
        assertThat(MetaSupport.containsIgnoreCase(null, "x")).isFalse();
        assertThat(MetaSupport.containsIgnoreCase("x", null)).isFalse();
        assertThat(MetaSupport.containsIgnoreCase("text", "max")).isFalse();
    }

    @Test
    @DisplayName("stripOuterParens 只剥严格包裹整个表达式的最外层括号")
    void stripOuterParens() {
        assertThat(MetaSupport.stripOuterParens("((0))")).isEqualTo("0");
        assertThat(MetaSupport.stripOuterParens("(getdate())")).isEqualTo("getdate()");
        assertThat(MetaSupport.stripOuterParens("((a) or (b))")).isEqualTo("(a) or (b)");
        // 两段并列表达式不能被误剥
        assertThat(MetaSupport.stripOuterParens("([a]=1) AND ([b]=2)"))
                .isEqualTo("([a]=1) AND ([b]=2)");
        // 字符串字面量里的括号不参与配对
        assertThat(MetaSupport.stripOuterParens("('(')")).isEqualTo("'('");
        assertThat(MetaSupport.stripOuterParens("(('a)'))")).isEqualTo("'a)'");
        assertThat(MetaSupport.stripOuterParens(null)).isNull();
        assertThat(MetaSupport.stripOuterParens("   ")).isNull();
        assertThat(MetaSupport.stripOuterParens("()")).isNull();
    }

    @Test
    @DisplayName("normalizeDefault 去掉 DEFAULT 前缀与多余外括号")
    void normalizeDefault() {
        assertThat(MetaSupport.normalizeDefault("((0))")).isEqualTo("0");
        assertThat(MetaSupport.normalizeDefault("((-1))")).isEqualTo("-1");
        assertThat(MetaSupport.normalizeDefault("DEFAULT 0")).isEqualTo("0");
        assertThat(MetaSupport.normalizeDefault("default ((getdate()))")).isEqualTo("getdate()");
        assertThat(MetaSupport.normalizeDefault("(getdate())")).isEqualTo("getdate()");
        assertThat(MetaSupport.normalizeDefault("('A')")).isEqualTo("'A'");
        assertThat(MetaSupport.normalizeDefault("(1)+(2)")).isEqualTo("(1)+(2)");
        assertThat(MetaSupport.normalizeDefault("NULL")).isNull();
        assertThat(MetaSupport.normalizeDefault("null")).isNull();
        assertThat(MetaSupport.normalizeDefault("  ")).isNull();
        assertThat(MetaSupport.normalizeDefault(null)).isNull();
    }

    @Test
    @DisplayName("normalizeExpression 归一化 CHECK / 生成列表达式")
    void normalizeExpression() {
        assertThat(MetaSupport.normalizeExpression(
                "([CANCELLATION_REASON]='BY_USER' OR [CANCELLATION_REASON]='BY_HOST')"))
                .isEqualTo("[CANCELLATION_REASON]='BY_USER' OR [CANCELLATION_REASON]='BY_HOST'");
        assertThat(MetaSupport.normalizeExpression("(([A]+[B]))")).isEqualTo("[A]+[B]");
        assertThat(MetaSupport.normalizeExpression(null)).isNull();
    }

    @Test
    @DisplayName("firstLine 取版本号首行")
    void firstLine() {
        assertThat(MetaSupport.firstLine(
                "Microsoft SQL Server 2022 (RTM) - 16.0.1000.6 (X64)\r\n\tSep 22 2025 16:14:25\r\n"))
                .isEqualTo("Microsoft SQL Server 2022 (RTM) - 16.0.1000.6 (X64)");
        assertThat(MetaSupport.firstLine("single line")).isEqualTo("single line");
        assertThat(MetaSupport.firstLine(null)).isNull();
    }

    @Test
    @DisplayName("splitLines 按行拆分并去掉首尾空行")
    void splitLines() {
        List<String> lines = MetaSupport.splitLines(
                "\r\nCREATE VIEW V AS\r\nselect 1 from dual\r\n\r\n");
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).isEqualTo("CREATE VIEW V AS");
        assertThat(lines.get(1)).isEqualTo("select 1 from dual");
        // 中间空行属于定义内容，不能丢
        assertThat(MetaSupport.splitLines("a\r\n\r\nb")).containsExactly("a", "", "b");
        assertThat(MetaSupport.splitLines(null)).isEmpty();
        assertThat(MetaSupport.splitLines("   \r\n\r\n")).isEmpty();
    }

    @Test
    @DisplayName("分页/递归键动作码映射为统一动作名")
    void referenceActions() {
        assertThat(MetaSupport.referenceAction(0)).isEqualTo("NO ACTION");
        assertThat(MetaSupport.referenceAction(1)).isEqualTo("CASCADE");
        assertThat(MetaSupport.referenceAction(2)).isEqualTo("SET NULL");
        assertThat(MetaSupport.referenceAction(3)).isEqualTo("SET DEFAULT");
        assertThat(MetaSupport.referenceAction(9)).isNull();

        assertThat(MetaSupport.referenceAction("RESTRICT")).isEqualTo("NO ACTION");
        assertThat(MetaSupport.referenceAction("no action")).isEqualTo("NO ACTION");
        assertThat(MetaSupport.referenceAction("CASCADE")).isEqualTo("CASCADE");
        assertThat(MetaSupport.referenceAction("set null")).isEqualTo("SET NULL");
        assertThat(MetaSupport.referenceAction("SET DEFAULT")).isEqualTo("SET DEFAULT");
        assertThat(MetaSupport.referenceAction("MATCH SIMPLE")).isNull();
        assertThat(MetaSupport.referenceAction((String) null)).isNull();

        assertThat(MetaSupport.pgReferenceAction("a")).isEqualTo("NO ACTION");
        assertThat(MetaSupport.pgReferenceAction("r")).isEqualTo("NO ACTION");
        assertThat(MetaSupport.pgReferenceAction("c")).isEqualTo("CASCADE");
        assertThat(MetaSupport.pgReferenceAction("n")).isEqualTo("SET NULL");
        assertThat(MetaSupport.pgReferenceAction("d")).isEqualTo("SET DEFAULT");
        assertThat(MetaSupport.pgReferenceAction("x")).isNull();
        assertThat(MetaSupport.pgReferenceAction(null)).isNull();
    }

    @Test
    @DisplayName("removeParenGroups 提取基础类型名")
    void removeParenGroups() {
        assertThat(MetaSupport.removeParenGroups("NUMBER(12,2)")).isEqualTo("NUMBER");
        assertThat(MetaSupport.removeParenGroups("TIMESTAMP(6) WITH TIME ZONE"))
                .isEqualTo("TIMESTAMP WITH TIME ZONE");
        assertThat(MetaSupport.removeParenGroups("VARCHAR2(50 CHAR)")).isEqualTo("VARCHAR2");
        assertThat(MetaSupport.removeParenGroups(null)).isNull();
    }

    @Test
    @DisplayName("joinExtras 过滤空片段后拼接")
    void joinExtras() {
        assertThat(MetaSupport.joinExtras(List.of("FILLFACTOR=80", " ", "PAD_INDEX=ON")))
                .isEqualTo("FILLFACTOR=80, PAD_INDEX=ON");
        assertThat(MetaSupport.joinExtras(List.of())).isNull();
        assertThat(MetaSupport.joinExtras(List.of("  ", ""))).isNull();
    }
}
