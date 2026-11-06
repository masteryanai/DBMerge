package com.dbm.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Oracle 读取器的纯逻辑测试：DATA_TYPE 规范化、声明类型还原、索引方法映射。
 */
class OracleDialectReaderTest {

    @Test
    @DisplayName("oracleDataType 去掉精度修饰并大写")
    void oracleDataType() {
        assertThat(OracleDialectReader.oracleDataType("NUMBER")).isEqualTo("NUMBER");
        assertThat(OracleDialectReader.oracleDataType("varchar2")).isEqualTo("VARCHAR2");
        assertThat(OracleDialectReader.oracleDataType("TIMESTAMP(6) WITH TIME ZONE"))
                .isEqualTo("TIMESTAMP WITH TIME ZONE");
        assertThat(OracleDialectReader.oracleDataType("INTERVAL DAY(2) TO SECOND(6)"))
                .isEqualTo("INTERVAL DAY TO SECOND");
        assertThat(OracleDialectReader.oracleDataType(null)).isNull();
    }

    @Test
    @DisplayName("oracleRawType 还原字符类型及 CHAR/BYTE 语义")
    void oracleRawTypeForCharacterTypes() {
        assertThat(OracleDialectReader.oracleRawType(
                "VARCHAR2", null, 50L, 50, "C", null, null)).isEqualTo("VARCHAR2(50 CHAR)");
        assertThat(OracleDialectReader.oracleRawType(
                "VARCHAR2", null, 50L, 20, "B", null, null)).isEqualTo("VARCHAR2(20 BYTE)");
        assertThat(OracleDialectReader.oracleRawType(
                "NVARCHAR2", null, 100L, 50, "C", null, null)).isEqualTo("NVARCHAR2(50 CHAR)");
        assertThat(OracleDialectReader.oracleRawType(
                "CHAR", null, 10L, null, "B", null, null)).isEqualTo("CHAR(10 BYTE)");
        // char_length 缺失时退回 data_length
        assertThat(OracleDialectReader.oracleRawType(
                "VARCHAR2", null, 30L, null, "C", null, null)).isEqualTo("VARCHAR2(30 CHAR)");
    }

    @Test
    @DisplayName("oracleRawType 还原 NUMBER / FLOAT / RAW / 时间类型")
    void oracleRawTypeForOtherTypes() {
        assertThat(OracleDialectReader.oracleRawType(
                "NUMBER", null, 22L, null, null, 12, 2)).isEqualTo("NUMBER(12,2)");
        assertThat(OracleDialectReader.oracleRawType(
                "NUMBER", null, 22L, null, null, 10, null)).isEqualTo("NUMBER(10,0)");
        assertThat(OracleDialectReader.oracleRawType(
                "NUMBER", null, 22L, null, null, null, null)).isEqualTo("NUMBER");
        assertThat(OracleDialectReader.oracleRawType(
                "FLOAT", null, 8L, null, null, 126, null)).isEqualTo("FLOAT(126)");
        assertThat(OracleDialectReader.oracleRawType(
                "RAW", null, 16L, null, null, null, null)).isEqualTo("RAW(16)");
        assertThat(OracleDialectReader.oracleRawType(
                "TIMESTAMP(6)", null, 13L, null, null, 6, 0)).isEqualTo("TIMESTAMP(6)");
        assertThat(OracleDialectReader.oracleRawType(
                "DATE", null, 7L, null, null, null, null)).isEqualTo("DATE");
        assertThat(OracleDialectReader.oracleRawType(null, null, 7L, null, null, null, null)).isNull();
    }

    @Test
    @DisplayName("oracleRawType 对用户自定义类型带 owner 前缀")
    void oracleRawTypeForUserDefinedType() {
        assertThat(OracleDialectReader.oracleRawType(
                "MY_TYPE", "SCOTT", 100L, null, null, null, null)).isEqualTo("SCOTT.MY_TYPE");
    }

    @Test
    @DisplayName("indexMethod 映射 ALL_INDEXES.INDEX_TYPE")
    void indexMethod() {
        assertThat(OracleDialectReader.indexMethod("NORMAL")).isEqualTo("BTREE");
        assertThat(OracleDialectReader.indexMethod("FUNCTION-BASED NORMAL")).isEqualTo("BTREE");
        assertThat(OracleDialectReader.indexMethod("IOT - TOP")).isEqualTo("BTREE");
        assertThat(OracleDialectReader.indexMethod("BITMAP")).isEqualTo("BITMAP");
        assertThat(OracleDialectReader.indexMethod("FUNCTION-BASED BITMAP")).isEqualTo("BITMAP");
        assertThat(OracleDialectReader.indexMethod("DOMAIN")).isEqualTo("DOMAIN");
        assertThat(OracleDialectReader.indexMethod(null)).isNull();
    }
}
