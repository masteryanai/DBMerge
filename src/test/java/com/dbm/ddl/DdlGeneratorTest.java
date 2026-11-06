package com.dbm.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.ConstraintType;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexColumn;
import com.dbm.domain.IndexDef;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDef;

/**
 * DDL 生成器单元测试：覆盖四方言差异、计算列、identity、复合主键、复杂 CHECK、
 * 默认值、索引 INCLUDE/WHERE、视图与跨方言类型映射。
 */
class DdlGeneratorTest {

    private final DdlGeneratorRegistry registry = new DdlGeneratorRegistry(List.of(
            new SqlServerDdlGenerator(),
            new MySqlDdlGenerator(),
            new PostgreSqlDdlGenerator(),
            new OracleDdlGenerator()));

    private DdlGenerator generator(DbType type) {
        return registry.forType(type);
    }

    private static ColumnDef column(String name, String dataType, String rawType, int ordinal,
                                    boolean nullable) {
        return ColumnDef.builder().name(name).dataType(dataType).rawType(rawType).ordinal(ordinal)
                .nullable(nullable).build();
    }

    /** 构造带复合主键、唯一约束、复杂 CHECK、计算列、默认值、INCLUDE/WHERE 索引的订单表。 */
    private static TableDef orderTable() {
        List<ColumnDef> columns = new ArrayList<>();
        columns.add(ColumnDef.builder().name("ID").dataType("BIGINT").rawType("bigint").ordinal(1)
                .nullable(false).identity(true).comment("主键").build());
        columns.add(ColumnDef.builder().name("ORDER_NO").dataType("NVARCHAR").rawType("nvarchar(64)")
                .ordinal(2).nullable(false).defaultValue("'UNKNOWN'").comment("订单号").build());
        columns.add(ColumnDef.builder().name("AMOUNT").dataType("DECIMAL").rawType("decimal(18,2)")
                .ordinal(3).nullable(true).defaultValue("0").build());
        columns.add(ColumnDef.builder().name("TOTAL").dataType("DECIMAL").rawType("decimal(18,2)")
                .ordinal(4).nullable(true).computed(true).generatedExpression("[AMOUNT]*2").build());
        columns.add(ColumnDef.builder().name("CREATED_AT").dataType("DATETIME2").rawType("datetime2(7)")
                .ordinal(5).nullable(true).defaultValue("sysdatetime()").build());
        columns.add(ColumnDef.builder().name("STATUS").dataType("NVARCHAR").rawType("nvarchar(16)")
                .ordinal(6).nullable(true).defaultValue("'NEW'").build());
        columns.add(ColumnDef.builder().name("NOTE").dataType("NVARCHAR").rawType("nvarchar(200)")
                .ordinal(7).nullable(true).comment("备注").build());

        List<IndexDef> indexes = new ArrayList<>();
        indexes.add(IndexDef.builder().name("PK_T_ORDER").primary(true).unique(true).clustered(true)
                .columns(List.of(
                        IndexColumn.builder().name("ID").descending(false).build(),
                        IndexColumn.builder().name("ORDER_NO").descending(false).build()))
                .build());
        indexes.add(IndexDef.builder().name("UK_T_ORDER_NO").unique(true).clustered(false)
                .columns(List.of(IndexColumn.builder().name("ORDER_NO").descending(false).build()))
                .build());
        indexes.add(IndexDef.builder().name("IX_T_ORDER_STATUS").clustered(false)
                .columns(List.of(IndexColumn.builder().name("STATUS").descending(true).build()))
                .filter("[STATUS]='NEW'")
                .build());
        indexes.add(IndexDef.builder().name("IX_T_ORDER_NOTE").clustered(false).method("btree")
                .columns(List.of(
                        IndexColumn.builder().name("ORDER_NO").descending(false).build(),
                        IndexColumn.builder().name("NOTE").descending(false).included(true).build()))
                .build());

        List<ConstraintDef> constraints = new ArrayList<>();
        constraints.add(ConstraintDef.builder().name("PK_T_ORDER").type(ConstraintType.PRIMARY_KEY)
                .columns(List.of("ID", "ORDER_NO")).build());
        constraints.add(ConstraintDef.builder().name("UK_T_ORDER_NO").type(ConstraintType.UNIQUE)
                .columns(List.of("ORDER_NO")).build());
        constraints.add(ConstraintDef.builder().name("CK_T_ORDER_AMOUNT").type(ConstraintType.CHECK)
                .expression("([AMOUNT] >= 0 AND [STATUS] <> 'BAD')").build());
        constraints.add(ConstraintDef.builder().name("FK_T_ORDER_STATUS").type(ConstraintType.FOREIGN_KEY)
                .columns(List.of("STATUS")).refSchema("dbo").refTable("T_STATUS")
                .refColumns(List.of("CODE")).onDelete("CASCADE").onUpdate("NO ACTION").build());
        constraints.add(ConstraintDef.builder().name("DF_T_ORDER_STATUS").type(ConstraintType.DEFAULT)
                .columns(List.of("STATUS")).expression("'NEW'").build());

        return TableDef.builder().schema("dbo").name("T_ORDER").tableType("TABLE").comment("订单表")
                .columns(columns).indexes(indexes).constraints(constraints).build();
    }

