package com.dbm.diff;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.dbm.domain.TableDataDiff;

class TimestampOnlyPolicyTest {

    @Test
    @DisplayName("常见创建/修改时间列名都能识别（大小写、下划线、前缀写法）")
    void recognisesCommonTimestampColumns() {
        assertThat(TimestampOnlyPolicy.isTimestampColumn("CREATE_DATE")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("create_date")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("MOD_DATE")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("MODIFIED_DATE")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("UPDATED_AT")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("CREATED_AT")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("CREATE_TIME")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("MOD_TIME")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("LAST_UPDATE_DATE")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("LAST_MODIFIED_TIME")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("DATE_CREATED")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("INSERT_DATE")).isTrue();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("CHANGE_TIME")).isTrue();
    }

    @Test
    @DisplayName("业务列与操作人列不会被误判为时间戳列")
    void ignoresBusinessColumns() {
        assertThat(TimestampOnlyPolicy.isTimestampColumn("STATUS")).isFalse();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("AMOUNT")).isFalse();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("CREATE_USER")).isFalse();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("MOD_USER")).isFalse();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("ID")).isFalse();
        assertThat(TimestampOnlyPolicy.isTimestampColumn(null)).isFalse();
        assertThat(TimestampOnlyPolicy.isTimestampColumn("")).isFalse();
    }

    @Test
    @DisplayName("只有更新时间戳且没有增删行时判定为「仅时间戳差异」")
    void timestampOnlyWhenUpdatesTouchOnlyTimestampColumns() {
        TableDataDiff table = TableDataDiff.builder()
                .schema("dbo").name("T_FACT")
                .updated(120)
                .updatedColumns(List.of("CREATE_DATE", "MOD_DATE"))
                .build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(table)).isTrue();
    }

    @Test
    @DisplayName("存在业务列变化、增删行、截断或异常时不算「仅时间戳差异」")
    void notTimestampOnlyWhenAnythingElseChanges() {
        TableDataDiff business = TableDataDiff.builder()
                .schema("dbo").name("T1").updated(3)
                .updatedColumns(List.of("CREATE_DATE", "STATUS"))
                .build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(business)).isFalse();

        TableDataDiff inserted = TableDataDiff.builder()
                .schema("dbo").name("T2").inserted(1).updated(3)
                .updatedColumns(List.of("MOD_DATE"))
                .build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(inserted)).isFalse();

        TableDataDiff deleted = TableDataDiff.builder()
                .schema("dbo").name("T3").deleted(2).updated(3)
                .updatedColumns(List.of("MOD_DATE"))
                .build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(deleted)).isFalse();

        TableDataDiff truncated = TableDataDiff.builder()
                .schema("dbo").name("T4").updated(3).truncated(true)
                .updatedColumns(List.of("MOD_DATE"))
                .build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(truncated)).isFalse();

        TableDataDiff errored = TableDataDiff.builder()
                .schema("dbo").name("T5").updated(3).error("boom")
                .updatedColumns(List.of("MOD_DATE"))
                .build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(errored)).isFalse();

        TableDataDiff noColumns = TableDataDiff.builder()
                .schema("dbo").name("T6").updated(1).build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(noColumns)).isFalse();

        TableDataDiff unchanged = TableDataDiff.builder()
                .schema("dbo").name("T7").unchanged(10).build();
        assertThat(TimestampOnlyPolicy.isOnlyTimestampDiff(unchanged)).isFalse();
    }
}
