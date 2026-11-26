package icu.funkye.clever.persistence;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.logging.Logger;

/**
 * Dependency-free JDBC instrumentation boundary. SQL text and bind values are never exported; only a bounded
 * operation class is recorded.
 */
final class JdbcMetricsDataSource implements DataSource {
    private final DataSource delegate;
    private final PlatformRuntimeMetrics metrics;
    private final Object transactionAuthority;

    JdbcMetricsDataSource(DataSource delegate, PlatformRuntimeMetrics metrics) {
        this(delegate, metrics, null);
    }

    JdbcMetricsDataSource(DataSource delegate, PlatformRuntimeMetrics metrics, Object transactionAuthority) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.transactionAuthority = transactionAuthority;
    }

    boolean hasAuthority(Object authority) {
        return authority != null && transactionAuthority == authority;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return acquire(delegate::getConnection);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return acquire(() -> delegate.getConnection(username, password));
    }

    private Connection acquire(Callable<Connection> supplier) throws SQLException {
        long started = metrics.startTimer();
        try {
            Connection connection = supplier.call();
            if (connection == null) {
                metrics.observeJdbcConnectionAcquire("error", started);
                throw new SQLException("JDBC DataSource returned a null connection");
            }
            metrics.observeJdbcConnectionAcquire("success", started);
            return wrapConnection(connection);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/JdbcMetricsDataSource.java:64", e);
            metrics.observeJdbcConnectionAcquire("error", started);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/JdbcMetricsDataSource.java:69", e);
            metrics.observeJdbcConnectionAcquire("error", started);
            if (e instanceof RuntimeException runtime) throw runtime;
            throw new SQLException("Unable to acquire JDBC connection", e);
        }
    }

    private Connection wrapConnection(Connection connection) {
        if (connection == null) return null;
        return (Connection) Proxy.newProxyInstance(
                JdbcMetricsDataSource.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                new ConnectionHandler(connection, metrics));
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return delegate.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        delegate.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        delegate.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return delegate.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException {
        return delegate.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        if (iface.isInstance(delegate)) return iface.cast(delegate);
        return delegate.unwrap(iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this) || iface.isInstance(delegate) || delegate.isWrapperFor(iface);
    }

    static String classifySql(String sql) {
        if (sql == null) return "other";
        int index = skipPrefix(sql, 0);
        int start = index;
        while (index < sql.length() && Character.isLetter(sql.charAt(index))) index++;
        if (start == index) return "other";
        String keyword = sql.substring(start, index).toUpperCase(Locale.ROOT);
        return switch (keyword) {
            case "SELECT", "SHOW", "DESCRIBE", "DESC", "EXPLAIN" -> "select";
            case "INSERT", "REPLACE", "UPSERT" -> "insert";
            case "UPDATE" -> "update";
            case "DELETE" -> "delete";
            case "MERGE" -> "merge";
            case "CALL", "EXEC", "EXECUTE" -> "call";
            case "CREATE", "ALTER", "DROP", "TRUNCATE", "RENAME", "COMMENT", "GRANT", "REVOKE" -> "ddl";
            default -> "other";
        };
    }

    private static int skipPrefix(String sql, int start) {
        int index = start;
        while (index < sql.length()) {
            while (index < sql.length() && Character.isWhitespace(sql.charAt(index))) index++;
            if (index + 1 < sql.length() && sql.charAt(index) == '-' && sql.charAt(index + 1) == '-') {
                index += 2;
                while (index < sql.length() && sql.charAt(index) != '\n' && sql.charAt(index) != '\r') index++;
                continue;
            }
            if (index + 1 < sql.length() && sql.charAt(index) == '/' && sql.charAt(index + 1) == '*') {
                int end = sql.indexOf("*/", index + 2);
                if (end < 0) return sql.length();
                index = end + 2;
                continue;
            }
            return index;
        }
        return index;
    }

    private static final class ConnectionHandler implements InvocationHandler {
        private final Connection delegate;
        private final PlatformRuntimeMetrics metrics;

        private ConnectionHandler(Connection delegate, PlatformRuntimeMetrics metrics) {
            this.delegate = delegate;
            this.metrics = metrics;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("unwrap".equals(name) && args != null && args.length == 1 && args[0] instanceof Class<?> type) {
                if (type.isInstance(proxy)) return type.cast(proxy);
                if (type.isInstance(delegate)) return type.cast(delegate);
                return delegate.unwrap(type);
            }
            if ("isWrapperFor".equals(name) && args != null && args.length == 1 && args[0] instanceof Class<?> type) {
                return type.isInstance(proxy) || type.isInstance(delegate) || delegate.isWrapperFor(type);
            }
            try {
                Object result = method.invoke(delegate, args);
                if (result instanceof CallableStatement statement && isSqlFactory(name, args)) {
                    return wrapStatement(
                            statement, CallableStatement.class, sqlArgument(args), (Connection) proxy, metrics);
                }
                if (result instanceof PreparedStatement statement && isSqlFactory(name, args)) {
                    return wrapStatement(
                            statement, PreparedStatement.class, sqlArgument(args), (Connection) proxy, metrics);
                }
                if (result instanceof Statement statement && "createStatement".equals(name)) {
                    return wrapStatement(statement, Statement.class, null, (Connection) proxy, metrics);
                }
                return result;
            } catch (InvocationTargetException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/JdbcMetricsDataSource.java:196", e);
                throw e.getCause();
            }
        }

        private static boolean isSqlFactory(String name, Object[] args) {
            return ("prepareStatement".equals(name) || "prepareCall".equals(name))
                    && args != null
                    && args.length > 0
                    && args[0] instanceof String;
        }
    }

    private static Object wrapStatement(
            Statement statement,
            Class<?> primaryInterface,
            String preparedSql,
            Connection connectionProxy,
            PlatformRuntimeMetrics metrics) {
        String preparedOperation = classifySql(preparedSql);
        return Proxy.newProxyInstance(
                JdbcMetricsDataSource.class.getClassLoader(),
                new Class<?>[] {primaryInterface},
                new StatementHandler(statement, preparedOperation, preparedSql != null, connectionProxy, metrics));
    }

    private static final class StatementHandler implements InvocationHandler {
        private final Statement delegate;
        private final String preparedOperation;
        private final boolean prepared;
        private final Connection connectionProxy;
        private final PlatformRuntimeMetrics metrics;

        private StatementHandler(
                Statement delegate,
                String preparedOperation,
                boolean prepared,
                Connection connectionProxy,
                PlatformRuntimeMetrics metrics) {
            this.delegate = delegate;
            this.preparedOperation = preparedOperation;
            this.prepared = prepared;
            this.connectionProxy = connectionProxy;
            this.metrics = metrics;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("getConnection".equals(name) && (args == null || args.length == 0)) return connectionProxy;
            if ("unwrap".equals(name) && args != null && args.length == 1 && args[0] instanceof Class<?> type) {
                if (type.isInstance(proxy)) return type.cast(proxy);
                if (type.isInstance(delegate)) return type.cast(delegate);
                return delegate.unwrap(type);
            }
            if ("isWrapperFor".equals(name) && args != null && args.length == 1 && args[0] instanceof Class<?> type) {
                return type.isInstance(proxy) || type.isInstance(delegate) || delegate.isWrapperFor(type);
            }

            if (!isExecutionMethod(name)) return invokeDelegate(method, args);

            String operation = operationFor(name, args);
            long started = metrics.startTimer();
            try {
                Object result = invokeDelegate(method, args);
                metrics.observeJdbcStatement(operation, "success", started);
                return result;
            } catch (Throwable t) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/JdbcMetricsDataSource.java:265", t);
                metrics.observeJdbcStatement(operation, "error", started);
                throw t;
            }
        }

        private String operationFor(String method, Object[] args) {
            if (args != null && args.length > 0 && args[0] instanceof String sql) return classifySql(sql);
            if (("executeBatch".equals(method) || "executeLargeBatch".equals(method)) && !prepared) return "other";
            return prepared ? preparedOperation : "other";
        }

        private Object invokeDelegate(Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(delegate, args);
            } catch (InvocationTargetException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/JdbcMetricsDataSource.java:282", e);
                throw e.getCause();
            }
        }

        private static boolean isExecutionMethod(String name) {
            return "execute".equals(name)
                    || "executeQuery".equals(name)
                    || "executeUpdate".equals(name)
                    || "executeLargeUpdate".equals(name)
                    || "executeBatch".equals(name)
                    || "executeLargeBatch".equals(name);
        }
    }

    private static String sqlArgument(Object[] args) {
        return args != null && args.length > 0 && args[0] instanceof String sql ? sql : null;
    }
}
