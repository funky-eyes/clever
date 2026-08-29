package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.Optional;
import javax.sql.DataSource;

/** JDBC task routing state. Upstream task IDs are encrypted because they are capability-like handles. */
public final class JdbcTaskStore implements TaskStore {
    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcTaskStore(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = dataSource;
        this.secretCipher = secretCipher;
    }

    @Override
    public boolean available() {
        return secretCipher.configured();
    }

    @Override
    public TaskBinding create(TaskBinding value) throws Exception {
        if (!TaskBinding.PROVIDER_MCP_GATEWAY.equals(value.providerType())) {
            throw new IllegalArgumentException(
                    "Legacy clever_task_binding routing columns only support mcp_gateway tasks");
        }
        String sql = """
                INSERT INTO clever_task_binding
                (id,provider_type,gateway_id,upstream_task_id_enc,creator_subject,source_method,source_name,source_entity_id,
                 required_permission,visibility,team_id,owner_id,server_id,created_at,expires_at,updated_at,
                 poll_interval_ms,next_poll_at,status_fingerprint,poll_lease_owner,poll_lease_until)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, value.id());
            ps.setString(i++, value.providerType());
            ps.setString(i++, value.gatewayId());
            ps.setString(i++, secretCipher.encrypt(value.upstreamTaskId()));
            nullable(ps, i++, value.creatorSubject());
            ps.setString(i++, value.sourceMethod());
            nullable(ps, i++, value.sourceName());
            nullable(ps, i++, value.sourceEntityId());
            ps.setString(i++, value.requiredPermission());
            ps.setString(i++, value.visibility().wireValue());
            nullable(ps, i++, value.teamId());
            nullable(ps, i++, value.ownerId());
            nullable(ps, i++, value.serverId());
            ps.setLong(i++, value.createdAt());
            nullableLong(ps, i++, value.expiresAt());
            ps.setLong(i++, value.updatedAt());
            nullableLong(ps, i++, value.pollIntervalMs());
            nullableLong(ps, i++, value.nextPollAt());
            nullable(ps, i++, value.statusFingerprint());
            nullable(ps, i++, value.pollLeaseOwner());
            nullableLong(ps, i, value.pollLeaseUntil());
            ps.executeUpdate();
        }
        return get(value.id()).orElseThrow();
    }

    @Override
    public Optional<TaskBinding> get(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_task_binding WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean delete(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM clever_task_binding WHERE id=?")) {
            ps.setString(1, id);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) throws Exception {
        String sql = """
                UPDATE clever_task_binding SET poll_lease_owner=?,poll_lease_until=?,updated_at=?
                WHERE id=? AND (status_fingerprint IS NULL OR status_fingerprint NOT LIKE 'T:%')
                  AND (next_poll_at IS NULL OR next_poll_at<=?)
                  AND (poll_lease_until IS NULL OR poll_lease_until<?)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, owner);
            ps.setLong(2, leaseUntil);
            ps.setLong(3, now);
            ps.setString(4, id);
            ps.setLong(5, now);
            ps.setLong(6, now);
            return ps.executeUpdate() == 1;
        }
    }


    @Override
    public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE clever_task_binding SET expires_at=?,poll_interval_ms=?,updated_at=? WHERE id=?")) {
            nullableLong(ps, 1, expiresAt);
            nullableLong(ps, 2, pollIntervalMs);
            ps.setLong(3, now);
            ps.setString(4, id);
            ps.executeUpdate();
        }
    }

    @Override
    public void completePoll(String id, String owner, Long pollIntervalMs, Long nextPollAt, long now) throws Exception {
        String sql = """
                UPDATE clever_task_binding
                SET poll_interval_ms=?,next_poll_at=?,poll_lease_owner=NULL,poll_lease_until=NULL,updated_at=?
                WHERE id=? AND poll_lease_owner=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            nullableLong(ps, 1, pollIntervalMs);
            nullableLong(ps, 2, nextPollAt);
            ps.setLong(3, now);
            ps.setString(4, id);
            ps.setString(5, owner);
            ps.executeUpdate();
        }
    }

    @Override
    public void failPoll(String id, String owner, Long nextPollAt, long now) throws Exception {
        String sql = """
                UPDATE clever_task_binding
                SET next_poll_at=?,poll_lease_owner=NULL,poll_lease_until=NULL,updated_at=?
                WHERE id=? AND poll_lease_owner=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            nullableLong(ps, 1, nextPollAt);
            ps.setLong(2, now);
            ps.setString(3, id);
            ps.setString(4, owner);
            ps.executeUpdate();
        }
    }

    @Override
    public void updateStatusFingerprint(String id, String fingerprint, long now) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE clever_task_binding SET status_fingerprint=?,updated_at=? WHERE id=?")) {
            nullable(ps, 1, fingerprint);
            ps.setLong(2, now);
            ps.setString(3, id);
            ps.executeUpdate();
        }
    }

    private TaskBinding read(ResultSet rs) throws Exception {
        return new TaskBinding(
                rs.getString("id"), rs.getString("provider_type"), rs.getString("gateway_id"),
                secretCipher.decrypt(rs.getString("upstream_task_id_enc")),
                rs.getString("creator_subject"), rs.getString("source_method"), rs.getString("source_name"),
                rs.getString("source_entity_id"), rs.getString("required_permission"),
                Visibility.parse(rs.getString("visibility")), rs.getString("team_id"), rs.getString("owner_id"),
                rs.getString("server_id"), rs.getLong("created_at"), nullableLong(rs, "expires_at"),
                rs.getLong("updated_at"), nullableLong(rs, "poll_interval_ms"), nullableLong(rs, "next_poll_at"),
                rs.getString("status_fingerprint"), rs.getString("poll_lease_owner"),
                nullableLong(rs, "poll_lease_until"));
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
