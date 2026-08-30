from pathlib import Path

Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskState.java').write_text(r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;

/** Mutable provider state for one bounded asynchronous gRPC server-streaming task. */
public record GrpcStreamTaskState(
        String taskId,
        Status status,
        int receivedMessages,
        JsonNode result,
        String grpcStatus,
        String workerOwner,
        Long workerLeaseUntil,
        long updatedAt) {
    public GrpcStreamTaskState {
        if (taskId == null || taskId.isBlank()) throw new IllegalArgumentException("Task id is required");
        if (status == null) throw new IllegalArgumentException("Task status is required");
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (workerLeaseUntil != null && (workerOwner == null || workerOwner.isBlank())) {
            throw new IllegalArgumentException("Worker lease requires an owner");
        }
        if (grpcStatus != null) {
            grpcStatus = grpcStatus.trim().toUpperCase(Locale.ROOT);
            if (grpcStatus.isBlank() || grpcStatus.length() > 32 || !grpcStatus.matches("[A-Z_]+")) {
                throw new IllegalArgumentException("Invalid gRPC status code");
            }
        }
        result = result == null || result.isNull() ? null : result.deepCopy();
    }

    @Override public JsonNode result() { return result == null ? null : result.deepCopy(); }

    public enum Status {
        WORKING("working"), COMPLETED("completed"), FAILED("failed"), CANCELLED("cancelled");
        private final String wireValue;
        Status(String wireValue) { this.wireValue = wireValue; }
        public String wireValue() { return wireValue; }
        public static Status parse(String value) {
            if (value == null) throw new IllegalArgumentException("Task status is required");
            for (Status status : values()) if (status.wireValue.equalsIgnoreCase(value.trim())) return status;
            throw new IllegalArgumentException("Unsupported gRPC stream task status: " + value);
        }
    }
}
''')

Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskStateStore.java').write_text(r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;

/** Durable mutable state for provider-neutral TaskBindings owned by the gRPC provider. */
public interface GrpcStreamTaskStateStore {
    boolean available();
    GrpcStreamTaskState createWorking(String taskId, long now) throws Exception;
    Optional<GrpcStreamTaskState> get(String taskId) throws Exception;
    boolean acquireWorker(String taskId, String owner, long leaseUntil, long now) throws Exception;
    boolean recordProgress(String taskId, String owner, int receivedMessages, long leaseUntil, long now) throws Exception;
    boolean complete(String taskId, String owner, int receivedMessages, JsonNode result, long now) throws Exception;
    boolean fail(String taskId, String owner, int receivedMessages, String grpcStatus, long now) throws Exception;
    boolean cancel(String taskId, long now) throws Exception;
    boolean failExpiredWorker(String taskId, long now) throws Exception;
}
''')