    private static String sqlOf(List<SqlStatement> statements) {
        StringBuilder sb = new StringBuilder();
        for (SqlStatement statement : statements) {
            if (statement != null) {
                sb.append(statement.getSql()).append(";\n");
            }
        }
        return sb.toString();
    }

    @Test
    void sqlServerCreateTableShouldUseIdentityClusteredDefaultAndComments() {
        DdlGenerator generator = generator(DbType.SQLSERVER);
        String sql = sqlOf(generator.createTable(orderTable()));

        assertTrue(sql.contains("CREATE TABLE [dbo].[T_ORDER]"), sql);
        assertTrue(sql.contains("[ID] bigint IDENTITY(1,1) NOT NULL"), sql);
        assertTrue(sql.contains("PRIMARY KEY CLUSTERED ([ID] ASC, [ORDER_NO] ASC)"), sql);
        assertTrue(sql.contains("DEFAULT 'UNKNOWN'"), sql);
        assertTrue(sql.contains("CHECK ([AMOUNT] >= 0 AND [STATUS] <> 'BAD')"), sql);
        assertTrue(sql.contains("sp_addextendedproperty"), sql);
        assertTrue(sql.contains("N'订单表'"), sql);
        assertTrue(sql.contains("N'备注'"), sql);
    }

    @Test
    void mySqlCreateTableShouldUseAutoIncrementInlineCommentAndComputedColumn() {
        DdlGenerator generator = generator(DbType.MYSQL);
        String sql = sqlOf(generator.createTable(orderTable()));

        assertTrue(sql.contains("CREATE TABLE `dbo`.`T_ORDER`"), sql);
        assertTrue(sql.contains("AUTO_INCREMENT"), sql);
        assertTrue(sql.contains(") COMMENT='订单表'"), sql);
        assertTrue(sql.contains("COMMENT '备注'"), sql);
        assertTrue(sql.contains("GENERATED ALWAYS AS (`AMOUNT`*2) STORED"), sql);
        // MySQL 的 DATETIME 小数秒精度上限为 6
        assertFalse(sql.contains("DATETIME(7)"), sql);
    }

    @Test
    void oracleCreateTableShouldMapTypesAndUseIdentity() {
        DdlGenerator generator = generator(DbType.ORACLE);
        String sql = sqlOf(generator.createTable(orderTable()));

        assertTrue(sql.contains("NVARCHAR2(64)"), sql);
        assertTrue(sql.contains("GENERATED BY DEFAULT AS IDENTITY"), sql);
        assertTrue(sql.contains("GENERATED ALWAYS AS (\"AMOUNT\"*2) VIRTUAL"), sql);
        assertTrue(sql.contains("COMMENT ON TABLE"), sql);
        // Oracle 约束列不允许 ASC/DESC
        assertTrue(sql.contains("PRIMARY KEY (\"ID\", \"ORDER_NO\")"), sql);
    }

