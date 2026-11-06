package com.dbm.ddl;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 表达式外层括号判定：DDL 生成器据此决定是否补括号，必须能识别「首尾括号但未包裹整体」的情况。 */
class DdlSupportParenthesesTest {

    @Test
    @DisplayName("完整包裹整个表达式的括号对返回 true")
    void wrappedExpressions() {
        assertThat(DdlSupport.isWrappedInParens("(A)")).isTrue();
        assertThat(DdlSupport.isWrappedInParens("((A) AND (B))")).isTrue();
        assertThat(DdlSupport.isWrappedInParens("((([col1]+[col2])>0))")).isTrue();
        assertThat(DdlSupport.isWrappedInParens("  ( [a] IS NULL OR [b] IS NULL )  ")).isTrue();
    }

    @Test
    @DisplayName("首尾是括号但没有包裹整体（真实缺陷 DBSSQ_sequence）必须返回 false，以便补括号")
    void notWrappedExpressions() {
        assertThat(DdlSupport.isWrappedInParens(
                "([DBSSQ_initialValue] IS NULL AND [DBSSQ_maxValue] IS NULL OR "
                        + "[DBSSQ_maxValue]>=([DBSSQ_initialValue]+[DBSSQ_increment])) AND "
                        + "([DBSSQ_initialValue] IS NULL OR [DBSSQ_counter]>=[DBSSQ_initialValue])"))
                .isFalse();
        assertThat(DdlSupport.isWrappedInParens("(A) AND (B)")).isFalse();
        assertThat(DdlSupport.isWrappedInParens("A AND B")).isFalse();
        assertThat(DdlSupport.isWrappedInParens("((A) AND (B)) OR (C)")).isFalse();
        assertThat(DdlSupport.isWrappedInParens("(A))")).isFalse();
    }

    @Test
    @DisplayName("空表达式与纯文本安全返回 false")
    void blankExpressions() {
        assertThat(DdlSupport.isWrappedInParens(null)).isFalse();
        assertThat(DdlSupport.isWrappedInParens("   ")).isFalse();
        assertThat(DdlSupport.isWrappedInParens("(a)")).isTrue();
    }
}
