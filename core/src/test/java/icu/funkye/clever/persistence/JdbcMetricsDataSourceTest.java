package icu.funkye.clever.persistence;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcMetricsDataSourceTest {
    @Test
    void recordsConnectionAndPreparedStatementWithoutExposingSqlOrBindValues() throws Exception {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        DataSource observed = new JdbcMetricsDataSource(new FakeDataSource(), metrics);

        try (Connection connection = observed.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement("/* catalog */ SELECT id FROM clever_gateway WHERE id=?")) {
            statement.setString(1, "runtime-secret");
            statement.executeQuery();
            assertThat(statement.getConnection()).isSameAs(connection);
        }

        String exposition = metrics.prometheus();
        assertThat(exposition).contains("clever_jdbc_connection_acquires_total{outcome=\"success\"} 1");
        assertThat(exposition).contains("clever_jdbc_statements_total{operation=\"select\",outcome=\"success\"} 1");
        assertThat(exposition).doesNotContain("clever_gateway", "runtime-secret", "SELECT id");
    }

    @Test
    void classifiesOnlyBoundedSqlOperationFamilies() {
        assertThat(JdbcMetricsDataSource.classifySql("-- comment\n SELECT 1")).isEqualTo("select");
        assertThat(JdbcMetricsDataSource.classifySql("/* comment */ REPLACE INTO t VALUES (1)"))
                .isEqualTo("insert");
        assertThat(JdbcMetricsDataSource.classifySql("ALTER TABLE t ADD COLUMN x INT"))
                .isEqualTo("ddl");
        assertThat(JdbcMetricsDataSource.classifySql("WITH x AS (SELECT 1) SELECT * FROM x"))
                .isEqualTo("other");
        assertThat(JdbcMetricsDataSource.classifySql("attacker_controlled whatever"))
                .isEqualTo("other");
    }

    private static final class FakeDataSource implements DataSource {
        @Override
        public Connection getConnection() {
            return connection();
        }

        @Override
        public Connection getConnection(String username, String password) {
            return connection();
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not wrapped");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }

        private static Connection connection() {
            return (Connection) Proxy.newProxyInstance(
                    JdbcMetricsDataSourceTest.class.getClassLoader(),
                    new Class<?>[] {Connection.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "prepareStatement" -> preparedStatement();
                        case "close" -> null;
                        case "isClosed" -> false;
                        case "isWrapperFor" -> false;
                        case "unwrap" -> throw new SQLException("not wrapped");
                        default -> defaultValue(method.getReturnType());
                    });
        }

        private static PreparedStatement preparedStatement() {
            return (PreparedStatement) Proxy.newProxyInstance(
                    JdbcMetricsDataSourceTest.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "executeQuery" -> null;
                        case "close" -> null;
                        case "isWrapperFor" -> false;
                        case "unwrap" -> throw new SQLException("not wrapped");
                        default -> defaultValue(method.getReturnType());
                    });
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        if (type == char.class) return '\0';
        return null;
    }
}
