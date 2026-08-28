package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Opt-in smoke tests against real database engines.
 *
 * <p>The configured databases must be disposable Clever test databases because this test runs schema migrations.
 * CI can enable them with CLEVER_TEST_POSTGRES_URL / CLEVER_TEST_MYSQL_URL and matching USER/PASSWORD variables.</p>
 */
class JdbcCrossDatabaseIntegrationTest {
    @Test
    void postgresSchemaAndGeneratedKeysWhenConfigured() throws Exception {
        runConfigured("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlSchemaAndGeneratedKeysWhenConfigured() throws Exception {
        runConfigured("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void runConfigured(String engine, StandardDatabaseDialect expected) throws Exception {
        String url = System.getenv("CLEVER_TEST_" + engine + "_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "CLEVER_TEST_" + engine + "_URL is not configured");
        String user = valueOrEmpty(System.getenv("CLEVER_TEST_" + engine + "_USER"));
        String password = valueOrEmpty(System.getenv("CLEVER_TEST_" + engine + "_PASSWORD"));
        DataSource dataSource = new DriverManagerDataSource(url, user, password);

        try (Connection connection = dataSource.getConnection()) {
            assertThat(DatabaseDialectResolver.resolve(connection, "auto")).isEqualTo(expected);
        }

        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(dataSource, expected);
        migrator.migrate();
        migrator.migrate();
        assertThat(appliedMigrationCount(dataSource)).isGreaterThanOrEqualTo(4);

        String suffix = UUID.randomUUID().toString().replace("-", "");
        String gatewayId = UUID.randomUUID().toString();
        String resourceId = UUID.randomUUID().toString();
        String serverId = UUID.randomUUID().toString();
        String providerEntityId = "external-provider-" + "x".repeat(120) + suffix;
        String longUri = "https://portable.example/" + "x".repeat(5000) + "/" + suffix;
        long sequence = -1L;
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement gateway = connection.prepareStatement("""
                    INSERT INTO clever_gateway
                    (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                gateway.setString(1, gatewayId);
                gateway.setString(2, "portable-" + suffix);
                gateway.setString(3, "https://upstream.example/mcp");
                gateway.setString(4, "streamable_http");
                gateway.setString(5, "open");
                gateway.setBoolean(6, true);
                gateway.setString(7, "private");
                gateway.setString(8, "[]");
                gateway.setLong(9, 1L);
                gateway.setLong(10, 1L);
                gateway.setLong(11, 0L);
                assertThat(gateway.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement resource = connection.prepareStatement("""
                    INSERT INTO clever_resource
                    (id,gateway_id,uri,uri_hash,enabled,visibility,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """)) {
                resource.setString(1, resourceId);
                resource.setString(2, gatewayId);
                resource.setString(3, longUri);
                resource.setString(4, StableKeyHash.sha256(longUri));
                resource.setBoolean(5, true);
                resource.setString(6, "private");
                resource.setLong(7, 1L);
                resource.setLong(8, 1L);
                resource.setLong(9, 0L);
                assertThat(resource.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement event = connection.prepareStatement("""
                    INSERT INTO clever_notification_event
                    (event_type,required_permission,visibility,server_ids_json,created_at)
                    VALUES (?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                event.setString(1, "TOOLS_LIST_CHANGED");
                event.setString(2, "tools.read");
                event.setString(3, "private");
                event.setString(4, "[]");
                event.setLong(5, System.currentTimeMillis());
                assertThat(event.executeUpdate()).isEqualTo(1);
                try (ResultSet keys = event.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    sequence = keys.getLong(1);
                    assertThat(sequence).isPositive();
                }
            }
            try (PreparedStatement server = connection.prepareStatement("""
                    INSERT INTO clever_server
                    (id,name,tags_json,enabled,visibility,owner_id,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """)) {
                server.setString(1, serverId);
                server.setString(2, "portable-server-" + suffix);
                server.setString(3, "[]");
                server.setBoolean(4, true);
                server.setString(5, "private");
                server.setString(6, "portable-owner");
                server.setLong(7, 1L);
                server.setLong(8, 1L);
                server.setLong(9, 0L);
                assertThat(server.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement association = connection.prepareStatement(
                    "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES (?,?,?)")) {
                association.setString(1, serverId);
                association.setString(2, "tool");
                association.setString(3, providerEntityId);
                assertThat(association.executeUpdate()).isEqualTo(1);
            }
        } finally {
            try (Connection connection = dataSource.getConnection()) {
                if (sequence > 0) {
                    try (PreparedStatement deleteEvent = connection.prepareStatement(
                            "DELETE FROM clever_notification_event WHERE sequence=?")) {
                        deleteEvent.setLong(1, sequence);
                        deleteEvent.executeUpdate();
                    }
                }
                try (PreparedStatement deleteServer = connection.prepareStatement(
                        "DELETE FROM clever_server WHERE id=?")) {
                    deleteServer.setString(1, serverId);
                    deleteServer.executeUpdate();
                }
                try (PreparedStatement deleteGateway = connection.prepareStatement(
                        "DELETE FROM clever_gateway WHERE id=?")) {
                    deleteGateway.setString(1, gatewayId);
                    deleteGateway.executeUpdate();
                }
            }
        }
    }

    private static int appliedMigrationCount(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM clever_schema_version")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private record DriverManagerDataSource(String url, String user, String password) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, user, password); }
        @Override public Connection getConnection(String username, String secret) throws SQLException {
            return DriverManager.getConnection(url, username, secret);
        }
        @Override public PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) { DriverManager.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
