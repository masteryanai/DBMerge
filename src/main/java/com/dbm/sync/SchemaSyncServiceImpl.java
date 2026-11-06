package com.dbm.sync;

import com.dbm.domain.Profile;
import com.dbm.domain.SqlStatement;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.jdbc.JdbcUtil;
import com.dbm.safety.AuditService;
import com.dbm.service.ProgressSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 结构同步服务实现：把结构脚本按语句顺序逐条应用到目标库（新库）。
 *
 * <p>安全约束：写入连接统一通过 {@link ConnectionFactory#openWritable(Profile, String)} 获取，
 * 由 DatabaseGuard 拒绝旧库（OLD）、只读库与受保护库；每条语句执行前写审计日志。
 * 整批语句在同一事务中按顺序执行，任一语句失败立即停止、回滚并抛出带语句文本的异常。</p>
 */
@Service
public class SchemaSyncServiceImpl implements SchemaSyncService {

    private static final Logger log = LoggerFactory.getLogger(SchemaSyncServiceImpl.class);

    private final ConnectionFactory connectionFactory;
    private final AuditService auditService;

    public SchemaSyncServiceImpl(ConnectionFactory connectionFactory, AuditService auditService) {
        this.connectionFactory = connectionFactory;
        this.auditService = auditService;
    }

    @Override
    public int apply(Profile target, List<SqlStatement> statements, ProgressSink sink) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("目标数据库连接不能为空");
        }
        ProgressSink progress = sink == null ? ProgressSink.NOOP : sink;
        List<SqlStatement> executable = executableStatements(statements);
        if (executable.isEmpty()) {
            progress.log("没有可执行的结构变更语句");
            return 0;
        }

        Connection connection = null;
        int executed = 0;
        try {
            connection = connectionFactory.openWritable(target, "SCHEMA_SYNC");
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (Statement jdbcStatement = connection.createStatement()) {
                for (int i = 0; i < executable.size(); i++) {
                    SqlStatement item = executable.get(i);
                    progress.checkCancelled();
                    auditService.info("SCHEMA_SYNC", item.targetDisplay(),
                            "执行结构变更：" + item.getDescription() + "；SQL：" + item.getSql());
                    progress.log("执行结构变更 [" + (i + 1) + "/" + executable.size() + "]："
                            + item.getDescription());
                    try {
                        jdbcStatement.execute(item.getSql());
                        executed++;
                    } catch (SQLException ex) {
                        rollbackQuietly(connection);
                        String message = "结构同步失败，已按顺序停止在第 " + (i + 1) + " 条语句"
                                + "（" + item.getDescription() + "）：" + item.getSql()
                                + "；原因：" + ex.getMessage();
                        auditService.error("SCHEMA_SYNC", item.targetDisplay(), message);
                        throw new IllegalStateException(message, ex);
                    }
                    progress.progress(i + 1, executable.size(), "已应用结构变更 " + (i + 1) + "/" + executable.size());
                }
            }
            try {
                connection.commit();
            } catch (SQLException ex) {
                rollbackQuietly(connection);
                throw new IllegalStateException("结构同步提交失败，已回滚：" + ex.getMessage(), ex);
            } finally {
                try {
                    connection.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // 连接即将关闭，恢复自动提交失败不影响结果
                }
            }
            auditService.allowed("SCHEMA_SYNC", target.displayName(),
                    "结构同步完成，成功执行 " + executed + " 条语句");
            progress.progress(executable.size(), executable.size(), "结构同步完成");
            return executed;
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new IllegalStateException("结构同步执行失败：" + ex.getMessage(), ex);
        } finally {
            JdbcUtil.closeQuietly(connection);
        }
    }

    /** 过滤空 SQL 与 disabled 语句。 */
    private List<SqlStatement> executableStatements(List<SqlStatement> statements) {
        List<SqlStatement> result = new ArrayList<>();
        if (statements == null) {
            return result;
        }
        int disabled = 0;
        for (SqlStatement statement : statements) {
            if (statement == null) {
                continue;
            }
            if (!statement.isEnabled()) {
                disabled++;
                continue;
            }
            if (statement.getSql() == null || statement.getSql().isBlank()) {
                continue;
            }
            result.add(statement);
        }
        if (disabled > 0) {
            log.info("结构同步跳过 {} 条被禁用的语句", disabled);
        }
        return result;
    }

    private void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ex) {
            log.warn("结构同步回滚失败：{}", ex.getMessage());
        }
    }
}