Path('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGrpcStreamTaskStateStore.java').write_text(r'''package icu.funkye.clever.persistence.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.grpc.GrpcStreamTaskState;
import icu.funkye.clever.grpc.GrpcStreamTaskStateStore;
import icu.funkye.clever.security.SecretCipher;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/** JDBC gRPC task state. Final stream payloads are encrypted because Tool results may contain sensitive data. */
public final class JdbcGrpcStreamTaskStateStore implements GrpcStreamTaskStateStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcGrpcStreamTaskStateStore(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
    }

    @Override public boolean available() { return secretCipher.configured(); }

    @Override
    public GrpcStreamTaskState createWorking(String taskId, long now) throws Exception {
        if (!available()) throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required for gRPC stream tasks");
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                INSERT INTO clever_grpc_stream_task
                (task_id,status,received_messages,result_json_enc,grpc_status,worker_owner,worker_lease_until,updated_at)
                VALUES (?,'working',0,NULL,NULL,NULL,NULL,?)
                """)) {
            ps.setString(1, taskId); ps.setLong(2, now); ps.executeUpdate();
        }
        return get(taskId).orElseThrow();
    }

    @Override
    public Optional<GrpcStreamTaskState> get(String taskId) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_grpc_stream_task WHERE task_id=?")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? Optional.of(read(rs)) : Optional.empty(); }
        }
    }

    @Override
    public boolean acquireWorker(String taskId, String owner, long leaseUntil, long now) throws Exception {
        requireOwner(owner);
        if (leaseUntil <= now) throw new IllegalArgumentException("Worker lease must expire in the future");
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                UPDATE clever_grpc_stream_task SET worker_owner=?,worker_lease_until=?,updated_at=?
                WHERE task_id=? AND status='working' AND (worker_lease_until IS NULL OR worker_lease_until<?)
                """)) {
            ps.setString(1, owner); ps.setLong(2, leaseUntil); ps.setLong(3, now); ps.setString(4, taskId); ps.setLong(5, now);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean recordProgress(String taskId, String owner, int receivedMessages, long leaseUntil, long now) throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (leaseUntil <= now) throw new IllegalArgumentException("Worker lease must expire in the future");
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                UPDATE clever_grpc_stream_task SET received_messages=?,worker_lease_until=?,updated_at=?
                WHERE task_id=? AND status='working' AND worker_owner=?
                """)) {
            ps.setInt(1, receivedMessages); ps.setLong(2, leaseUntil); ps.setLong(3, now); ps.setString(4, taskId); ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean complete(String taskId, String owner, int receivedMessages, JsonNode result, long now) throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (result == null || result.isNull()) throw new IllegalArgumentException("Completed stream task requires a result");
        String encrypted = secretCipher.encrypt(JSON.writeValueAsString(result));
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                UPDATE clever_grpc_stream_task
                SET status='completed',received_messages=?,result_json_enc=?,grpc_status=NULL,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working' AND worker_owner=?
                """)) {
            ps.setInt(1, receivedMessages); ps.setString(2, encrypted); ps.setLong(3, now); ps.setString(4, taskId); ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean fail(String taskId, String owner, int receivedMessages, String grpcStatus, long now) throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        String status = sanitizeStatus(grpcStatus);
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                UPDATE clever_grpc_stream_task
                SET status='failed',received_messages=?,result_json_enc=NULL,grpc_status=?,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working' AND worker_owner=?
                """)) {
            ps.setInt(1, receivedMessages); ps.setString(2, status); ps.setLong(3, now); ps.setString(4, taskId); ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean cancel(String taskId, long now) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                UPDATE clever_grpc_stream_task
                SET status='cancelled',result_json_enc=NULL,grpc_status=NULL,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working'
                """)) {
            ps.setLong(1, now); ps.setString(2, taskId); return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean failExpiredWorker(String taskId, long now) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                UPDATE clever_grpc_stream_task
                SET status='failed',result_json_enc=NULL,grpc_status='UNAVAILABLE',
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working' AND worker_lease_until IS NOT NULL AND worker_lease_until<?
                """)) {
            ps.setLong(1, now); ps.setString(2, taskId); ps.setLong(3, now); return ps.executeUpdate() == 1;
        }
    }

    private GrpcStreamTaskState read(ResultSet rs) throws Exception {
        String encrypted = rs.getString("result_json_enc");
        JsonNode result = encrypted == null ? null : JSON.readTree(secretCipher.decrypt(encrypted));
        long lease = rs.getLong("worker_lease_until");
        Long leaseValue = rs.wasNull() ? null : lease;
        return new GrpcStreamTaskState(rs.getString("task_id"), GrpcStreamTaskState.Status.parse(rs.getString("status")),
                rs.getInt("received_messages"), result, rs.getString("grpc_status"), rs.getString("worker_owner"),
                leaseValue, rs.getLong("updated_at"));
    }

    private static void requireOwner(String owner) {
        if (owner == null || owner.isBlank() || owner.length() > 128) throw new IllegalArgumentException("Worker owner is invalid");
    }

    private static String sanitizeStatus(String value) {
        String normalized = value == null ? "UNKNOWN" : value.trim().toUpperCase(java.util.Locale.ROOT);
        if (normalized.isBlank() || normalized.length() > 32 || !normalized.matches("[A-Z_]+")) return "UNKNOWN";
        return normalized;
    }
}
''')

module = Path('core/src/main/java/icu/funkye/clever/persistence/GrpcJdbcModule.java')
text = module.read_text()
text = text.replace(
    'import icu.funkye.clever.grpc.GrpcServiceStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;\n',
    'import icu.funkye.clever.grpc.GrpcServiceStore;\nimport icu.funkye.clever.grpc.GrpcStreamTaskStateStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStateStore;\n')
