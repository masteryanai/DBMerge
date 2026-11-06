package com.dbm.ddl;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbm.domain.DbType;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDef;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 视图重建相关：真实库的 ASRS_FAULT_TIME_V 使用显式列名列表
 * {@code CREATE VIEW v (FACILITY_ID,FAULT_DURATION) AS ...}，重建时必须保留，
 * 否则依赖视图会报 "Invalid column name"。
 */
class DdlViewDefinitionTest {

    private final SqlServerDdlGenerator generator = new SqlServerDdlGenerator();

    private static TableDef view(String definitionLine) {
        return TableDef.builder()
                .schema("dbo")
                .name("ASRS_FAULT_TIME_V")
                .tableType("VIEW")
                .definition(List.of(definitionLine, "select a.MTS_ID as x", "from [dbo].[MFC_KPI_MEANS_OF_TRANSPORT] a;"))
                .build();
    }

    @Test
    @DisplayName("视图显式列名列表被保留在 CREATE VIEW 语句中")
    void keepsExplicitColumnList() {
        TableDef v = view("CREATE VIEW ASRS_FAULT_TIME_V (FACILITY_ID,FAULT_DURATION) AS select 1 as x");
        SqlStatement stmt = generator.createView(v);
        assertThat(stmt).isNotNull();
        assertThat(stmt.getSql())
                .startsWith("CREATE VIEW [dbo].[ASRS_FAULT_TIME_V] (FACILITY_ID,FAULT_DURATION) AS")
                .doesNotContain("CREATE VIEW ASRS_FAULT_TIME_V");
    }

    @Test
    @DisplayName("视图没有列名列表时不会多出空括号")
    void noColumnListWhenAbsent() {
        TableDef v = view("CREATE VIEW [dbo].[ASRS_FAULT_TIME_V] AS select 1 as x");
        SqlStatement stmt = generator.createView(v);
        assertThat(stmt).isNotNull();
        assertThat(stmt.getSql()).startsWith("CREATE VIEW [dbo].[ASRS_FAULT_TIME_V] AS");
        assertThat(stmt.getSql()).doesNotContain(")  AS");
    }

    @Test
    @DisplayName("DdlSupport.viewColumnList 解析列名列表与视图体")
    void viewColumnListParsed() {
        TableDef v = view("CREATE VIEW ASRS_FAULT_TIME_V (FACILITY_ID,FAULT_DURATION) AS select 1 as x");
        assertThat(DdlSupport.viewColumnList(v)).isEqualTo("(FACILITY_ID,FAULT_DURATION)");
        assertThat(DdlSupport.viewDefinition(v, DbType.SQLSERVER)).startsWith("select 1 as x");
        TableDef plain = view("CREATE VIEW ASRS_FAULT_TIME_V AS select 1 as x");
        assertThat(DdlSupport.viewColumnList(plain)).isNull();
    }

    @Test
    @DisplayName("带注释头的视图定义同样能裁掉前缀并保留列名列表")
    void commentHeaderHandled() {
        TableDef v = view("-- 说明：故障时长视图\nCREATE VIEW ASRS_FAULT_TIME_V (FACILITY_ID) AS select 1 as x");
        assertThat(DdlSupport.viewColumnList(v)).isEqualTo("(FACILITY_ID)");
        assertThat(DdlSupport.viewDefinition(v, DbType.SQLSERVER)).startsWith("select 1 as x");
    }
    @Test
    @DisplayName("双引号视图名 + 列名列表（真实库 COR_LUM_GROUP_LUT_CAPACITY_V 形态）也能识别")
    void doubleQuotedViewName() {
        TableDef v = view("-- 说明行\n-- 第二行说明\n CREATE VIEW \"COR_LUM_GROUP_LUT_CAPACITY_V\"\n(\"VIEW_KEY\", \"GROUP_PK\")\nAS SELECT 1 AS VIEW_KEY");
        assertThat(DdlSupport.viewColumnList(v)).isEqualTo("(\"VIEW_KEY\", \"GROUP_PK\")");
        String def = DdlSupport.viewDefinition(v, DbType.SQLSERVER);
        assertThat(def).startsWith("SELECT 1 AS VIEW_KEY");
        assertThat(def).doesNotContain("CREATE VIEW");
    }
}