    @Test
    void postgreSqlCreateTableShouldUseIdentityAndNoAscInConstraints() {
        DdlGenerator generator = generator(DbType.POSTGRESQL);
        String sql = sqlOf(generator.createTable(orderTable()));

        assertTrue(sql.contains("GENERATED BY DEFAULT AS IDENTITY"), sql);
        assertTrue(sql.contains("GENERATED ALWAYS AS (\"AMOUNT\"*2) STORED"), sql);
        assertTrue(sql.contains("PRIMARY KEY (\"ID\", \"ORDER_NO\")"), sql);
        assertFalse(sql.contains("PRIMARY KEY (\"ID\" ASC"), sql);
        // SQL Server 的排序规则不应出现在 PostgreSQL 脚本里
        assertFalse(sql.contains("COLLATE SQL_"), sql);
    }

    @Test
    void createIndexShouldHonorUniqueClusteredIncludeAndFilter() {
        DdlGenerator sqlServer = generator(DbType.SQLSERVER);
        String sqlServerIndex = sqlOf(sqlServer.createIndexes(orderTable()));
        assertTrue(sqlServerIndex.contains("CREATE INDEX [IX_T_ORDER_STATUS] ON [dbo].[T_ORDER] ([STATUS] DESC)"),
                sqlServerIndex);
        assertTrue(sqlServerIndex.contains("WHERE ([STATUS]='NEW')"), sqlServerIndex);

        DdlGenerator postgres = generator(DbType.POSTGRESQL);
        String pgIndex = sqlOf(postgres.createIndexes(orderTable()));
        assertTrue(pgIndex.contains("INCLUDE"), pgIndex);
        assertTrue(pgIndex.contains("WHERE"), pgIndex);

        DdlGenerator mySql = generator(DbType.MYSQL);
        String mySqlIndex = sqlOf(mySql.createIndexes(orderTable()));
        assertTrue(mySqlIndex.contains("CREATE INDEX `IX_T_ORDER_STATUS`"), mySqlIndex);
        // 主键/唯一约束背后的索引不应重复创建
        assertFalse(mySqlIndex.contains("PK_T_ORDER"), mySqlIndex);
        assertFalse(mySqlIndex.contains("UK_T_ORDER_NO"), mySqlIndex);

        // 独立唯一索引（背后没有唯一约束）应生成 CREATE UNIQUE INDEX
        TableDef uniqueIndexTable = TableDef.builder().schema("dbo").name("T_UNIQUE_INDEX").tableType("TABLE")
                .columns(List.of(column("ID", "INT", "int", 1, false),
                        column("CODE", "NVARCHAR", "nvarchar(20)", 2, false)))
                .indexes(List.of(IndexDef.builder().name("UX_T_UNIQUE_INDEX_CODE").unique(true)
                        .clustered(false)
                        .columns(List.of(IndexColumn.builder().name("CODE").descending(false).build()))
                        .build()))
                .build();
        String mySqlUnique = sqlOf(mySql.createIndexes(uniqueIndexTable));
        assertTrue(mySqlUnique.contains("CREATE UNIQUE INDEX `UX_T_UNIQUE_INDEX_CODE`"), mySqlUnique);
    }

