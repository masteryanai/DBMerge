package com.dbm.ddl;

import com.dbm.domain.ConflictDecision;
import com.dbm.domain.DataDiff;
import com.dbm.domain.DbType;
import com.dbm.domain.SqlScript;

import java.util.List;

/**
 * Turns a data comparison plus a user selection into INSERT/UPDATE/DELETE
 * statements (literal values, dialect quoted).
 * <p>
 * Row detail comes from {@code DataRowStore}; only tables selected in
 * {@link DataSelection} are rendered.
 * <p>
 * Contract owner: teammate {@code ddl}. Implemented as a Spring {@code @Service}.
 */
public interface DataScriptService {

    SqlScript buildScript(DataDiff diff, DataSelection selection, DbType targetDialect,
                          String targetDatabase, String sourceDatabase);

    /**
     * 与 {@link #buildScript(DataDiff, DataSelection, DbType, String, String)} 相同，
     * 但会套用合并引导里的唯一键冲突裁决：
     * <ul>
     *     <li>{@code UPDATE_BY_UK}：该行不生成 INSERT，改为按唯一索引 UPDATE 目标库已有行；</li>
     *     <li>{@code REMAP_PK}：先按唯一索引 DELETE 目标库旧行，再用基准库主键 INSERT（SQL Server
     *         包一层 {@code SET IDENTITY_INSERT}）；</li>
     *     <li>存在冲突但未裁决的行：跳过并给出 warning（合并在执行前还会被阻断）。</li>
     * </ul>
     * 未传裁决列表时行为与五参版本一致。
     */
    default SqlScript buildScript(DataDiff diff, DataSelection selection, DbType targetDialect,
                                  String targetDatabase, String sourceDatabase,
                                  List<ConflictDecision> conflictDecisions) {
        return buildScript(diff, selection, targetDialect, targetDatabase, sourceDatabase);
    }
}
