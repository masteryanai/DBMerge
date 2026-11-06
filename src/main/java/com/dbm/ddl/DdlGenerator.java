package com.dbm.ddl;

import java.util.Collection;
import java.util.List;

import com.dbm.domain.ColumnDef;
import com.dbm.domain.ConstraintDef;
import com.dbm.domain.DbType;
import com.dbm.domain.IndexDef;
import com.dbm.domain.SqlStatement;
import com.dbm.domain.TableDef;

/**
 * 单一数据库方言的 DDL 生成器。
 *
 * <p>每种数据库一个实现（SQL Server / MySQL / PostgreSQL / Oracle），
 * 全部 DDL 文本都在实现中生成，Service 层只负责编排语句顺序与选择过滤。
 * 生成的 {@link SqlStatement} 会带上 Kind、Risk、中文描述与分组（section），
 * 便于前端预览与审计。</p>
 *
 * <p>约定：</p>
 * <ul>
 *   <li>表名统一使用 {@code schema.table} 限定（MySQL 的 schema 即 database）；</li>
 *   <li>标识符一律由 {@link com.dbm.jdbc.DbDialect#quote(DbType, String)} 转义；</li>
 *   <li>主键、唯一约束、检查约束、默认值内嵌在 CREATE TABLE 中，
 *       外键由 {@link #addConstraint(TableDef, ConstraintDef)} 单独生成（复制库/结构同步时可控制顺序）；</li>
 *   <li>无法安全生成的语句返回 {@code null} 或空列表，由上层记录 warning。</li>
 * </ul>
 */
public interface DdlGenerator {

    /** 该生成器对应的数据库类型。 */
    DbType dbType();

    /** 数据库类型的中文显示名（用于日志与描述）。 */
    String displayName();

    /** 该方言的列注释是否内嵌在列定义中（仅 MySQL 为 true）。 */
    default boolean inlineComments() {
        return false;
    }

    /* ------------------------------------------------------------------ 表 */

    /**
     * 生成建表语句（列 + 主键 + 唯一/检查约束 + 默认值，外键除外）。
     *
     * <p>返回的第一条语句是 {@code CREATE TABLE}，其后可能是表/列注释语句
     * （SQL Server 扩展属性、PostgreSQL/Oracle 的 COMMENT ON）；MySQL 注释内嵌。</p>
     */
    List<SqlStatement> createTable(TableDef table);

    /** 生成所有「非约束内嵌索引」的 CREATE INDEX 语句（跳过主键索引与唯一约束背后的索引）。 */
    List<SqlStatement> createIndexes(TableDef table);

    /** 生成单条 CREATE INDEX 语句；无需生成时返回 {@code null}。 */
    SqlStatement createIndex(TableDef table, IndexDef index);

    /** 生成给定约束的 ADD CONSTRAINT 语句（含主键/唯一/外键/检查/默认值）。 */
    List<SqlStatement> addConstraints(TableDef table, Collection<ConstraintDef> constraints);

    /** 生成单条 ADD CONSTRAINT 语句；无法生成时返回 {@code null}。 */
    SqlStatement addConstraint(TableDef table, ConstraintDef constraint);

    /** 生成 DROP CONSTRAINT 语句；无法生成时返回 {@code null}。 */
    SqlStatement dropConstraint(TableDef table, ConstraintDef constraint);

    /** 生成 DROP INDEX 语句；无法生成时返回 {@code null}。 */
    SqlStatement dropIndex(TableDef table, IndexDef index);

    /** 生成 DROP TABLE 语句。 */
    SqlStatement dropTable(TableDef table);

    /* ---------------------------------------------------------------- 列 */

    /**
     * 生成新增列语句（可能包含一条 ALTER TABLE 与一条列注释语句）。
     */
    List<SqlStatement> addColumn(TableDef table, ColumnDef column);

    /**
     * 生成修改列语句。
     *
     * <p>不同方言差异较大：SQL Server 使用 {@code ALTER COLUMN}（无法改默认值），
     * MySQL 使用 {@code MODIFY COLUMN} 重写完整列定义，
     * PostgreSQL 拆成 TYPE / SET NOT NULL / SET DEFAULT 多条，
     * Oracle 使用 {@code MODIFY (...)}。</p>
     *
     * @return 语句列表；无法用脚本安全完成时返回空列表（上层记录 warning）
     */
    List<SqlStatement> modifyColumn(TableDef table, ColumnDef oldColumn, ColumnDef newColumn);

    /** 生成删除列语句。 */
    SqlStatement dropColumn(TableDef table, ColumnDef column);

    /* --------------------------------------------------------------- 注释 */

    /** 生成表注释语句；update=true 表示表已存在（需要更新而不是首次添加）。 */
    List<SqlStatement> tableComments(TableDef table, boolean update);

    /** 生成列注释语句；update=true 表示列已存在。 */
    List<SqlStatement> columnComments(TableDef table, ColumnDef column, boolean update);

    /* --------------------------------------------------------------- 视图 */

    /** 生成 CREATE VIEW 语句。 */
    SqlStatement createView(TableDef view);

    /** 生成「修改视图」语句（SQL Server 用 CREATE OR ALTER，其余用 CREATE OR REPLACE）。 */
    SqlStatement alterView(TableDef view);

    /** 生成 DROP VIEW 语句。 */
    SqlStatement dropView(TableDef view);

    /* --------------------------------------------------------------- 库 */

    /** 生成 CREATE DATABASE 语句；方言不支持时返回 {@code null}。 */
    SqlStatement createDatabase(String databaseName);

    /** 生成 DROP DATABASE 语句；方言不支持时返回 {@code null}。 */
    SqlStatement dropDatabase(String databaseName);

    /** 生成 TRUNCATE TABLE 语句。 */
    SqlStatement truncateTable(TableDef table);
}