    @Test
    void alterHelpersShouldProduceDialectSyntax() {
        TableDef table = orderTable();
        ColumnDef added = ColumnDef.builder().name("NEW_FLAG").dataType("BIT").rawType("bit")
                .ordinal(8).nullable(true).defaultValue("0").build();

        assertTrue(generator(DbType.SQLSERVER).addColumn(table, added).get(0).getSql()
                .startsWith("ALTER TABLE [dbo].[T_ORDER] ADD [NEW_FLAG] bit NULL"));
        assertTrue(generator(DbType.MYSQL).addColumn(table, added).get(0).getSql()
                .contains("ADD `NEW_FLAG` TINYINT(1)"));
        assertTrue(generator(DbType.POSTGRESQL).addColumn(table, added).get(0).getSql()
                .contains("ADD \"NEW_FLAG\""));

        TableDef noIdentity = TableDef.builder().schema("dbo").name("T_ORDER").tableType("TABLE")
                .columns(List.of(column("ID", "BIGINT", "bigint", 1, false))).build();
        ColumnDef changed = ColumnDef.builder().name("ID").dataType("INT").rawType("int")
                .ordinal(1).nullable(false).build();
        assertFalse(generator(DbType.SQLSERVER).modifyColumn(noIdentity,
                column("ID", "BIGINT", "bigint", 1, false), changed).isEmpty());
        assertFalse(generator(DbType.MYSQL).modifyColumn(noIdentity,
                column("ID", "BIGINT", "bigint", 1, false), changed).isEmpty());
        assertFalse(generator(DbType.POSTGRESQL).modifyColumn(noIdentity,
                column("ID", "BIGINT", "bigint", 1, false), changed).isEmpty());

        // MySQL 外键用 DROP FOREIGN KEY，主键用 DROP PRIMARY KEY
        ConstraintDef foreignKey = ConstraintDef.builder().name("FK_X")
                .type(ConstraintType.FOREIGN_KEY).columns(List.of("ID")).build();
        assertTrue(generator(DbType.MYSQL).dropConstraint(noIdentity, foreignKey).getSql()
                .contains("DROP FOREIGN KEY"));
        ConstraintDef primaryKey = ConstraintDef.builder().name("PK_X")
                .type(ConstraintType.PRIMARY_KEY).columns(List.of("ID")).build();
        assertTrue(generator(DbType.MYSQL).dropConstraint(noIdentity, primaryKey).getSql()
                .contains("DROP PRIMARY KEY"));
    }

    @Test
    void tableWithoutPrimaryKeyShouldNotInventPrimaryKeyClause() {
        TableDef heap = TableDef.builder().schema("dbo").name("T_HEAP").tableType("TABLE")
                .columns(List.of(column("A", "INT", "int", 1, true),
                        column("B", "NVARCHAR", "nvarchar(10)", 2, true)))
                .build();
        for (DbType type : DbType.values()) {
            String sql = sqlOf(generator(type).createTable(heap));
            assertTrue(sql.contains("CREATE TABLE"), type + " 缺少 CREATE TABLE");
            assertFalse(sql.contains("PRIMARY KEY"), type + " 不应凭空生成主键");
        }
    }

    @Test
    void viewStatementsShouldUseDialectReplaceSyntax() {
        TableDef view = TableDef.builder().schema("dbo").name("V_ORDER").tableType("VIEW")
                .definition(List.of("CREATE VIEW [dbo].[V_ORDER] AS", "SELECT [ID] FROM [dbo].[T_ORDER]"))
                .build();

        assertTrue(generator(DbType.SQLSERVER).createView(view).getSql().contains("CREATE VIEW [dbo].[V_ORDER] AS"));
        assertTrue(generator(DbType.SQLSERVER).alterView(view).getSql().contains("CREATE OR ALTER VIEW"));
        assertTrue(generator(DbType.MYSQL).alterView(view).getSql().contains("CREATE OR REPLACE VIEW"));
        assertTrue(generator(DbType.POSTGRESQL).alterView(view).getSql().contains("CREATE OR REPLACE VIEW"));
        assertTrue(generator(DbType.ORACLE).alterView(view).getSql().contains("CREATE OR REPLACE VIEW"));
        // 跨方言时视图体里的 [ID] 应转换为目标方言引号
        String pgView = generator(DbType.POSTGRESQL).createView(view).getSql();
        assertFalse(pgView.contains("[ID]"), pgView);
        assertTrue(pgView.contains("\"ID\""), pgView);
    }

