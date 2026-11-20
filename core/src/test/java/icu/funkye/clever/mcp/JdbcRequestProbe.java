package icu.funkye.clever.mcp;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/** Test-only global window: captures JDBC work on the Netty worker, not just the test thread. */
final class JdbcRequestProbe {
    private final AtomicBoolean measuring = new AtomicBoolean();
    private final LongAdder connections = new LongAdder();
    private final LongAdder executions = new LongAdder();
    private final LongAdder commits = new LongAdder();
    private final DataSource source;

    JdbcRequestProbe(DataSource delegate) {
        source = proxy(DataSource.class, delegate);
    }

    DataSource dataSource() {
        return source;
    }

    synchronized void start() {
        if (measuring.get()) throw new IllegalStateException("measurement already started");
        connections.reset();
        executions.reset();
        commits.reset();
        measuring.set(true);
    }

    synchronized Counts stop() {
        if (!measuring.compareAndSet(true, false)) throw new IllegalStateException("measurement not started");
        return new Counts(connections.sum(), executions.sum(), commits.sum());
    }

    record Counts(long connections, long executions, long commits) {}

    private <T> T proxy(Class<T> type, T delegate) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, args) -> {
            String name = method.getName();
            // Unwrap would bypass instrumentation; a test must explicitly model such a driver path.
            if (name.equals("unwrap")) throw new java.sql.SQLException("JDBC probe does not allow unwrap");
            if (name.equals("isWrapperFor")) return false;
            if (measuring.get()) {
                if (type == DataSource.class && name.equals("getConnection")) connections.increment();
                if (type == Connection.class && name.equals("commit")) commits.increment();
                if (Statement.class.isAssignableFrom(type) && name.startsWith("execute")) executions.increment();
            }
            Object result = invoke(delegate, method, args);
            if (result instanceof Connection connection) return proxy(Connection.class, connection);
            if (result instanceof CallableStatement statement) return proxy(CallableStatement.class, statement);
            if (result instanceof PreparedStatement statement) return proxy(PreparedStatement.class, statement);
            if (result instanceof Statement statement) return proxy(Statement.class, statement);
            return result;
        }));
    }

    private static Object invoke(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
