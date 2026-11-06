package com.dbm.sync;

import com.dbm.domain.DbType;
import com.dbm.jdbc.JdbcUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 数据同步执行期的通用帮助方法：身份列探测、JDBC 参数绑定、分批执行。
 *
 * <p>行值在差异模型中统一为字符串（由 {@link JdbcUtil#readValue} 归一化），
 * 这里负责把字符串安全地绑定到 {@link PreparedStatement}：
 * 二进制（0x 前缀）解析为字节数组、NULL 使用 setNull、其余使用 setString。</p>
 */
public final class SyncSupport {

    private SyncSupport() {
    }

    /**
     * 探测目标表的身份列（自增列）。数据同步需要显式写回身份列时，
     * SQL Server 要求先开启 IDENTITY_INSERT。
     *
     * @return 身份列名列表，探测失败时返回空列表（不阻断同步）
     */
    public static List<String> identityColumns(Connection connection, DbType dbType,
                                               String schema, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        if (connection == null || dbType == null || table == null) {
            return columns;
        }
        switch (dbType) {
            case SQLSERVER -> {
                String sql = "SELECT c.name FROM sys.columns c "
                        + "JOIN sys.objects o ON o.object_id = c.object_id "
                        + "JOIN sys.schemas s ON s.schema_id = o.schema_id "
                        + "WHERE c.is_identity = 1 AND s.name = ? AND o.name = ?";
                collect(connection, sql, schema == null ? "dbo" : schema, table, columns);
            }
            case MYSQL -> {
                String sql = "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                        + "WHERE EXTRA LIKE '%auto_increment%' AND TABLE_SCHEMA = ? AND TABLE_NAME = ?";
                collect(connection, sql, schema, table, columns);
            }
            case POSTGRESQL -> {
                String sql = "SELECT column_name FROM information_schema.columns "
                        + "WHERE (is_identity = 'YES' OR column_default LIKE 'nextval%') "
                        + "AND table_schema = ? AND table_name = ?";
                collect(connection, sql, schema == null ? "public" : schema, table, columns);
            }
            case ORACLE -> {
                String sql = "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS "
                        + "WHERE IDENTITY_COLUMN = 'YES' AND OWNER = ? AND TABLE_NAME = ?";
                collect(connection, sql, schema == null ? "" : schema.toUpperCase(), table.toUpperCase(), columns);
            }
            default -> {
                // 不支持的方言：返回空列表
            }
        }
        return columns;
    }

    private static void collect(Connection connection, String sql, String schema, String table,
                                List<String> columns) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        columns.add(name);
                    }
                }
            }
        } catch (SQLException ex) {
            // 身份列探测属于优化信息，失败不阻断同步，交由调用方记录日志
            columns.clear();
        }
    }

    /**
     * 按差异模型中的字符串值绑定一个 JDBC 参数。
     *
     * <p>特殊值处理：null → setNull(VARCHAR)；0x 十六进制 → setBytes；
     * 被截断的二进制（以 ... 结尾）无法还原，抛出 {@link IllegalStateException} 防止写坏数据。</p>
     */
    public static void bind(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, java.sql.Types.VARCHAR);
            return;
        }
        if (SqlValue.isBinary(value)) {
            if (SqlValue.isTruncatedBinary(value)) {
                throw new IllegalStateException("二进制列的值已被截断，无法安全同步，请在比对参数中关闭截断或手工处理");
            }
            statement.setBytes(index, SqlValue.binaryBytes(value));
            return;
        }
        statement.setString(index, value);
    }

    /** 执行当前批次；空批次返回 0。 */
    public static int flush(PreparedStatement statement) throws SQLException {
        int[] counts = statement.executeBatch();
        int total = 0;
        for (int count : counts) {
            if (count > 0) {
                total += count;
            } else if (count == 0) {
                total += 1;
            }
        }
        if (counts.length == 0) {
            return 0;
        }
        // 部分驱动返回 SUCCESS_NO_INFO(-2) 时不代表零行，按已提交的批次数估算
        boolean allUnknown = true;
        for (int count : counts) {
            if (count >= 0) {
                allUnknown = false;
                break;
            }
        }
        return allUnknown ? counts.length : total;
    }

    /** 二进制值判定与解析工具（与 ddl 包的 SqlValueRenderer 保持同一规则）。 */
    private static final class SqlValue {
        private SqlValue() {
        }

        static boolean isBinary(String value) {
            if (value == null || !value.startsWith("0x") || value.length() <= 2) {
                return false;
            }
            String body = value.substring(2);
            boolean truncated = body.endsWith("...");
            if (truncated) {
                body = body.substring(0, body.length() - 3);
            }
            if (body.length() % 2 != 0) {
                return false;
            }
            for (int i = 0; i < body.length(); i++) {
                char c = body.charAt(i);
                boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                if (!hex) {
                    return false;
                }
            }
            return true;
        }

        static boolean isTruncatedBinary(String value) {
            return value != null && value.startsWith("0x") && value.endsWith("...");
        }

        static byte[] binaryBytes(String value) {
            String body = value.substring(2);
            if (body.endsWith("...")) {
                body = body.substring(0, body.length() - 3);
            }
            int length = body.length() / 2;
            byte[] bytes = new byte[length];
            for (int i = 0; i < length; i++) {
                bytes[i] = (byte) Integer.parseInt(body.substring(i * 2, i * 2 + 2), 16);
            }
            return bytes;
        }
    }
}
