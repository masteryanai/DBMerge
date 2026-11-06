package com.dbm.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SQL Server 读取器的纯逻辑测试：声明类型还原、长度计算、索引方法映射。
 */
class SqlServerDialectReaderTest {

    @Test
    @DisplayName("rawType 还原字符/二进制类型声明")
    void rawTypeForCharacterTypes() {
        assertThat(SqlServerDialectReader.rawType("nvarchar", "nvarchar", false, 100, 0, 0))
                .isEqualTo("nvarchar(50)");
        assertThat(SqlServerDialectReader.rawType("varchar", "varchar", false, 50, 0, 0))
                .isEqualTo("varchar(50)");
        assertThat(SqlServerDialectReader.rawType("nvarchar", "nvarchar", false, -1, 0, 0))
                .isEqualTo("nvarchar(max)");
        assertThat(SqlServerDialectReader.rawType("varbinary", "varbinary", false, 16, 0, 0))
                .isEqualTo("varbinary(16)");
        assertThat(SqlServerDialectReader.rawType("nchar", "nchar", false, 20, 0, 0))
                .isEqualTo("nchar(10)");
    }

    @Test
    @DisplayName("rawType 还原数值与日期时间类型声明")
    void rawTypeForNumericAndTemporalTypes() {
        assertThat(SqlServerDialectReader.rawType("decimal", "decimal", false, 9, 18, 4))
                .isEqualTo("decimal(18,4)");
        assertThat(SqlServerDialectReader.rawType("numeric", "numeric", false, 9, 38, 0))
                .isEqualTo("numeric(38,0)");
        assertThat(SqlServerDialectReader.rawType("datetime2", "datetime2", false, 8, 27, 7))
                .isEqualTo("datetime2(7)");
        assertThat(SqlServerDialectReader.rawType("time", "time", false, 5, 16, 3))
                .isEqualTo("time(3)");
        assertThat(SqlServerDialectReader.rawType("float", "float", false, 8, 53, 0))
                .isEqualTo("float");
        assertThat(SqlServerDialectReader.rawType("float", "float", false, 4, 24, 0))
                .isEqualTo("float(24)");
        assertThat(SqlServerDialectReader.rawType("bigint", "bigint", false, 8, 19, 0))
                .isEqualTo("bigint");
    }

    @Test
    @DisplayName("rawType 对用户自定义别名类型保持原样")
    void rawTypeForUserDefinedType() {
        assertThat(SqlServerDialectReader.rawType("MY_PHONE", "varchar", true, 50, 0, 0))
                .isEqualTo("MY_PHONE");
    }

    @Test
    @DisplayName("length 只对字符/二进制类型返回长度，max 返回 null")
    void length() {
        assertThat(SqlServerDialectReader.length("nvarchar", 100)).isEqualTo(50);
        assertThat(SqlServerDialectReader.length("nchar", 20)).isEqualTo(10);
        assertThat(SqlServerDialectReader.length("varchar", 50)).isEqualTo(50);
        assertThat(SqlServerDialectReader.length("nvarchar", -1)).isNull();
        assertThat(SqlServerDialectReader.length("bigint", 8)).isNull();
        assertThat(SqlServerDialectReader.length(null, 8)).isNull();
    }

    @Test
    @DisplayName("indexMethod 映射 sys.indexes.type")
    void indexMethod() {
        assertThat(SqlServerDialectReader.indexMethod(1, "CLUSTERED")).isEqualTo("BTREE");
        assertThat(SqlServerDialectReader.indexMethod(2, "NONCLUSTERED")).isEqualTo("BTREE");
        assertThat(SqlServerDialectReader.indexMethod(3, "XML")).isEqualTo("XML");
        assertThat(SqlServerDialectReader.indexMethod(4, "SPATIAL")).isEqualTo("SPATIAL");
        assertThat(SqlServerDialectReader.indexMethod(5, "CLUSTERED COLUMNSTORE")).isEqualTo("COLUMNSTORE");
        assertThat(SqlServerDialectReader.indexMethod(6, "NONCLUSTERED COLUMNSTORE")).isEqualTo("COLUMNSTORE");
        assertThat(SqlServerDialectReader.indexMethod(7, "NONCLUSTERED HASH")).isEqualTo("HASH");
        assertThat(SqlServerDialectReader.indexMethod(9, "nonclustered columnstore"))
                .isEqualTo("NONCLUSTERED COLUMNSTORE");
    }
}
