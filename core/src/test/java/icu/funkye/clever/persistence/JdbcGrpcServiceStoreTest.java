package icu.funkye.clever.persistence;

import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcGrpcServiceStoreTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void grpcModuleIsMysqlPortableEncryptsMetadataAndUsesOptimisticLocking() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:grpc_store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new GrpcJdbcModule())).migrate();
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcGrpcServiceStore store = new JdbcGrpcServiceStore(ds, cipher);
        var metadata = JSON.createObjectNode()
                .put("authorization", "Bearer grpc-secret")
                .put("x-tenant", "tenant-a");
        GrpcServiceRecord service = new GrpcServiceRecord(
                "grpc-1",
                "Payments",
                "payments.example.com:443",
                "payments",
                true,
                true,
                "/etc/certs/client.pem",
                "/etc/certs/client.key",
                metadata,
                List.of("payments", "prod"),
                30_000L,
                4L * 1024 * 1024,
                true,
                Visibility.PRIVATE,
                null,
                "u1",
                10L,
                10L,
                0L);

        GrpcServiceRecord created = store.create(service);
        assertThat(created.grpcMetadata().path("authorization").asText()).isEqualTo("Bearer grpc-secret");
        assertThat(store.findByName("Payments"))
                .get()
                .extracting(GrpcServiceRecord::id)
                .isEqualTo("grpc-1");
        assertThat(store.findByName("payments")).isEmpty();
        assertThat(store.list(false)).hasSize(1);

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT grpc_metadata_enc FROM clever_grpc_service WHERE id='grpc-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1))
                    .startsWith("v2:")
                    .doesNotContain("grpc-secret")
                    .doesNotContain("tenant-a");
        }
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='grpc' AND version=1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }

        GrpcServiceRecord disabled = new GrpcServiceRecord(
                created.id(),
                created.name(),
                created.target(),
                "changed",
                created.reflectionEnabled(),
                created.tlsEnabled(),
                created.tlsCertPath(),
                created.tlsKeyPath(),
                created.grpcMetadata(),
                created.tags(),
                created.timeoutMs(),
                created.maxMessageBytes(),
                false,
                created.visibility(),
                created.teamId(),
                created.ownerId(),
                created.createdAt(),
                11L,
                created.version());
        GrpcDiscoverySnapshot snapshot = new GrpcDiscoverySnapshot(
                created.id(),
                created.version(),
                true,
                1,
                List.of(new GrpcMethodDefinition(
                        "demo.Service",
                        "Ping",
                        "demo.Service.Ping",
                        "demo.Request",
                        "demo.Response",
                        false,
                        false,
                        JSON.createObjectNode().put("type", "object"),
                        JSON.createObjectNode().put("type", "object"))),
                Base64.getEncoder().encodeToString("descriptor".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                20L);
        assertThat(store.saveDiscovery(snapshot).methodCount()).isEqualTo(1);
        assertThat(store.saveDiscovery(snapshot).methodCount()).isEqualTo(1);
        assertThat(store.discovery(created.id()))
                .get()
                .extracting(GrpcDiscoverySnapshot::reachable)
                .isEqualTo(true);

        GrpcServiceRecord updated = store.update(disabled, 0L);
        assertThat(updated.version()).isEqualTo(1L);
        assertThatThrownBy(() -> store.saveDiscovery(snapshot))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stale");
        assertThat(store.list(false)).isEmpty();
        assertThat(store.list(true)).hasSize(1);
        assertThatThrownBy(() -> store.update(disabled, 0L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");
        assertThat(store.delete("grpc-1")).isTrue();
        assertThat(store.get("grpc-1")).isEmpty();
        assertThat(store.discovery("grpc-1")).isEmpty();
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
