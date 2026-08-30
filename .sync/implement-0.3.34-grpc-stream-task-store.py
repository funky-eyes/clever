from pathlib import Path

# Add the provider-neutral gRPC stream task model/store contract.
Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskRecord.java').write_text(r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;
import java.util.Locale;

/** Durable state for one bounded asynchronous gRPC server-streaming invocation. */
public record GrpcStreamTaskRecord(
        String id,
        String serviceId,
        String methodFullName,
        String creatorSubject,
        String serverId,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        Long expiresAt,
        long updatedAt,
        Status status,
        int receivedMessages,
        JsonNode result,
        String grpcStatus,
        String workerOwner,
        Long workerLeaseUntil) {
    public GrpcStreamTaskRecord {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Task id is required");
        if (serviceId == null || serviceId.isBlank()) throw new IllegalArgumentException("gRPC service id is required");
        if (methodFullName == null || methodFullName.isBlank() || methodFullName.length() > 1024) {
            throw new IllegalArgumentException("gRPC method name is invalid");
        }
        if (visibility == null) throw new IllegalArgumentException("Task visibility is required");
        if (status == null) throw new IllegalArgumentException("Task status is required");
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (expiresAt != null && expiresAt < createdAt) throw new IllegalArgumentException("Task expiry precedes creation");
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

    @Override
    public JsonNode result() {
        return result == null ? null : result.deepCopy();
    }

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

Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskStore.java').write_text(r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;

/** Durable coordination/state boundary for bounded gRPC server-streaming tasks. */
public interface GrpcStreamTaskStore {
    /** Stream results can contain sensitive payloads and therefore require encrypted persistence. */
    boolean available();

    GrpcStreamTaskRecord create(GrpcStreamTaskRecord task) throws Exception;
    Optional<GrpcStreamTaskRecord> get(String id) throws Exception;

    /** Claim a not-currently-owned working task. An expired lease can be stolen. */
    boolean acquireWorker(String id, String owner, long leaseUntil, long now) throws Exception;

    /** Persist bounded progress while renewing the caller-owned worker lease. */
    boolean recordProgress(String id, String owner, int receivedMessages, long leaseUntil, long now) throws Exception;

    /** Complete only if the caller still owns the working task. */
    boolean complete(String id, String owner, int receivedMessages, JsonNode result, long now) throws Exception;

    /** Fail only if the caller still owns the working task. */
    boolean fail(String id, String owner, int receivedMessages, String grpcStatus, long now) throws Exception;

    /** Cancellation is idempotent from the protocol perspective; only a working row changes state. */
    boolean cancel(String id, long now) throws Exception;

    /** Convert an abandoned expired worker into a terminal sanitized failure. */
    boolean failExpiredWorker(String id, long now) throws Exception;
}
''')

Path('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGrpcStreamTaskStore.java').write_text(r'''package icu.funkye.clever.persistence.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.grpc.GrpcStreamTaskRecord;
import icu.funkye.clever.grpc.GrpcStreamTaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/** JDBC persistence for bounded gRPC server-streaming tasks. Result payloads are AES-GCM encrypted at rest. */
public final class JdbcGrpcStreamTaskStore implements GrpcStreamTaskStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcGrpcStreamTaskStore(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
    }

    @Override public boolean available() { return secretCipher.configured(); }

    @Override
    public GrpcStreamTaskRecord create(GrpcStreamTaskRecord value) throws Exception {
        if (!available()) throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required for gRPC stream tasks");
        if (value.status() != GrpcStreamTaskRecord.Status.WORKING || value.result() != null || value.grpcStatus() != null) {
            throw new IllegalArgumentException("New gRPC stream tasks must start in working state without a result/status");
        }
        String sql = """
                INSERT INTO clever_grpc_stream_task
                (id,service_id,method_full_name,creator_subject,server_id,visibility,team_id,owner_id,
                 status,received_messages,result_json_enc,grpc_status,created_at,expires_at,updated_at,
                 worker_owner,worker_lease_until)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, value.id());
            ps.setString(i++, value.serviceId());
            ps.setString(i++, value.methodFullName());
            nullable(ps, i++, value.creatorSubject());
            nullable(ps, i++, value.serverId());
            ps.setString(i++, value.visibility().wireValue());
            nullable(ps, i++, value.teamId());
            nullable(ps, i++, value.ownerId());
            ps.setString(i++, value.status().wireValue());
            ps.setInt(i++, value.receivedMessages());
            ps.setNull(i++, Types.VARCHAR);
            ps.setNull(i++, Types.VARCHAR);
            ps.setLong(i++, value.createdAt());
            nullableLong(ps, i++, value.expiresAt());
            ps.setLong(i++, value.updatedAt());
            nullable(ps, i++, value.workerOwner());
            nullableLong(ps, i, value.workerLeaseUntil());
            ps.executeUpdate();
        }
        return get(value.id()).orElseThrow();
    }

    @Override
    public Optional<GrpcStreamTaskRecord> get(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_grpc_stream_task WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean acquireWorker(String id, String owner, long leaseUntil, long now) throws Exception {
        requireOwner(owner);
        if (leaseUntil <= now) throw new IllegalArgumentException("Worker lease must expire in the future");
        String sql = """
                UPDATE clever_grpc_stream_task SET worker_owner=?,worker_lease_until=?,updated_at=?
                WHERE id=? AND status='working'
                  AND (worker_lease_until IS NULL OR worker_lease_until<?)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, owner); ps.setLong(2, leaseUntil); ps.setLong(3, now); ps.setString(4, id); ps.setLong(5, now);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean recordProgress(String id, String owner, int receivedMessages, long leaseUntil, long now) throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (leaseUntil <= now) throw new IllegalArgumentException("Worker lease must expire in the future");
        String sql = """
                UPDATE clever_grpc_stream_task
                SET received_messages=?,worker_lease_until=?,updated_at=?
                WHERE id=? AND status='working' AND worker_owner=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, receivedMessages); ps.setLong(2, leaseUntil); ps.setLong(3, now); ps.setString(4, id); ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean complete(String id, String owner, int receivedMessages, JsonNode result, long now) throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (result == null || result.isNull()) throw new IllegalArgumentException("Completed stream task requires a result");
        String encoded = secretCipher.encrypt(JSON.writeValueAsString(result));
        String sql = """
                UPDATE clever_grpc_stream_task
                SET status='completed',received_messages=?,result_json_enc=?,grpc_status=NULL,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE id=? AND status='working' AND worker_owner=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, receivedMessages); ps.setString(2, encoded); ps.setLong(3, now); ps.setString(4, id); ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean fail(String id, String owner, int receivedMessages, String grpcStatus, long now) throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        String status = sanitizeStatus(grpcStatus);
        String sql = """
                UPDATE clever_grpc_stream_task
                SET status='failed',received_messages=?,result_json_enc=NULL,grpc_status=?,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE id=? AND status='working' AND worker_owner=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, receivedMessages); ps.setString(2, status); ps.setLong(3, now); ps.setString(4, id); ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean cancel(String id, long now) throws Exception {
        String sql = """
                UPDATE clever_grpc_stream_task
                SET status='cancelled',result_json_enc=NULL,grpc_status=NULL,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE id=? AND status='working'
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, now); ps.setString(2, id);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean failExpiredWorker(String id, long now) throws Exception {
        String sql = """
                UPDATE clever_grpc_stream_task
                SET status='failed',result_json_enc=NULL,grpc_status='UNAVAILABLE',
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE id=? AND status='working' AND worker_lease_until IS NOT NULL AND worker_lease_until<?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, now); ps.setString(2, id); ps.setLong(3, now);
            return ps.executeUpdate() == 1;
        }
    }

    private GrpcStreamTaskRecord read(ResultSet rs) throws Exception {
        String encrypted = rs.getString("result_json_enc");
        JsonNode result = encrypted == null ? null : JSON.readTree(secretCipher.decrypt(encrypted));
        return new GrpcStreamTaskRecord(
                rs.getString("id"), rs.getString("service_id"), rs.getString("method_full_name"),
                rs.getString("creator_subject"), rs.getString("server_id"), Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"), rs.getString("owner_id"), rs.getLong("created_at"),
                nullableLong(rs, "expires_at"), rs.getLong("updated_at"),
                GrpcStreamTaskRecord.Status.parse(rs.getString("status")), rs.getInt("received_messages"),
                result, rs.getString("grpc_status"), rs.getString("worker_owner"), nullableLong(rs, "worker_lease_until"));
    }

    private static void requireOwner(String owner) {
        if (owner == null || owner.isBlank() || owner.length() > 128) throw new IllegalArgumentException("Worker owner is invalid");
    }

    private static String sanitizeStatus(String value) {
        String normalized = value == null ? "UNKNOWN" : value.trim().toUpperCase(java.util.Locale.ROOT);
        if (normalized.isBlank() || normalized.length() > 32 || !normalized.matches("[A-Z_]+")) return "UNKNOWN";
        return normalized;
    }

    private static void nullable(PreparedStatement ps, int index, String value) throws Exception {
        if (value == null) ps.setNull(index, Types.VARCHAR); else ps.setString(index, value);
    }

    private static void nullableLong(PreparedStatement ps, int index, Long value) throws Exception {
        if (value == null) ps.setNull(index, Types.BIGINT); else ps.setLong(index, value);
    }

    private static Long nullableLong(ResultSet rs, String column) throws Exception {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
''')

# Extend the existing gRPC module; it already owns gRPC schema and store registration.
module = Path('core/src/main/java/icu/funkye/clever/persistence/GrpcJdbcModule.java')
text = module.read_text()
text = text.replace(
    'import icu.funkye.clever.grpc.GrpcServiceStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;\n',
    'import icu.funkye.clever.grpc.GrpcServiceStore;\nimport icu.funkye.clever.grpc.GrpcStreamTaskStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStore;\n')
text = text.replace(
    '        stores.add(GrpcServiceStore.class, new JdbcGrpcServiceStore(context.dataSource(), context.secretCipher()));\n',
    '        stores.add(GrpcServiceStore.class, new JdbcGrpcServiceStore(context.dataSource(), context.secretCipher()));\n        stores.add(GrpcStreamTaskStore.class, new JdbcGrpcStreamTaskStore(context.dataSource(), context.secretCipher()));\n')
text = text.replace(
    '                new JdbcMigration(1, "gRPC service registrations", GrpcJdbcModule::createServiceTable),\n                new JdbcMigration(2, "gRPC reflection snapshots", connection -> createDiscoveryTable(connection, dialect)));\n',
    '                new JdbcMigration(1, "gRPC service registrations", GrpcJdbcModule::createServiceTable),\n                new JdbcMigration(2, "gRPC reflection snapshots", connection -> createDiscoveryTable(connection, dialect)),\n                new JdbcMigration(3, "bounded gRPC stream tasks", connection -> createStreamTaskTable(connection, dialect)));\n')
insert = r'''
    private static void createStreamTaskTable(Connection connection, DatabaseDialect dialect) throws java.sql.SQLException {
        String largeText = dialect.largeTextType();
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_grpc_stream_task (
                      id VARCHAR(36) PRIMARY KEY,
                      service_id VARCHAR(36) NOT NULL,
                      method_full_name VARCHAR(1024) NOT NULL,
                      creator_subject VARCHAR(512),
                      server_id VARCHAR(36),
                      visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64),
                      owner_id VARCHAR(64),
                      status VARCHAR(16) NOT NULL,
                      received_messages INTEGER NOT NULL,
                      result_json_enc %s,
                      grpc_status VARCHAR(32),
                      created_at BIGINT NOT NULL,
                      expires_at BIGINT,
                      updated_at BIGINT NOT NULL,
                      worker_owner VARCHAR(128),
                      worker_lease_until BIGINT,
                      FOREIGN KEY(service_id) REFERENCES clever_grpc_service(id) ON DELETE CASCADE,
                      FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE
                    )
                    """.formatted(largeText));
        }
    }
