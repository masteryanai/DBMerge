package com.dbm.sync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.dbm.ddl.DataSelection;
import com.dbm.domain.DataDiff;
import com.dbm.domain.Profile;
import com.dbm.domain.TableDataDiff;
import com.dbm.domain.UniqueKeyConflict;

/**
 * 数据比对完成后的「唯一键冲突」自动检测。
 *
 * <p>主键仍然是数据行身份的第一判定；这里只回答一个问题：某张表的「待插入」行里，
 * 有多少行的唯一业务键在目标库中已经存在？这些行如果直接 INSERT 会在运行期报唯一键冲突，
 * 需要操作人员在合并引导里逐组裁决（按唯一键增量更新，或主键重映射）。</p>
 *
 * <p>检测逻辑复用 {@link UniqueKeyPrecheckService#precheck}，本类只负责：</p>
 * <ol>
 *   <li>构造「仅插入行」的选择条件并调用预检；</li>
 *   <li>把 {@link UniqueKeyPrecheckService.Report} 按表聚合写回 {@link DataDiff}（先清空旧值）；</li>
 *   <li>把候选过多、超时、连接失败等跳过信息返回给调用方写入 warnings。</li>
 * </ol>
 */
@Service
public class UniqueKeyConflictDetectionService {

    private static final Logger log = LoggerFactory.getLogger(UniqueKeyConflictDetectionService.class);

    private final UniqueKeyPrecheckService precheckService;

    public UniqueKeyConflictDetectionService(UniqueKeyPrecheckService precheckService) {
        this.precheckService = precheckService;
    }

    /** 一次检测的汇总结果。 */
    public record Result(int candidateTables,
                         int checkedTables,
                         int tablesWithConflicts,
                         long conflictRows,
                         List<String> skippedTables,
                         boolean truncated) {
    }

    /**
     * 对已保存的数据比对结果执行唯一键冲突检测，并把聚合结果写回 {@code diff}（调用方负责再保存）。
     *
     * @param target 目标库（数据要写入的一侧，即 diff 的 newProfile）
     * @param diff   数据比对结果
     */
    public Result detect(Profile target, DataDiff diff) {
        DataSelection selection = new DataSelection();
        selection.setIncludeInserts(true);
        selection.setIncludeUpdates(false);
        selection.setIncludeDeletes(false);
        UniqueKeyPrecheckService.Report report = precheckService.precheck(target, diff, selection);
        apply(diff, report);
        return new Result(report.candidateTables(), report.checkedTables(),
                report.conflictTables(), report.conflictRows(), report.skippedTables(), report.truncated());
    }

    /**
     * 把预检结果按表聚合写回 diff。包级可见，方便单测直接构造 Report 验证映射。
     */
    static void apply(DataDiff diff, UniqueKeyPrecheckService.Report report) {
        if (diff == null) {
            return;
        }
        Map<String, TableDataDiff> byKey = new LinkedHashMap<>();
        for (TableDataDiff table : diff.getTables()) {
            if (table == null) {
                continue;
            }
            table.setConflictRows(0);
            if (table.getConflicts() == null) {
                table.setConflicts(new ArrayList<>());
            } else {
                table.getConflicts().clear();
            }
            byKey.put(table.key(), table);
        }
        if (report == null || report.conflicts() == null) {
            return;
        }
        for (UniqueKeyPrecheckService.Conflict conflict : report.conflicts()) {
            if (conflict == null || conflict.table() == null) {
                continue;
            }
            TableDataDiff table = byKey.get(conflict.table());
            if (table == null) {
                log.debug("唯一键冲突检测返回了不在 diff 中的表：{}", conflict.table());
                continue;
            }
            List<String> columns = conflict.columns() == null ? new ArrayList<>() : new ArrayList<>(conflict.columns());
            List<String> keys = conflict.sampleKeys() == null ? new ArrayList<>() : new ArrayList<>(conflict.sampleKeys());
            table.getConflicts().add(UniqueKeyConflict.builder()
                    .indexName(conflict.indexName())
                    .filter(conflict.filter())
                    .columns(columns)
                    .conflictRows(conflict.conflictRows())
                    .sampleKey(conflict.sampleKey())
                    .keys(keys)
                    .build());
            table.setConflictRows(table.getConflictRows() + conflict.conflictRows());
        }
    }
}
