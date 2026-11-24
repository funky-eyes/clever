package icu.funkye.clever.persistence;

import icu.funkye.clever.grpc.GrpcStreamTaskState;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStateStore;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.tasks.TaskBinding;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcGrpcStreamTaskStateStoreTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void storesEncryptedResultAndUsesOwnedWorkerTransitions() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:grpc-stream-state;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(
                        ds, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule(), new TaskOwnershipJdbcModule()))
                .migrate();
        SecretCipher cipher = cipher();
        JdbcTaskStore tasks = new JdbcTaskStore(ds, cipher);
        tasks.create(binding("task-1"));
        JdbcGrpcStreamTaskStateStore store = new JdbcGrpcStreamTaskStateStore(ds, cipher);

        assertThat(store.createWorking("task-1", 100L).status()).isEqualTo(GrpcStreamTaskState.Status.WORKING);
        assertThat(store.acquireWorker("task-1", "worker-a", 5_000L, 200L)).isTrue();
        assertThat(store.acquireWorker("task-1", "worker-b", 5_000L, 300L)).isFalse();
        assertThat(store.recordProgress("task-1", "worker-a", 2, 6_000L, 400L)).isTrue();

        var result = JSON.createObjectNode();
        result.putArray("messages").addObject().put("secret", "sensitive-result");
        result.put("messageCount", 2);
        assertThat(store.complete("task-1", "worker-a", 2, result, 500L)).isTrue();
        GrpcStreamTaskState completed = store.get("task-1").orElseThrow();
        assertThat(completed.status()).isEqualTo(GrpcStreamTaskState.Status.COMPLETED);
        assertThat(completed.receivedMessages()).isEqualTo(2);
        assertThat(completed.result().path("messages").get(0).path("secret").asText())
                .isEqualTo("sensitive-result");

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery("SELECT result_json_enc FROM clever_grpc_stream_task WHERE task_id='task-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).startsWith("v2:").doesNotContain("sensitive-result");
        }
    }

    @Test
    void stateIsCascadeOwnedByProviderNeutralTaskAndAbandonedWorkersFailClosed() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:grpc-stream-state-cascade;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(
                        ds, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule(), new TaskOwnershipJdbcModule()))
                .migrate();
        SecretCipher cipher = cipher();
        JdbcTaskStore tasks = new JdbcTaskStore(ds, cipher);
        JdbcGrpcStreamTaskStateStore store = new JdbcGrpcStreamTaskStateStore(ds, cipher);

        tasks.create(binding("task-2"));
        store.createWorking("task-2", 100L);
        assertThat(store.acquireWorker("task-2", "worker-a", 500L, 200L)).isTrue();
        assertThat(store.failExpiredWorker("task-2", 499L)).isFalse();
        assertThat(store.failExpiredWorker("task-2", 501L)).isTrue();
        assertThat(store.get("task-2").orElseThrow().grpcStatus()).isEqualTo("UNAVAILABLE");

        tasks.delete("task-2");
        assertThat(store.get("task-2")).isEmpty();
    }

    private static TaskBinding binding(String id) {
        return new TaskBinding(
                id,
                TaskBinding.PROVIDER_GRPC,
                "grpc-service-1",
                id,
                "user-1",
                "tools/call",
                "grpc_demo_Watch_deadbeef",
                "grpc-service-1",
                "grpc.invoke",
                Visibility.PRIVATE,
                null,
                "user-1",
                null,
                100L,
                10_000L,
                100L,
                null,
                null,
                null,
                null,
                null);
    }

    private static SecretCipher cipher() {
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
    }

    private static DataSource dataSource(String url) {
        return new DataSource() {
            @Override
            public Connection getConnection() throws java.sql.SQLException {
                return DriverManager.getConnection(url, "sa", "");
            }

            @Override
            public Connection getConnection(String username, String password) throws java.sql.SQLException {
                return DriverManager.getConnection(url, username, password);
            }

            @Override
            public java.io.PrintWriter getLogWriter() {
                return DriverManager.getLogWriter();
            }

            @Override
            public void setLogWriter(java.io.PrintWriter out) {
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
            public java.util.logging.Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException {
                throw new java.sql.SQLFeatureNotSupportedException();
            }

            @Override
            public <T> T unwrap(Class<T> iface) throws java.sql.SQLException {
                throw new java.sql.SQLException("not a wrapper");
            }

            @Override
            public boolean isWrapperFor(Class<?> iface) {
                return false;
            }
        };
    }
}