    @Test
    void sqlServerDefaultValueChangeShouldUseDynamicSqlAndSkipUnnecessaryAlterColumn() {
        DdlGenerator generator = generator(DbType.SQLSERVER);
        TableDef table = TableDef.builder().schema("dbo").name("T_DEFAULT").tableType("TABLE")
                .columns(List.of(column("STATUS", "NVARCHAR", "nvarchar(10)", 1, true))).build();
        ColumnDef oldColumn = ColumnDef.builder().name("STATUS").dataType("NVARCHAR")
                .rawType("nvarchar(10)").ordinal(1).nullable(true).defaultValue("'NEW'").build();
        ColumnDef newColumn = ColumnDef.builder().name("STATUS").dataType("NVARCHAR")
                .rawType("nvarchar(10)").ordinal(1).nullable(true).defaultValue("'ACTIVE'").build();

        // 只改默认值时不应生成 ALTER COLUMN（SQL Server 在列有索引依赖时会拒绝 ALTER COLUMN）
        List<SqlStatement> statements = generator.modifyColumn(table, oldColumn, newColumn);
        assertEquals(1, statements.size(), sqlOf(statements));
        String sql = statements.get(0).getSql();
        assertTrue(sql.contains("DECLARE @dbm_default sysname"), sql);
        assertTrue(sql.contains("sp_executesql"), sql);
        assertTrue(sql.contains("QUOTENAME(@dbm_default)"), sql);
        assertTrue(sql.contains("ADD DEFAULT ('ACTIVE') FOR [STATUS]"), sql);

        // 类型变化时仍生成 ALTER COLUMN，并顺带修改默认值
        ColumnDef typeChanged = ColumnDef.builder().name("STATUS").dataType("NVARCHAR")
                .rawType("nvarchar(20)").ordinal(1).nullable(true).defaultValue("'ACTIVE'").build();
        List<SqlStatement> both = generator.modifyColumn(table, oldColumn, typeChanged);
        assertEquals(2, both.size(), sqlOf(both));
        assertTrue(both.get(0).getSql().contains("ALTER COLUMN [STATUS] nvarchar(20)"), sqlOf(both));
        assertTrue(both.get(1).getSql().contains("ADD DEFAULT"), sqlOf(both));
    }

    @Test
    void longIdentifiersShouldBeQuotedWithoutTruncation() {
        String longName = "C".repeat(120);
        TableDef table = TableDef.builder().schema("dbo").name("T_LONG").tableType("TABLE")
                .columns(List.of(column(longName, "NVARCHAR", "nvarchar(10)", 1, true))).build();
        for (DbType type : DbType.values()) {
            String sql = sqlOf(generator(type).createTable(table));
            assertTrue(sql.contains(longName), type + " 长标识符丢失：" + sql);
        }
        assertTrue(sqlOf(generator(DbType.SQLSERVER).createTable(table)).contains("[" + longName + "]"));
        assertTrue(sqlOf(generator(DbType.MYSQL).createTable(table)).contains("`" + longName + "`"));
        assertTrue(sqlOf(generator(DbType.POSTGRESQL).createTable(table)).contains("\"" + longName + "\""));
    }

    @Test
    void complexCheckExpressionShouldBeTranslatedToTargetQuotes() {
        TableDef table = TableDef.builder().schema("dbo").name("T_CHECK").tableType("TABLE")
                .columns(List.of(column("A", "INT", "int", 1, true), column("B", "INT", "int", 2, true)))
                .constraints(List.of(ConstraintDef.builder().name("CK_T_CHECK")
                        .type(ConstraintType.CHECK)
                        .expression("([A] > 0 AND [B] < [A] * 2) OR [A] IS NULL").build()))
                .build();
        String pg = sqlOf(generator(DbType.POSTGRESQL).createTable(table));
        assertTrue(pg.contains("\"A\" > 0 AND \"B\" < \"A\" * 2"), pg);
        assertFalse(pg.contains("[A]"), pg);
        String oracle = sqlOf(generator(DbType.ORACLE).createTable(table));
        assertTrue(oracle.contains("\"A\" > 0"), oracle);
        assertFalse(oracle.contains("[A]"), oracle);
    }

    @Test
    void databaseAndTruncateStatementsShouldBeDialectAware() {
        TableDef table = orderTable();
        assertTrue(generator(DbType.SQLSERVER).createDatabase("dbm_test_x").getSql()
                .contains("CREATE DATABASE [dbm_test_x]"));
        assertTrue(generator(DbType.ORACLE).createDatabase("dbm_test_x") == null);
        assertTrue(generator(DbType.MYSQL).truncateTable(table).getSql().startsWith("TRUNCATE TABLE"));
        assertNotNull(generator(DbType.POSTGRESQL).dropTable(table));
        assertNull(generator(DbType.SQLSERVER).dropTable(null));
    }
}
