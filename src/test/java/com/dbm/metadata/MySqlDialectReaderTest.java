package com.dbm.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * MySQL 读取器的纯逻辑测试（读取逻辑需真实 MySQL，见 CONTRACTS.md §9 已知限制）。
 */
class MySqlDialectReaderTest {

    @Test
    @DisplayName("MySQL 读取器声明 MYSQL 方言且可实例化")
    void dbType() {
        MySqlDialectReader reader = new MySqlDialectReader();
        assertThat(reader.dbType()).isEqualTo(com.dbm.domain.DbType.MYSQL);
    }

    @Test
    @DisplayName("columnExtra 去掉 auto_increment 并把 UNSIGNED 放入 extra")
    void columnExtra() {
        assertThat(MySqlDialectReader.columnExtra("auto_increment", true, "int unsigned"))
                .isEqualTo("UNSIGNED");
        assertThat(MySqlDialectReader.columnExtra("auto_increment", true, "bigint"))
                .isNull();
        assertThat(MySqlDialectReader.columnExtra("DEFAULT_GENERATED on update CURRENT_TIMESTAMP",
                false, "datetime(3)")).isEqualTo("DEFAULT_GENERATED on update CURRENT_TIMESTAMP");
        assertThat(MySqlDialectReader.columnExtra("DEFAULT_GENERATED on update CURRENT_TIMESTAMP",
                false, "timestamp(3)")).isEqualTo("DEFAULT_GENERATED on update CURRENT_TIMESTAMP");
        assertThat(MySqlDialectReader.columnExtra(null, false, "int UNSIGNED")).isEqualTo("UNSIGNED");
        assertThat(MySqlDialectReader.columnExtra("  ", false, "varchar(20)")).isNull();
    }
}
