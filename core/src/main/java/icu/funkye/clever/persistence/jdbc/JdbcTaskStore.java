package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.Optional;

/**
 * JDBC task routing state. New tasks use provider-neutral storage; legacy MCP gateway rows remain readable
 * and mutable in place so upgrades do not require a destructive table rebuild. Provider task IDs are encrypted
 * because they are capability-like handles.
 */
public final class JdbcTaskStore implements TaskStore {
    private static final String PROVIDER_TABLE = "clever_provider_task_binding";
    private static final String LEGACY_TABLE = "clever_task_binding";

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
        return create(value, (Instant) null);
    }

    @Override
    public TaskBinding create(TaskBinding value, Long upstreamUpdatedAt) throws Exception {
        return create(value, upstreamUpdatedAt == null ? null : Instant.ofEpochMilli(upstreamUpdatedAt));
    }

    @Override
    public TaskBinding create(TaskBinding value, Instant upstreamUpdatedAt) throws Exception {
        String sql =
                """
                INSERT INTO clever_provider_task_binding
                (id,provider_type,provider_id,provider_task_id_enc,creator_subject,creator_workload_id,
                 source_method,source_name,source_entity_id,source_entity_version,required_permission,visibility,team_id,owner_id,server_id,
                 created_at,expires_at,updated_at,upstream_updated_at,upstream_updated_at_seconds,upstream_updated_at_nanos,
                 poll_interval_ms,next_poll_at,status_fingerprint,poll_lease_owner,poll_lease_until)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, value.id());
            ps.setString(i++, value.providerType());
            ps.setString(i++, value.providerId());
            ps.setString(i++, secretCipher.encrypt(value.providerTaskId()));
            nullable(ps, i++, value.creatorSubject());
            nullable(ps, i++, value.creatorWorkloadId());
            ps.setString(i++, value.sourceMethod());
            nullable(ps, i++, value.sourceName());
            nullable(ps, i++, value.sourceEntityId());
            nullableLong(ps, i++, value.sourceEntityVersion());
            ps.setString(i++, value.requiredPermission());
            ps.setString(i++, value.visibility().wireValue());
            nullable(ps, i++, value.teamId());
            nullable(ps, i++, value.ownerId());
            nullable(ps, i++, value.serverId());
            ps.setLong(i++, value.createdAt());
            nullableLong(ps, i++, value.expiresAt());
            ps.setLong(i++, value.updatedAt());
            nullableLong(ps, i++, upstreamUpdatedAt == null ? null : upstreamUpdatedAt.toEpochMilli());
            nullableLong(ps, i++, upstreamUpdatedAt == null ? null : upstreamUpdatedAt.getEpochSecond());
            nullableInt(ps, i++, upstreamUpdatedAt == null ? null : upstreamUpdatedAt.getNano());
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
        Optional<TaskBinding> current = getProviderTask(id);
        return current.isPresent() ? current : getLegacyTask(id);
    }

    private Optional<TaskBinding> getProviderTask(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM " + PROVIDER_TABLE + " WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readProvider(rs)) : Optional.empty();
            }
        }
    }

    private Optional<TaskBinding> getLegacyTask(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM " + LEGACY_TABLE + " WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readLegacy(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean runtimeObservationIsStale(String id, long upstreamUpdatedAt) throws Exception {
        return runtimeObservationIsStale(id, Instant.ofEpochMilli(upstreamUpdatedAt));
    }

    @Override
    public boolean runtimeObservationIsStale(String id, Instant upstreamUpdatedAt) throws Exception {
        Boolean provider = runtimeObservationIsStale(PROVIDER_TABLE, id, upstreamUpdatedAt);
        if (provider != null) return provider;
        Boolean legacy = runtimeObservationIsStale(LEGACY_TABLE, id, upstreamUpdatedAt);
        return legacy != null && legacy;
    }

    private Boolean runtimeObservationIsStale(String table, String id, Instant upstreamUpdatedAt) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT upstream_updated_at,upstream_updated_at_seconds,upstream_updated_at_nanos " + "FROM "
                                + table + " WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Long millis = nullableLong(rs, "upstream_updated_at");
                Long seconds = nullableLong(rs, "upstream_updated_at_seconds");
                Integer nanos = nullableInt(rs, "upstream_updated_at_nanos");
                boolean legacyNewer = millis != null && millis > upstreamUpdatedAt.toEpochMilli();
                boolean preciseNewer =
                        seconds != null && nanos != null && compareVersion(seconds, nanos, upstreamUpdatedAt) > 0;
                return legacyNewer || preciseNewer;
            }
        }
    }

    @Override
    public boolean advanceRuntimeVersionIfNewer(
            String id, Instant upstreamUpdatedAt, boolean observedTerminal, long now) throws Exception {
        if (advanceRuntimeVersionIfNewer(PROVIDER_TABLE, id, upstreamUpdatedAt, observedTerminal, now) == 1) {
            return true;
        }
        if (getProviderTask(id).isPresent()) return false;
        return advanceRuntimeVersionIfNewer(LEGACY_TABLE, id, upstreamUpdatedAt, observedTerminal, now) == 1;
    }

    private int advanceRuntimeVersionIfNewer(
            String table, String id, Instant upstreamUpdatedAt, boolean observedTerminal, long now) throws Exception {
        String terminalPredicate =
                observedTerminal ? "" : " AND (status_fingerprint IS NULL OR status_fingerprint NOT LIKE 'T:%')";
        String sql = "UPDATE " + table
                + " SET upstream_updated_at=?,upstream_updated_at_seconds=?,upstream_updated_at_nanos=?,updated_at=?"
                + " WHERE id=?"
                + " AND (upstream_updated_at IS NULL OR upstream_updated_at<=?)"
                + " AND (upstream_updated_at_seconds IS NULL"
                + " OR upstream_updated_at_nanos IS NULL"
                + " OR upstream_updated_at_seconds<?"
                + " OR (upstream_updated_at_seconds=? AND upstream_updated_at_nanos<=?))"
                + terminalPredicate;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, upstreamUpdatedAt.toEpochMilli());
            ps.setLong(2, upstreamUpdatedAt.getEpochSecond());
            ps.setInt(3, upstreamUpdatedAt.getNano());
            ps.setLong(4, now);
            ps.setString(5, id);
            ps.setLong(6, upstreamUpdatedAt.toEpochMilli());
            ps.setLong(7, upstreamUpdatedAt.getEpochSecond());
            ps.setLong(8, upstreamUpdatedAt.getEpochSecond());
            ps.setInt(9, upstreamUpdatedAt.getNano());
            return ps.executeUpdate();
        }
    }

    @Override
    public boolean delete(String id) throws Exception {
        int deleted = deleteFrom(PROVIDER_TABLE, id);
        deleted += deleteFrom(LEGACY_TABLE, id);
        return deleted > 0;
    }

    @Override
    public boolean deleteExpiredIfUnleased(String id, long now) throws Exception {
        if (deleteExpiredIfUnleased(PROVIDER_TABLE, id, now) == 1) return true;
        if (getProviderTask(id).isPresent()) return false;
        return deleteExpiredIfUnleased(LEGACY_TABLE, id, now) == 1;
    }

    private int deleteExpiredIfUnleased(String table, String id, long now) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM " + table
                        + " WHERE id=? AND expires_at IS NOT NULL AND expires_at<=?"
                        + " AND (poll_lease_owner IS NULL OR (poll_lease_until IS NOT NULL AND poll_lease_until<?))")) {
            ps.setString(1, id);
            ps.setLong(2, now);
            ps.setLong(3, now);
            return ps.executeUpdate();
        }
    }

    @Override
    public int deleteExpired(long now, int limit) throws Exception {
        if (limit <= 0) throw new IllegalArgumentException("Task cleanup limit must be positive");
        int deleted = deleteExpiredFrom(PROVIDER_TABLE, now, limit);
        if (deleted < limit) {
            deleted += deleteExpiredFrom(LEGACY_TABLE, now, limit - deleted);
        }
        return deleted;
    }

    private int deleteExpiredFrom(String table, long now, int limit) throws Exception {
        if (limit <= 0) return 0;
        java.util.ArrayList<String> ids = new java.util.ArrayList<>(Math.min(limit, 1024));
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT id FROM " + table
                        + " WHERE expires_at IS NOT NULL AND expires_at<=?"
                        + " AND (poll_lease_owner IS NULL OR (poll_lease_until IS NOT NULL AND poll_lease_until<?))"
                        + " ORDER BY expires_at,id LIMIT ?")) {
            ps.setLong(1, now);
            ps.setLong(2, now);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ids.add(rs.getString(1));
            }
        }
        if (ids.isEmpty()) return 0;

        int deleted = 0;
        // Re-check expiry in the DELETE so a concurrent tasks/get that extended the TTL wins over cleanup.
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM " + table
                        + " WHERE id=? AND expires_at IS NOT NULL AND expires_at<=?"
                        + " AND (poll_lease_owner IS NULL OR (poll_lease_until IS NOT NULL AND poll_lease_until<?))")) {
            for (String id : ids) {
                ps.setString(1, id);
                ps.setLong(2, now);
                ps.setLong(3, now);
                ps.addBatch();
            }
            for (int count : ps.executeBatch()) {
                if (count > 0) {
                    deleted += count;
                } else if (count == java.sql.Statement.SUCCESS_NO_INFO) {
                    deleted++;
                } else if (count == java.sql.Statement.EXECUTE_FAILED) {
                    throw new SQLException("Task cleanup batch delete failed");
                }
            }
        }
        return Math.min(deleted, limit);
    }

    private int deleteFrom(String table, String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM " + table + " WHERE id=?")) {
            ps.setString(1, id);
            return ps.executeUpdate();
        }
    }

    @Override
    public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) throws Exception {
        if (acquirePollLease(PROVIDER_TABLE, id, owner, leaseUntil, now)) return true;
        if (getProviderTask(id).isPresent()) return false;
        return acquirePollLease(LEGACY_TABLE, id, owner, leaseUntil, now);
    }

    private boolean acquirePollLease(String table, String id, String owner, long leaseUntil, long now)
            throws Exception {
        String sql = "UPDATE " + table
                + " SET poll_lease_owner=?,poll_lease_until=?,next_poll_at=NULL,updated_at=? "
                + "WHERE id=? AND (status_fingerprint IS NULL OR status_fingerprint NOT LIKE 'T:%') "
                + "AND (next_poll_at IS NULL OR next_poll_at<=?) "
                + "AND (poll_lease_owner IS NULL OR (poll_lease_until IS NOT NULL AND poll_lease_until<?))";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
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
        if (updateRuntimeHints(PROVIDER_TABLE, id, expiresAt, pollIntervalMs, now) == 0) {
            updateRuntimeHints(LEGACY_TABLE, id, expiresAt, pollIntervalMs, now);
        }
    }

    private int updateRuntimeHints(String table, String id, Long expiresAt, Long pollIntervalMs, long now)
            throws Exception {
        // Runtime hints may be refreshed concurrently by an explicit tasks/get while a subscription poll owns the
        // lease. Tighten the pending deadline monotonically so a newer shorter cadence cannot be overwritten by a
        // stale poll completion. A missing pollIntervalMs means "no upstream delay hint"; using now keeps the task
        // eligible for the subscription's configured fallback cadence instead of manufacturing a longer delay.
        long candidateNextPollAt = saturatingAdd(now, pollIntervalMs == null ? 0L : pollIntervalMs);
        String sql = "UPDATE " + table
                + " SET expires_at=?,poll_interval_ms=?,"
                + "next_poll_at=CASE WHEN next_poll_at IS NULL OR next_poll_at>? THEN ? ELSE next_poll_at END,"
                + "updated_at=? WHERE id=?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            nullableLong(ps, 1, expiresAt);
            nullableLong(ps, 2, pollIntervalMs);
            ps.setLong(3, candidateNextPollAt);
            ps.setLong(4, candidateNextPollAt);
            ps.setLong(5, now);
            ps.setString(6, id);
            return ps.executeUpdate();
        }
    }

    @Override
    public boolean updateRuntimeHintsIfNewer(
            String id, long upstreamUpdatedAt, Long expiresAt, Long pollIntervalMs, long now, String leaseOwner)
            throws Exception {
        return updateRuntimeHintsIfNewer(
                id, Instant.ofEpochMilli(upstreamUpdatedAt), expiresAt, pollIntervalMs, now, leaseOwner);
    }

    @Override
    public boolean updateRuntimeHintsIfNewer(
            String id, Instant upstreamUpdatedAt, Long expiresAt, Long pollIntervalMs, long now, String leaseOwner)
            throws Exception {
        if (updateRuntimeHintsIfNewer(PROVIDER_TABLE, id, upstreamUpdatedAt, expiresAt, pollIntervalMs, now, leaseOwner)
                == 1) {
            return true;
        }
        // A zero-row update can mean either "stale/wrong lease" or "not a provider row". Do not fall through into
        // a legacy row with the same id when the canonical provider row exists.
        if (getProviderTask(id).isPresent()) return false;
        return updateRuntimeHintsIfNewer(
                        LEGACY_TABLE, id, upstreamUpdatedAt, expiresAt, pollIntervalMs, now, leaseOwner)
                == 1;
    }

    private int updateRuntimeHintsIfNewer(
            String table,
            String id,
            Instant upstreamUpdatedAt,
            Long expiresAt,
            Long pollIntervalMs,
            long now,
            String leaseOwner)
            throws Exception {
        boolean explicitRefresh = leaseOwner == null;
        long candidateNextPollAt = saturatingAdd(now, pollIntervalMs == null ? 0L : pollIntervalMs);
        String leasePredicate = explicitRefresh
                ? " AND poll_lease_owner IS NULL"
                : " AND poll_lease_owner=? AND poll_lease_until IS NOT NULL AND poll_lease_until>=?";
        String nextPollMutation = explicitRefresh
                ? "next_poll_at=CASE WHEN next_poll_at IS NULL OR next_poll_at>? THEN ? ELSE next_poll_at END,"
                : "";
        String sql = "UPDATE " + table
                + " SET expires_at=?,poll_interval_ms=?,upstream_updated_at=?,"
                + "upstream_updated_at_seconds=?,upstream_updated_at_nanos=?,"
                + nextPollMutation
                + "updated_at=? WHERE id=? "
                + "AND (upstream_updated_at IS NULL OR upstream_updated_at<=?) "
                + "AND (upstream_updated_at_seconds IS NULL"
                + " OR upstream_updated_at_nanos IS NULL"
                + " OR upstream_updated_at_seconds<?"
                + " OR (upstream_updated_at_seconds=? AND upstream_updated_at_nanos<=?))"
                + leasePredicate;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            nullableLong(ps, i++, expiresAt);
            nullableLong(ps, i++, pollIntervalMs);
            ps.setLong(i++, upstreamUpdatedAt.toEpochMilli());
            ps.setLong(i++, upstreamUpdatedAt.getEpochSecond());
            ps.setInt(i++, upstreamUpdatedAt.getNano());
            if (explicitRefresh) {
                ps.setLong(i++, candidateNextPollAt);
                ps.setLong(i++, candidateNextPollAt);
            }
            ps.setLong(i++, now);
            ps.setString(i++, id);
            ps.setLong(i++, upstreamUpdatedAt.toEpochMilli());
            ps.setLong(i++, upstreamUpdatedAt.getEpochSecond());
            ps.setLong(i++, upstreamUpdatedAt.getEpochSecond());
            ps.setInt(i++, upstreamUpdatedAt.getNano());
            if (leaseOwner != null) {
                ps.setString(i++, leaseOwner);
                ps.setLong(i, now);
            }
            return ps.executeUpdate();
        }
    }

    @Override
    public void completePoll(String id, String owner, Long nextPollAt, long now) throws Exception {
        if (completePoll(PROVIDER_TABLE, id, owner, nextPollAt, now) == 1) return;
        if (getProviderTask(id).isPresent()) return;
        completePoll(LEGACY_TABLE, id, owner, nextPollAt, now);
    }

    private int completePoll(String table, String id, String owner, Long nextPollAt, long now) throws Exception {
        String sql;
        if (nextPollAt == null) {
            // Terminal completion intentionally clears any runtime-hint candidate.
            sql = "UPDATE " + table
                    + " SET next_poll_at=NULL,poll_lease_owner=NULL,poll_lease_until=NULL,updated_at=?"
                    + " WHERE id=? AND poll_lease_owner=?"
                    + " AND poll_lease_until IS NOT NULL AND poll_lease_until>=?";
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, now);
                ps.setString(2, id);
                ps.setString(3, owner);
                ps.setLong(4, now);
                return ps.executeUpdate();
            }
        }
        // Runtime-hint refreshes can tighten next_poll_at while this lease is in flight. Preserve the earliest
        // deadline so completing an older poll cannot delay a newer shorter cadence.
        sql = "UPDATE " + table
                + " SET next_poll_at=CASE WHEN next_poll_at IS NULL OR next_poll_at>? THEN ? ELSE next_poll_at END,"
                + "poll_lease_owner=NULL,poll_lease_until=NULL,updated_at=?"
                + " WHERE id=? AND poll_lease_owner=?"
                + " AND poll_lease_until IS NOT NULL AND poll_lease_until>=?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, nextPollAt);
            ps.setLong(2, nextPollAt);
            ps.setLong(3, now);
            ps.setString(4, id);
            ps.setString(5, owner);
            ps.setLong(6, now);
            return ps.executeUpdate();
        }
    }

    @Override
    public void failPoll(String id, String owner, Long nextPollAt, long now) throws Exception {
        if (failPoll(PROVIDER_TABLE, id, owner, nextPollAt, now) == 1) return;
        if (getProviderTask(id).isPresent()) return;
        failPoll(LEGACY_TABLE, id, owner, nextPollAt, now);
    }

    private int failPoll(String table, String id, String owner, Long nextPollAt, long now) throws Exception {
        String sql = "UPDATE " + table
                + " SET next_poll_at=?,poll_lease_owner=NULL,poll_lease_until=NULL,updated_at=?"
                + " WHERE id=? AND poll_lease_owner=?"
                + " AND poll_lease_until IS NOT NULL AND poll_lease_until>=?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            nullableLong(ps, 1, nextPollAt);
            ps.setLong(2, now);
            ps.setString(3, id);
            ps.setString(4, owner);
            ps.setLong(5, now);
            return ps.executeUpdate();
        }
    }

    /** Exact same datasource object is required for a shared Task/outbox transaction. */
    boolean sharesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    /**
     * Called with the journal's open transaction: neither the owner/lease fence
     * nor the upstream-version fence may be bypassed by a competing replica.
     * An unchanged fingerprint must not create another outbox event.
     */
    int updateFingerprintInTransaction(
            Connection connection,
            String id,
            String owner,
            Instant expectedUpstreamUpdatedAt,
            String fingerprint,
            long now)
            throws Exception {
        int changed = updateFingerprintInTransaction(
                connection, PROVIDER_TABLE, id, owner, expectedUpstreamUpdatedAt, fingerprint, now);
        if (changed == 1) return 1;
        // Do not fall through to an old legacy row with the same ID if the
        // canonical provider task still exists but failed its lease/version fence.
        try (PreparedStatement exists =
                connection.prepareStatement("SELECT 1 FROM " + PROVIDER_TABLE + " WHERE id=?")) {
            exists.setString(1, id);
            try (ResultSet rows = exists.executeQuery()) {
                if (rows.next()) return 0;
            }
        }
        return updateFingerprintInTransaction(
                connection, LEGACY_TABLE, id, owner, expectedUpstreamUpdatedAt, fingerprint, now);
    }

    private static int updateFingerprintInTransaction(
            Connection connection,
            String table,
            String id,
            String owner,
            Instant expectedUpstreamUpdatedAt,
            String fingerprint,
            long now)
            throws Exception {
        String sql = "UPDATE " + table
                + " SET status_fingerprint=?,updated_at=?"
                + " WHERE id=? AND poll_lease_owner=?"
                + " AND poll_lease_until IS NOT NULL AND poll_lease_until>=?"
                + " AND upstream_updated_at=?"
                + " AND upstream_updated_at_seconds=?"
                + " AND upstream_updated_at_nanos=?"
                + " AND (status_fingerprint IS NULL OR status_fingerprint<>?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            nullable(ps, 1, fingerprint);
            ps.setLong(2, now);
            ps.setString(3, id);
            ps.setString(4, owner);
            ps.setLong(5, now);
            ps.setLong(6, expectedUpstreamUpdatedAt.toEpochMilli());
            ps.setLong(7, expectedUpstreamUpdatedAt.getEpochSecond());
            ps.setInt(8, expectedUpstreamUpdatedAt.getNano());
            nullable(ps, 9, fingerprint);
            return ps.executeUpdate();
        }
    }

    @Override
    public void updateStatusFingerprint(String id, String fingerprint, long now) throws Exception {
        if (updateStatusFingerprintInTable(PROVIDER_TABLE, id, fingerprint, now) == 0) {
            updateStatusFingerprintInTable(LEGACY_TABLE, id, fingerprint, now);
        }
    }

    private int updateStatusFingerprintInTable(String table, String id, String fingerprint, long now) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE " + table + " SET status_fingerprint=?,updated_at=? WHERE id=?")) {
            nullable(ps, 1, fingerprint);
            ps.setLong(2, now);
            ps.setString(3, id);
            return ps.executeUpdate();
        }
    }

    @Override
    public boolean updateStatusFingerprint(String id, String owner, String fingerprint, long now) throws Exception {
        if (updateStatusFingerprint(PROVIDER_TABLE, id, owner, fingerprint, now) == 1) return true;
        if (getProviderTask(id).isPresent()) return false;
        return updateStatusFingerprint(LEGACY_TABLE, id, owner, fingerprint, now) == 1;
    }

    private int updateStatusFingerprint(String table, String id, String owner, String fingerprint, long now)
            throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE " + table
                        + " SET status_fingerprint=?,updated_at=? WHERE id=? AND poll_lease_owner=?"
                        + " AND poll_lease_until IS NOT NULL AND poll_lease_until>=?")) {
            nullable(ps, 1, fingerprint);
            ps.setLong(2, now);
            ps.setString(3, id);
            ps.setString(4, owner);
            ps.setLong(5, now);
            return ps.executeUpdate();
        }
    }

    @Override
    public boolean updateStatusFingerprint(
            String id, String owner, Instant expectedUpstreamUpdatedAt, String fingerprint, long now) throws Exception {
        if (updateStatusFingerprint(PROVIDER_TABLE, id, owner, expectedUpstreamUpdatedAt, fingerprint, now) == 1) {
            return true;
        }
        if (getProviderTask(id).isPresent()) return false;
        return updateStatusFingerprint(LEGACY_TABLE, id, owner, expectedUpstreamUpdatedAt, fingerprint, now) == 1;
    }

    private int updateStatusFingerprint(
            String table, String id, String owner, Instant expectedUpstreamUpdatedAt, String fingerprint, long now)
            throws Exception {
        String sql = "UPDATE " + table
                + " SET status_fingerprint=?,updated_at=?"
                + " WHERE id=? AND poll_lease_owner=?"
                + " AND poll_lease_until IS NOT NULL AND poll_lease_until>=?"
                + " AND upstream_updated_at=?"
                + " AND upstream_updated_at_seconds=?"
                + " AND upstream_updated_at_nanos=?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            nullable(ps, 1, fingerprint);
            ps.setLong(2, now);
            ps.setString(3, id);
            ps.setString(4, owner);
            ps.setLong(5, now);
            ps.setLong(6, expectedUpstreamUpdatedAt.toEpochMilli());
            ps.setLong(7, expectedUpstreamUpdatedAt.getEpochSecond());
            ps.setInt(8, expectedUpstreamUpdatedAt.getNano());
            return ps.executeUpdate();
        }
    }

    private TaskBinding readProvider(ResultSet rs) throws Exception {
        return new TaskBinding(
                rs.getString("id"),
                rs.getString("provider_type"),
                rs.getString("provider_id"),
                secretCipher.decrypt(rs.getString("provider_task_id_enc")),
                rs.getString("creator_subject"),
                rs.getString("creator_workload_id"),
                rs.getString("source_method"),
                rs.getString("source_name"),
                rs.getString("source_entity_id"),
                nullableLong(rs, "source_entity_version"),
                rs.getString("required_permission"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getString("server_id"),
                rs.getLong("created_at"),
                nullableLong(rs, "expires_at"),
                rs.getLong("updated_at"),
                nullableLong(rs, "poll_interval_ms"),
                nullableLong(rs, "next_poll_at"),
                rs.getString("status_fingerprint"),
                rs.getString("poll_lease_owner"),
                nullableLong(rs, "poll_lease_until"));
    }

    private TaskBinding readLegacy(ResultSet rs) throws Exception {
        return new TaskBinding(
                rs.getString("id"),
                rs.getString("provider_type"),
                rs.getString("gateway_id"),
                secretCipher.decrypt(rs.getString("upstream_task_id_enc")),
                rs.getString("creator_subject"),
                rs.getString("creator_workload_id"),
                rs.getString("source_method"),
                rs.getString("source_name"),
                rs.getString("source_entity_id"),
                nullableLong(rs, "source_entity_version"),
                rs.getString("required_permission"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getString("server_id"),
                rs.getLong("created_at"),
                nullableLong(rs, "expires_at"),
                rs.getLong("updated_at"),
                nullableLong(rs, "poll_interval_ms"),
                nullableLong(rs, "next_poll_at"),
                rs.getString("status_fingerprint"),
                rs.getString("poll_lease_owner"),
                nullableLong(rs, "poll_lease_until"));
    }

    private static void nullable(PreparedStatement ps, int index, String value) throws Exception {
        if (value == null) ps.setNull(index, Types.VARCHAR);
        else ps.setString(index, value);
    }

    private static void nullableLong(PreparedStatement ps, int index, Long value) throws Exception {
        if (value == null) ps.setNull(index, Types.BIGINT);
        else ps.setLong(index, value);
    }

    private static Long nullableLong(ResultSet rs, String column) throws Exception {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static void nullableInt(PreparedStatement ps, int index, Integer value) throws Exception {
        if (value == null) ps.setNull(index, Types.INTEGER);
        else ps.setInt(index, value);
    }

    private static Integer nullableInt(ResultSet rs, String column) throws Exception {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static int compareVersion(long seconds, int nanos, Instant candidate) {
        int secondsOrder = Long.compare(seconds, candidate.getEpochSecond());
        return secondsOrder != 0 ? secondsOrder : Integer.compare(nanos, candidate.getNano());
    }

    private static long saturatingAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        return left + right;
    }
}
