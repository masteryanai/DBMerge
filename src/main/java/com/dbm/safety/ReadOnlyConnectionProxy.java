package com.dbm.safety;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;

/**
 * Wraps a JDBC {@link Connection} in a proxy that refuses anything that could
 * mutate the database.
 *
 * <p>This is the enforcement point of the project's primary promise: the source
 * (old) database must never be modified. Every {@code Connection},
 * {@code Statement}, {@code PreparedStatement} and {@code DatabaseMetaData}
 * returned by this proxy re-checks the SQL text through
 * {@link SqlWriteDetector} before it reaches the driver.</p>
 *
 * <p>Additionally {@link #applySessionReadOnly(Connection, String)} enables the
 * server-side read-only mode where the dialect supports one (PostgreSQL,
 * MySQL), giving a second, database-enforced layer.</p>
 */
public final class ReadOnlyConnectionProxy {

    private ReadOnlyConnectionProxy() {
    }

    /** Wraps a live connection so that it can only ever run read-only SQL. */
    public static Connection wrap(Connection real, String label) {
        if (real == null) {
            throw new IllegalArgumentException("connection must not be null");
        }
        return (Connection) Proxy.newProxyInstance(
                ReadOnlyConnectionProxy.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new ConnectionHandler(real, label == null ? "source" : label));
    }

    /**
     * Enables server-side read-only enforcement where available. Best effort: a
     * failure is not fatal because the JDBC proxy still guards the connection.
     *
     * @return a short description of what was applied, for the audit log
     */
    public static String applySessionReadOnly(Connection raw, String productName) {
        String p = productName == null ? "" : productName.toLowerCase(Locale.ROOT);
        try {
            if (p.contains("postgres")) {
                try (Statement st = raw.createStatement()) {
                    st.execute("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY");
                }
                raw.setReadOnly(true);
                return "postgresql: session default transaction read only";
            }
            if (p.contains("mysql") || p.contains("mariadb")) {
                try (Statement st = raw.createStatement()) {
                    st.execute("SET SESSION TRANSACTION READ ONLY");
                }
                raw.setReadOnly(true);
                return "mysql: session transaction read only";
            }
            if (p.contains("microsoft") || p.contains("sql server")) {
                // SQL Server has no session-level read-only switch. The login used
                // for the source profile must not hold write permissions; the JDBC
                // proxy is the app-side guarantee.
                raw.setReadOnly(true);
                return "sqlserver: connection read-only hint (enforced by JDBC proxy)";
            }
            if (p.contains("oracle")) {
                raw.setReadOnly(true);
                return "oracle: connection read-only hint (enforced by JDBC proxy)";
            }
            raw.setReadOnly(true);
            return "generic: connection read-only hint";
        } catch (SQLException | RuntimeException e) {
            return "unavailable: " + e.getMessage();
        }
    }

    // ------------------------------------------------------------------ handlers

    private static final class ConnectionHandler extends GuardingHandler {
        private final String label;

        ConnectionHandler(Connection target, String label) {
            super(target);
            this.label = label;
        }

        @Override
        protected Object guarded(Proxy proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            Connection conn = (Connection) target;
            switch (name) {
                case "createStatement": {
                    Object st = invoke(method, args);
                    return wrapStatement((Statement) st, (Connection) proxy);
                }
                case "prepareStatement": {
                    if (args == null || args.length == 0 || !(args[0] instanceof String sql)) {
                        throw new ReadOnlyViolationException(
                                "只读连接不允许创建不带 SQL 的 PreparedStatement（" + label + "）");
                    }
                    SqlWriteDetector.assertReadOnly(sql);
                    Object ps = invoke(method, args);
                    return wrapPrepared((PreparedStatement) ps, (Connection) proxy, sql);
                }
                case "prepareCall": {
                    throw new ReadOnlyViolationException(
                            "只读连接不允许调用存储过程 / 函数（" + label + "）");
                }
                case "nativeSQL":
                    throw new ReadOnlyViolationException("只读连接不允许 nativeSQL（" + label + "）");
                case "setReadOnly": {
                    boolean ro = args != null && args.length == 1 && Boolean.TRUE.equals(args[0]);
                    if (!ro) {
                        throw new ReadOnlyViolationException(
                                "只读连接不允许取消只读标记（" + label + "）");
                    }
                    return null;
                }
                case "setAutoCommit": {
                    boolean auto = args != null && args.length == 1 && Boolean.TRUE.equals(args[0]);
                    if (!auto) {
                        throw new ReadOnlyViolationException(
                                "只读连接必须保持 autocommit，不允许开启手动事务（" + label + "）");
                    }
                    return null;
                }
                case "getMetaData": {
                    DatabaseMetaData md = conn.getMetaData();
                    return Proxy.newProxyInstance(
                            ReadOnlyConnectionProxy.class.getClassLoader(),
                            new Class<?>[]{DatabaseMetaData.class},
                            new MetaDataHandler(md, (Connection) proxy));
                }
                case "unwrap": {
                    throw new ReadOnlyViolationException("只读连接禁止 unwrap（" + label + "）");
                }
                case "isWrapperFor":
                    return false;
                default:
                    return invoke(method, args);
            }
        }
    }