text = text.replace(
    '        stores.add(GrpcServiceStore.class, new JdbcGrpcServiceStore(context.dataSource(), context.secretCipher()));\n',
    '        stores.add(GrpcServiceStore.class, new JdbcGrpcServiceStore(context.dataSource(), context.secretCipher()));\n        stores.add(GrpcStreamTaskStateStore.class, new JdbcGrpcStreamTaskStateStore(context.dataSource(), context.secretCipher()));\n')
text = text.replace(
    '                new JdbcMigration(1, "gRPC service registrations", GrpcJdbcModule::createServiceTable),\n                new JdbcMigration(2, "gRPC reflection snapshots", connection -> createDiscoveryTable(connection, dialect)));\n',
    '                new JdbcMigration(1, "gRPC service registrations", GrpcJdbcModule::createServiceTable),\n                new JdbcMigration(2, "gRPC reflection snapshots", connection -> createDiscoveryTable(connection, dialect)),\n                new JdbcMigration(3, "bounded gRPC stream task state", connection -> createStreamTaskTable(connection, dialect)));\n')
anchor = '\n    private static void createDiscoveryTable(Connection connection, DatabaseDialect dialect) throws java.sql.SQLException {'
method = r'''
    private static void createStreamTaskTable(Connection connection, DatabaseDialect dialect) throws java.sql.SQLException {
        String largeText = dialect.largeTextType();
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_grpc_stream_task (
                      task_id VARCHAR(36) PRIMARY KEY,
                      status VARCHAR(16) NOT NULL,
                      received_messages INTEGER NOT NULL,
                      result_json_enc %s,
                      grpc_status VARCHAR(32),
                      worker_owner VARCHAR(128),
                      worker_lease_until BIGINT,
                      updated_at BIGINT NOT NULL,
                      FOREIGN KEY(task_id) REFERENCES clever_provider_task_binding(id) ON DELETE CASCADE
                    )
                    """.formatted(largeText));
        }
    }
'''
if anchor not in text: raise SystemExit('GrpcJdbcModule discovery anchor not found')
text = text.replace(anchor, '\n' + method + anchor, 1)
module.write_text(text)

Path('core/src/test/java/icu/funkye/clever/persistence/JdbcGrpcStreamTaskStateStoreTest.java').write_text(r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.grpc.GrpcStreamTaskState;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStateStore;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.tasks.TaskBinding;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcGrpcStreamTaskStateStoreTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void storesEncryptedResultAndUsesOwnedWorkerTransitions() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:grpc-stream-state;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule())).migrate();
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
        assertThat(completed.result().path("messages").get(0).path("secret").asText()).isEqualTo("sensitive-result");

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT result_json_enc FROM clever_grpc_stream_task WHERE task_id='task-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).startsWith("v1:").doesNotContain("sensitive-result");
        }
    }

    @Test
    void stateIsCascadeOwnedByProviderNeutralTaskAndAbandonedWorkersFailClosed() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:grpc-stream-state-cascade;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule())).migrate();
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
        return new TaskBinding(id, TaskBinding.PROVIDER_GRPC, "grpc-service-1", id, "user-1", "tools/call",
                "grpc_demo_Watch_deadbeef", "grpc-service-1", "grpc.invoke", Visibility.PRIVATE, null, "user-1",
                null, 100L, 10_000L, 100L, null, null, null, null, null);
    }

    private static SecretCipher cipher() {
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
    }

    private static DataSource dataSource(String url) {
        return new DataSource() {
            @Override public Connection getConnection() throws java.sql.SQLException { return DriverManager.getConnection(url, "sa", ""); }
            @Override public Connection getConnection(String username, String password) throws java.sql.SQLException { return DriverManager.getConnection(url, username, password); }
            @Override public java.io.PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
            @Override public void setLogWriter(java.io.PrintWriter out) { DriverManager.setLogWriter(out); }
            @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
            @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
            @Override public java.util.logging.Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException { throw new java.sql.SQLFeatureNotSupportedException(); }
            @Override public <T> T unwrap(Class<T> iface) throws java.sql.SQLException { throw new java.sql.SQLException("not a wrapper"); }
            @Override public boolean isWrapperFor(Class<?> iface) { return false; }
        };
    }
}
''')
