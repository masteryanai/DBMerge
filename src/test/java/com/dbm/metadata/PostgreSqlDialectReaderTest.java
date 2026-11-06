package com.dbm.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * PostgreSQL 读取器的纯逻辑测试：内部类型名 → 规范大写基类型。
 */
class PostgreSqlDialectReaderTest {

    @Test
    @DisplayName("pgDataType 映射常用内部类型名")
    void pgDataType() {
        assertThat(PostgreSqlDialectReader.pgDataType("int2", "smallint")).isEqualTo("SMALLINT");
        assertThat(PostgreSqlDialectReader.pgDataType("int4", "integer")).isEqualTo("INT");
        assertThat(PostgreSqlDialectReader.pgDataType("int8", "bigint")).isEqualTo("BIGINT");
        assertThat(PostgreSqlDialectReader.pgDataType("varchar", "character varying(50)"))
                .isEqualTo("VARCHAR");
        assertThat(PostgreSqlDialectReader.pgDataType("bpchar", "character(10)")).isEqualTo("CHAR");
        assertThat(PostgreSqlDialectReader.pgDataType("numeric", "numeric(12,2)")).isEqualTo("NUMERIC");
        assertThat(PostgreSqlDialectReader.pgDataType("bool", "boolean")).isEqualTo("BOOLEAN");
        assertThat(PostgreSqlDialectReader.pgDataType("float4", "real")).isEqualTo("REAL");
        assertThat(PostgreSqlDialectReader.pgDataType("float8", "double precision"))
                .isEqualTo("DOUBLE PRECISION");
        assertThat(PostgreSqlDialectReader.pgDataType("text", "text")).isEqualTo("TEXT");
        assertThat(PostgreSqlDialectReader.pgDataType("bytea", "bytea")).isEqualTo("BYTEA");
        assertThat(PostgreSqlDialectReader.pgDataType("timestamptz", "timestamp with time zone"))
                .isEqualTo("TIMESTAMPTZ");
        assertThat(PostgreSqlDialectReader.pgDataType("timestamp", "timestamp without time zone"))
                .isEqualTo("TIMESTAMP");
        assertThat(PostgreSqlDialectReader.pgDataType("uuid", "uuid")).isEqualTo("UUID");
        assertThat(PostgreSqlDialectReader.pgDataType("jsonb", "jsonb")).isEqualTo("JSONB");
    }

    @Test
    @DisplayName("pgDataType 处理数组与未知自定义类型")
    void pgDataTypeForArraysAndCustomTypes() {
        assertThat(PostgreSqlDialectReader.pgDataType("_int4", "integer[]")).isEqualTo("INT[]");
        assertThat(PostgreSqlDialectReader.pgDataType("_text", "text[]")).isEqualTo("TEXT[]");
        assertThat(PostgreSqlDialectReader.pgDataType("my_enum", "my_enum")).isEqualTo("MY_ENUM");
        assertThat(PostgreSqlDialectReader.pgDataType(null, null)).isNull();
        assertThat(PostgreSqlDialectReader.pgDataType("  ", "x")).isNull();
    }
}