    /** Guards {@link Statement} and {@link PreparedStatement}. */
    private static final class StatementHandler extends GuardingHandler {
        private final Connection proxyConnection;
        private final String preparedSql;
        private final boolean prepared;

        StatementHandler(Statement target, Connection proxyConnection, String preparedSql) {
            super(target);
            this.proxyConnection = proxyConnection;
            this.preparedSql = preparedSql;
            this.prepared = preparedSql != null;
        }

        @Override
        protected Object guarded(Proxy proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            switch (name) {
                case "execute":
                case "executeQuery":
                case "executeLargeUpdate":
                case "executeUpdate": {
                    // Prepared statements carry their SQL; plain statements pass it.
                    String sql = prepared ? preparedSql : firstString(args);
                    if (sql != null) {
                        SqlWriteDetector.assertReadOnly(sql);
                    }
                    if ("executeUpdate".equals(name) || "executeLargeUpdate".equals(name)) {
                        throw new ReadOnlyViolationException(
                                "只读连接不允许 executeUpdate");
                    }
                    return invoke(method, args);
                }
                case "addBatch": {
                    String sql = firstString(args);
                    if (sql != null) {
                        SqlWriteDetector.assertReadOnly(sql);
                    }
                    throw new ReadOnlyViolationException("只读连接不允许批量更新");
                }
                case "executeBatch":
                case "executeLargeBatch":
                    throw new ReadOnlyViolationException("只读连接不允许批量更新");
                case "getConnection":
                    return proxyConnection;
                case "getGeneratedKeys":
                    return null;
                case "unwrap": {
                    throw new ReadOnlyViolationException("只读连接禁止 unwrap");
                }
                case "isWrapperFor":
                    return false;
                default:
                    return invoke(method, args);
            }
        }
    }

    private static final class MetaDataHandler extends GuardingHandler {
        private final Connection proxyConnection;

        MetaDataHandler(DatabaseMetaData target, Connection proxyConnection) {
            super(target);
            this.proxyConnection = proxyConnection;
        }

        @Override
        protected Object guarded(Proxy proxy, Method method, Object[] args) throws Throwable {
            if ("getConnection".equals(method.getName())) {
                return proxyConnection;
            }
            return invoke(method, args);
        }
    }

    private static Statement wrapStatement(Statement st, Connection proxyConnection) {
        return (Statement) Proxy.newProxyInstance(
                ReadOnlyConnectionProxy.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                new StatementHandler(st, proxyConnection, null));
    }

    private static PreparedStatement wrapPrepared(PreparedStatement ps,
                                                  Connection proxyConnection,
                                                  String sql) {
        return (PreparedStatement) Proxy.newProxyInstance(
                ReadOnlyConnectionProxy.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                new StatementHandler(ps, proxyConnection, sql));
    }

    // ------------------------------------------------------------------- base

    private abstract static class GuardingHandler implements InvocationHandler {
        protected final Object target;

        GuardingHandler(Object target) {
            this.target = target;
        }

        @Override
        public final Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "equals":
                    return proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "ReadOnly(" + target + ")";
                default:
                    break;
            }
            return guarded((Proxy) proxy, method, args);
        }

        protected abstract Object guarded(Proxy proxy, Method method, Object[] args) throws Throwable;

        protected Object invoke(Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause() == null ? e : e.getCause();
            }
        }

        protected static String firstString(Object[] args) {
            if (args != null) {
                for (Object a : args) {
                    if (a instanceof String s) {
                        return s;
                    }
                }
            }
            return null;
        }
    }
}
