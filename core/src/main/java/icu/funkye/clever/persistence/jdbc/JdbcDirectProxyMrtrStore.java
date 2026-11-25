package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.DirectProxyMrtrBinding;
import icu.funkye.clever.mcp.DirectProxyMrtrStore;
import icu.funkye.clever.security.SecretCipher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Durable encrypted, one-use Direct Proxy MRTR continuation storage.
 *
 * <p>No in-memory ownership cache: a second JVM with the same secret key
 * observes exactly the same authorization, expiry and consumption boundary.
 * A successful consume is deliberately irreversible; upstream retry after an
 * ambiguous network outcome is not safe without a separate idempotency
 * protocol. This store is inert until the Direct Proxy dispatcher is wired.</p>
 */
public final class JdbcDirectProxyMrtrStore implements DirectProxyMrtrStore {
    public static final int MAX_UPSTREAM_STATE_BYTES = 8 * 1024;
    public static final int MAX_INPUT_REQUESTS_BYTES = 32 * 1024;
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcDirectProxyMrtrStore(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
        this.secretCipher = java.util.Objects.requireNonNull(secretCipher, "secretCipher");
    }

    /** Persist only encrypted upstream state and input requests; never persist a client token in plaintext. */
    @Override
    public DirectProxyMrtrBinding create(DirectProxyMrtrBinding binding) throws Exception {
        java.util.Objects.requireNonNull(binding, "binding");
        byte[] opaqueBytes = binding.upstreamRequestState().getBytes(StandardCharsets.UTF_8);
        if (opaqueBytes.length > MAX_UPSTREAM_STATE_BYTES) {
            throw new IllegalArgumentException("MRTR upstream state exceeds size budget");
        }
        JsonNode requests = binding.inputRequests();
        String requestsJson = requests == null ? null : JSON.writeValueAsString(requests);
        if (requestsJson != null && requestsJson.getBytes(StandardCharsets.UTF_8).length > MAX_INPUT_REQUESTS_BYTES) {
            throw new IllegalArgumentException("MRTR input requests exceed size budget");
        }

        String sql =
                """
                INSERT INTO clever_direct_mrtr_binding
                (id,gateway_id,gateway_version,tool_name,arguments_fingerprint,
                 creator_subject,credential_type,creator_workload_id,upstream_state_enc,
                 input_requests_enc,created_at,expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, binding.id());
            ps.setString(2, binding.gatewayId());
            ps.setLong(3, binding.gatewayVersion());
            ps.setString(4, binding.toolName());
            ps.setString(5, binding.argumentsFingerprint());
            ps.setString(6, binding.creatorSubject());
            ps.setString(7, binding.credentialType().name());
            ps.setString(8, binding.creatorWorkloadId());
            ps.setString(9, secretCipher.encrypt(binding.upstreamRequestState()));
            ps.setString(10, requestsJson == null ? null : secretCipher.encrypt(requestsJson));
            ps.setLong(11, binding.createdAt());
            ps.setLong(12, binding.expiresAt());
            if (ps.executeUpdate() != 1) throw new IllegalStateException("MRTR binding was not persisted");
        }
        return binding;
    }

    /**
     * One atomic CAS fenced by every ownership and replay boundary. Never
     * read or decrypt a row before its one-use claim is successful.
     */
    @Override
    public Optional<DirectProxyMrtrBinding> consumeOnce(
            String id,
            Principal principal,
            String gatewayId,
            long gatewayVersion,
            String toolName,
            String argumentsFingerprint,
            long now)
            throws Exception {
        if (id == null
                || id.isBlank()
                || principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || gatewayId == null
                || toolName == null
                || argumentsFingerprint == null
                || argumentsFingerprint.isBlank()) {
            return Optional.empty();
        }
        String workload = principal.workloadIdentity() == null
                ? null
                : principal.workloadIdentity().id();
        String workloadSql = workload == null ? "creator_workload_id IS NULL" : "creator_workload_id=?";
        String claimSql = "UPDATE clever_direct_mrtr_binding SET consumed_at=?"
                + " WHERE id=? AND creator_subject=? AND credential_type=? AND "
                + workloadSql + " AND gateway_id=? AND gateway_version=?"
                + " AND tool_name=? AND arguments_fingerprint=?"
                + " AND consumed_at IS NULL AND expires_at>?";
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                int updated;
                try (PreparedStatement claim = c.prepareStatement(claimSql)) {
                    int i = 1;
                    claim.setLong(i++, now);
                    claim.setString(i++, id);
                    claim.setString(i++, principal.subject());
                    claim.setString(i++, principal.credentialType().name());
                    if (workload != null) claim.setString(i++, workload);
                    claim.setString(i++, gatewayId);
                    claim.setLong(i++, gatewayVersion);
                    claim.setString(i++, toolName);
                    claim.setString(i++, argumentsFingerprint);
                    claim.setLong(i, now);
                    updated = claim.executeUpdate();
                }
                if (updated != 1) {
                    c.rollback();
                    return Optional.empty();
                }
                DirectProxyMrtrBinding value;
                try (PreparedStatement read = c.prepareStatement(
                        """
                        SELECT id,gateway_id,gateway_version,tool_name,arguments_fingerprint,
                               creator_subject,credential_type,creator_workload_id,upstream_state_enc,
                               input_requests_enc,created_at,expires_at
                        FROM clever_direct_mrtr_binding WHERE id=?
                        """)) {
                    read.setString(1, id);
                    try (ResultSet rows = read.executeQuery()) {
                        if (!rows.next()) throw new IllegalStateException("Claimed MRTR state disappeared");
                        String requests = secretCipher.decrypt(rows.getString("input_requests_enc"));
                        JsonNode input = requests == null ? null : JSON.readTree(requests);
                        value = new DirectProxyMrtrBinding(
                                rows.getString("id"),
                                rows.getString("gateway_id"),
                                rows.getLong("gateway_version"),
                                rows.getString("tool_name"),
                                rows.getString("arguments_fingerprint"),
                                rows.getString("creator_subject"),
                                icu.funkye.clever.auth.CredentialType.valueOf(rows.getString("credential_type")),
                                rows.getString("creator_workload_id"),
                                secretCipher.decrypt(rows.getString("upstream_state_enc")),
                                input,
                                rows.getLong("created_at"),
                                rows.getLong("expires_at"));
                    }
                }
                c.commit();
                return Optional.of(value);
            } catch (Exception | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcDirectProxyMrtrStore.java:171",
                        failure);
                try {
                    c.rollback();
                } catch (Exception rollbackError) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcDirectProxyMrtrStore.java:177",
                            rollbackError);
                    failure.addSuppressed(rollbackError);
                }
                throw failure;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
    }

    /** Bounded portable cleanup; no full-table unbounded DELETE on request paths. */
    @Override
    public int deleteExpired(long now, int limit) throws Exception {
        if (limit <= 0 || limit > 10_000) throw new IllegalArgumentException("Invalid MRTR cleanup limit");
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                List<String> ids = new ArrayList<>();
                try (PreparedStatement select = c.prepareStatement("SELECT id FROM clever_direct_mrtr_binding "
                        + "WHERE expires_at<=? ORDER BY expires_at,id LIMIT ?")) {
                    select.setLong(1, now);
                    select.setInt(2, limit);
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) ids.add(rs.getString(1));
                    }
                }
                if (ids.isEmpty()) {
                    c.commit();
                    return 0;
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                int removed;
                try (PreparedStatement delete =
                        c.prepareStatement("DELETE FROM clever_direct_mrtr_binding WHERE id IN (" + placeholders
                                + ") AND expires_at<=?")) {
                    int i = 1;
                    for (String id : ids) delete.setString(i++, id);
                    delete.setLong(i, now);
                    removed = delete.executeUpdate();
                }
                c.commit();
                return removed;
            } catch (Exception | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcDirectProxyMrtrStore.java:223",
                        failure);
                try {
                    c.rollback();
                } catch (Exception rollbackError) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcDirectProxyMrtrStore.java:229",
                            rollbackError);
                    failure.addSuppressed(rollbackError);
                }
                throw failure;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
    }
}
