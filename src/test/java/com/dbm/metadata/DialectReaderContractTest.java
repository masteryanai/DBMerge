package com.dbm.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.dbm.domain.DbType;

/**
 * 方言读取器注册契约的纯单元测试（不连数据库）。
 */
class DialectReaderContractTest {

    private final SqlServerDialectReader sqlServer = new SqlServerDialectReader();
    private final MySqlDialectReader mySql = new MySqlDialectReader();
    private final PostgreSqlDialectReader postgreSql = new PostgreSqlDialectReader();
    private final OracleDialectReader oracle = new OracleDialectReader();

    @Test
    @DisplayName("每个读取器声明正确的 DbType")
    void dbTypes() {
        assertThat(sqlServer.dbType()).isEqualTo(DbType.SQLSERVER);
        assertThat(mySql.dbType()).isEqualTo(DbType.MYSQL);
        assertThat(postgreSql.dbType()).isEqualTo(DbType.POSTGRESQL);
        assertThat(oracle.dbType()).isEqualTo(DbType.ORACLE);
    }

    @Test
    @DisplayName("四个读取器都是 Spring @Component 且实现 DialectReader")
    void springComponents() {
        for (DialectReader reader : List.of(sqlServer, mySql, postgreSql, oracle)) {
            assertThat(reader).isInstanceOf(DialectReader.class);
            assertThat(reader.getClass().isAnnotationPresent(
                    org.springframework.stereotype.Component.class))
                    .as(reader.getClass().getSimpleName() + " 必须有 @Component")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("注册表按 DbType 分发到对应读取器")
    void registryDispatch() {
        DialectReaderRegistry registry = new DialectReaderRegistry(
                List.of(sqlServer, mySql, postgreSql, oracle));
        assertThat(registry.supportedTypes())
                .containsExactlyInAnyOrder(DbType.SQLSERVER, DbType.MYSQL,
                        DbType.POSTGRESQL, DbType.ORACLE);
        assertThat(registry.supports(DbType.SQLSERVER)).isTrue();
        assertThat(registry.forType(DbType.SQLSERVER)).isSameAs(sqlServer);
        assertThat(registry.forType(DbType.MYSQL)).isSameAs(mySql);
        assertThat(registry.forType(DbType.POSTGRESQL)).isSameAs(postgreSql);
        assertThat(registry.forType(DbType.ORACLE)).isSameAs(oracle);
    }

    @Test
    @DisplayName("未知方言明确报错而不是静默返回 null")
    void unsupportedType() {
        DialectReaderRegistry registry = new DialectReaderRegistry(List.of(sqlServer));
        assertThat(registry.supports(DbType.ORACLE)).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> registry.forType(DbType.ORACLE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("尚不支持");
    }
}
