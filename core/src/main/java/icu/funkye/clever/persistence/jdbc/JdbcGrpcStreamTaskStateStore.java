package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.grpc.GrpcStreamTaskState;
import icu.funkye.clever.grpc.GrpcStreamTaskStateStore;
import icu.funkye.clever.security.SecretCipher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Objects;
import java.util.Optional;

/** JDBC gRPC task state. Final stream payloads are encrypted because Tool results may contain sensitive data. */
public final class JdbcGrpcStreamTaskStateStore implements GrpcStreamTaskStateStore {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcGrpcStreamTaskStateStore(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
    }

    @Override
    public boolean available() {
        return secretCipher.configured();
    }

    @Override
    public GrpcStreamTaskState createWorking(String taskId, long now) throws Exception {
        if (!available()) throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required for gRPC stream tasks");
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_grpc_stream_task
                (task_id,status,received_messages,result_json_enc,grpc_status,worker_owner,worker_lease_until,updated_at)
                VALUES (?,'working',0,NULL,NULL,NULL,NULL,?)
                """)) {
            ps.setString(1, taskId);
            ps.setLong(2, now);
            ps.executeUpdate();
        }
        return get(taskId).orElseThrow();
    }

    @Override
    public Optional<GrpcStreamTaskState> get(String taskId) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_grpc_stream_task WHERE task_id=?")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean acquireWorker(String taskId, String owner, long leaseUntil, long now) throws Exception {
        requireOwner(owner);
        if (leaseUntil <= now) throw new IllegalArgumentException("Worker lease must expire in the future");
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                UPDATE clever_grpc_stream_task SET worker_owner=?,worker_lease_until=?,updated_at=?
                WHERE task_id=? AND status='working' AND (worker_lease_until IS NULL OR worker_lease_until<?)
                """)) {
            ps.setString(1, owner);
            ps.setLong(2, leaseUntil);
            ps.setLong(3, now);
            ps.setString(4, taskId);
            ps.setLong(5, now);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean recordProgress(String taskId, String owner, int receivedMessages, long leaseUntil, long now)
            throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (leaseUntil <= now) throw new IllegalArgumentException("Worker lease must expire in the future");
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                UPDATE clever_grpc_stream_task SET received_messages=?,worker_lease_until=?,updated_at=?
                WHERE task_id=? AND status='working' AND worker_owner=?
                """)) {
            ps.setInt(1, receivedMessages);
            ps.setLong(2, leaseUntil);
            ps.setLong(3, now);
            ps.setString(4, taskId);
            ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean complete(String taskId, String owner, int receivedMessages, JsonNode result, long now)
            throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (result == null || result.isNull())
            throw new IllegalArgumentException("Completed stream task requires a result");
        String encrypted = secretCipher.encrypt(JSON.writeValueAsString(result));
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                UPDATE clever_grpc_stream_task
                SET status='completed',received_messages=?,result_json_enc=?,grpc_status=NULL,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working' AND worker_owner=?
                """)) {
            ps.setInt(1, receivedMessages);
            ps.setString(2, encrypted);
            ps.setLong(3, now);
            ps.setString(4, taskId);
            ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean fail(String taskId, String owner, int receivedMessages, String grpcStatus, long now)
            throws Exception {
        requireOwner(owner);
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        String status = sanitizeStatus(grpcStatus);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                UPDATE clever_grpc_stream_task
                SET status='failed',received_messages=?,result_json_enc=NULL,grpc_status=?,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working' AND worker_owner=?
                """)) {
            ps.setInt(1, receivedMessages);
            ps.setString(2, status);
            ps.setLong(3, now);
            ps.setString(4, taskId);
            ps.setString(5, owner);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean cancel(String taskId, long now) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                UPDATE clever_grpc_stream_task
                SET status='cancelled',result_json_enc=NULL,grpc_status=NULL,
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working'
                """)) {
            ps.setLong(1, now);
            ps.setString(2, taskId);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean failExpiredWorker(String taskId, long now) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                UPDATE clever_grpc_stream_task
                SET status='failed',result_json_enc=NULL,grpc_status='UNAVAILABLE',
                    worker_owner=NULL,worker_lease_until=NULL,updated_at=?
                WHERE task_id=? AND status='working' AND worker_lease_until IS NOT NULL AND worker_lease_until<?
                """)) {
            ps.setLong(1, now);
            ps.setString(2, taskId);
            ps.setLong(3, now);
            return ps.executeUpdate() == 1;
        }
    }

    private GrpcStreamTaskState read(ResultSet rs) throws Exception {
        String encrypted = rs.getString("result_json_enc");
        JsonNode result = encrypted == null ? null : JSON.readTree(secretCipher.decrypt(encrypted));
        long lease = rs.getLong("worker_lease_until");
        Long leaseValue = rs.wasNull() ? null : lease;
        return new GrpcStreamTaskState(
                rs.getString("task_id"),
                GrpcStreamTaskState.Status.parse(rs.getString("status")),
                rs.getInt("received_messages"),
                result,
                rs.getString("grpc_status"),
                rs.getString("worker_owner"),
                leaseValue,
                rs.getLong("updated_at"));
    }

    private static void requireOwner(String owner) {
        if (owner == null || owner.isBlank() || owner.length() > 128)
            throw new IllegalArgumentException("Worker owner is invalid");
    }

    private static String sanitizeStatus(String value) {
        String normalized = value == null ? "UNKNOWN" : value.trim().toUpperCase(java.util.Locale.ROOT);
        if (normalized.isBlank() || normalized.length() > 32 || !normalized.matches("[A-Z_]+")) return "UNKNOWN";
        return normalized;
    }
}