'''
text = text.replace('\n    private static void createDiscoveryTable(Connection connection, DatabaseDialect dialect) throws java.sql.SQLException {', insert + '\n    private static void createDiscoveryTable(Connection connection, DatabaseDialect dialect) throws java.sql.SQLException {')
module.write_text(text)

Path('core/src/test/java/icu/funkye/clever/persistence/JdbcGrpcStreamTaskStoreTest.java').write_text(r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.grpc.GrpcStreamTaskRecord;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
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

class JdbcGrpcStreamTaskStoreTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void storesEncryptedResultAndUsesOwnedWorkerTransitions() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:grpc-stream-task;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule())).migrate();
        insertService(ds, "grpc-1");
        JdbcGrpcStreamTaskStore store = new JdbcGrpcStreamTaskStore(ds, cipher());
        assertThat(store.available()).isTrue();

        GrpcStreamTaskRecord created = store.create(new GrpcStreamTaskRecord(
                "task-1", "grpc-1", "demo.Stream/Watch", "user-1", null, Visibility.PRIVATE,
                null, "user-1", 100L, 10_000L, 100L, GrpcStreamTaskRecord.Status.WORKING,
                0, null, null, null, null));
        assertThat(created.status()).isEqualTo(GrpcStreamTaskRecord.Status.WORKING);
        assertThat(store.acquireWorker("task-1", "worker-a", 5_000L, 200L)).isTrue();
        assertThat(store.acquireWorker("task-1", "worker-b", 5_000L, 300L)).isFalse();
        assertThat(store.recordProgress("task-1", "worker-a", 2, 6_000L, 400L)).isTrue();

        var result = JSON.createObjectNode();
        result.putArray("messages").addObject().put("secret", "sensitive-result");
        result.put("messageCount", 2);
        assertThat(store.complete("task-1", "worker-a", 2, result, 500L)).isTrue();
        GrpcStreamTaskRecord completed = store.get("task-1").orElseThrow();
        assertThat(completed.status()).isEqualTo(GrpcStreamTaskRecord.Status.COMPLETED);
        assertThat(completed.receivedMessages()).isEqualTo(2);
        assertThat(completed.result().path("messages").get(0).path("secret").asText()).isEqualTo("sensitive-result");
        assertThat(completed.workerOwner()).isNull();

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT result_json_enc FROM clever_grpc_stream_task WHERE id='task-1'")) {
            assertThat(rs.next()).isTrue();
            String encrypted = rs.getString(1);
            assertThat(encrypted).startsWith("v1:");
            assertThat(encrypted).doesNotContain("sensitive-result");
        }
    }

    @Test
    void cancellationAndExpiredWorkerFailureAreConditional() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:grpc-stream-task-terminal;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule())).migrate();
        insertService(ds, "grpc-2");
        JdbcGrpcStreamTaskStore store = new JdbcGrpcStreamTaskStore(ds, cipher());

        store.create(task("task-cancel", "grpc-2"));
        assertThat(store.cancel("task-cancel", 300L)).isTrue();
        assertThat(store.cancel("task-cancel", 301L)).isFalse();
        assertThat(store.get("task-cancel").orElseThrow().status()).isEqualTo(GrpcStreamTaskRecord.Status.CANCELLED);

        store.create(task("task-expired", "grpc-2"));
        assertThat(store.acquireWorker("task-expired", "worker-a", 500L, 200L)).isTrue();
        assertThat(store.failExpiredWorker("task-expired", 499L)).isFalse();
        assertThat(store.failExpiredWorker("task-expired", 501L)).isTrue();
        GrpcStreamTaskRecord failed = store.get("task-expired").orElseThrow();
        assertThat(failed.status()).isEqualTo(GrpcStreamTaskRecord.Status.FAILED);
        assertThat(failed.grpcStatus()).isEqualTo("UNAVAILABLE");
        assertThat(failed.workerOwner()).isNull();
    }

    private static GrpcStreamTaskRecord task(String id, String serviceId) {
        return new GrpcStreamTaskRecord(id, serviceId, "demo.Stream/Watch", "user-1", null,
                Visibility.PRIVATE, null, "user-1", 100L, 10_000L, 100L,
                GrpcStreamTaskRecord.Status.WORKING, 0, null, null, null, null);
    }

    private static SecretCipher cipher() {
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
    }

    private static void insertService(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection(); var ps = c.prepareStatement("""
                INSERT INTO clever_grpc_service
                (id,name,name_hash,target,reflection_enabled,tls_enabled,tags_json,timeout_ms,max_message_bytes,
                 enabled,visibility,owner_id,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, id);
            ps.setString(3, StableKeyHash.sha256(id));
            ps.setString(4, "example.test:443");
            ps.setBoolean(5, true);
            ps.setBoolean(6, true);
            ps.setString(7, "[]");
            ps.setLong(8, 30_000L);
            ps.setLong(9, 16L * 1024 * 1024);
            ps.setBoolean(10, true);
            ps.setString(11, "private");
            ps.setString(12, "user-1");
            ps.setLong(13, 1L);
            ps.setLong(14, 1L);
            ps.setLong(15, 0L);
            ps.executeUpdate();
        }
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
