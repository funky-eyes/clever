package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;
import icu.funkye.clever.oauth.GatewayOAuthState;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.oauth.RegisteredOAuthClient;
import icu.funkye.clever.oauth.RegisteredOAuthClientMetadata;
import icu.funkye.clever.security.SecretCipher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** JDBC-backed encrypted OAuth vault with multi-replica Authorization Code, DCR and RFC 8693 coordination. */
public final class JdbcGatewayOAuthStore implements GatewayOAuthStore {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final DataSource dataSource;
    private final SecretCipher secretCipher;
    private final Clock clock;

    public JdbcGatewayOAuthStore(DataSource dataSource, SecretCipher secretCipher) {
        this(dataSource, secretCipher, Clock.systemUTC());
    }

    public JdbcGatewayOAuthStore(DataSource dataSource, SecretCipher secretCipher, Clock clock) {
        this.dataSource = dataSource;
        this.secretCipher = secretCipher;
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
    }

    @Override
    public boolean available() {
        return secretCipher.configured();
    }

    @Override
    public Optional<GatewayOAuthToken> findToken(String gatewayId, String userId) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT * FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readToken(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public void saveToken(GatewayOAuthToken token) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                // The user row is a pre-existing, portable durable mutex. It also serializes this compatibility
                // write with state creation and fenced callback publication on every Clever replica.
                lockAuthorizationScope(c, token.userId());
                if (updateToken(c, token) == 0) insertToken(c, token);
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:78", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean saveAuthorizedToken(GatewayOAuthToken token, String stateHash) throws Exception {
        requireAvailable();
        if (stateHash == null || stateHash.isBlank()) throw new IllegalArgumentException("stateHash is required");
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                lockAuthorizationScope(c, token.userId());
                if (!ownsConsumedAuthorizationState(c, token.gatewayId(), token.userId(), stateHash)) {
                    c.commit();
                    return false;
                }
                // updateToken clears refresh_lease_id/refresh_lease_until, fencing any slow refresher before it
                // can publish a predecessor credential after this authorization succeeds.
                if (updateToken(c, token) == 0) insertToken(c, token);
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_oauth_state WHERE state_hash=? AND gateway_id=? AND user_id=? AND used=?")) {
                    ps.setString(1, stateHash);
                    ps.setString(2, token.gatewayId());
                    ps.setString(3, token.userId());
                    ps.setBoolean(4, true);
                    if (ps.executeUpdate() != 1) {
                        throw new SQLException(
                                "OAuth authorization state changed during fenced credential publication");
                    }
                }
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:118", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean deleteToken(String gatewayId, String userId) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            return ps.executeUpdate() > 0;
        }
    }

    @Override
    public boolean deleteTokenIfAccessToken(String gatewayId, String userId, String rejectedAccessToken)
            throws Exception {
        requireAvailable();
        if (rejectedAccessToken == null || rejectedAccessToken.isBlank()) return false;
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                String encoded;
                try (PreparedStatement ps = c.prepareStatement("SELECT access_token_enc FROM clever_oauth_token "
                        + "WHERE gateway_id=? AND user_id=? FOR UPDATE")) {
                    ps.setString(1, gatewayId);
                    ps.setString(2, userId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.commit();
                            return false;
                        }
                        encoded = rs.getString(1);
                    }
                }
                String currentAccessToken = secretCipher.decrypt(encoded);
                boolean same = MessageDigest.isEqual(
                        currentAccessToken.getBytes(StandardCharsets.UTF_8),
                        rejectedAccessToken.getBytes(StandardCharsets.UTF_8));
                if (!same) {
                    c.commit();
                    return false;
                }
                int deleted;
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {
                    ps.setString(1, gatewayId);
                    ps.setString(2, userId);
                    deleted = ps.executeUpdate();
                }
                if (deleted != 1) throw new SQLException("OAuth credential disappeared during fenced 401 invalidation");
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:181", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean deleteTokenIfCurrent(GatewayOAuthToken expected) throws Exception {
        requireAvailable();
        if (expected == null
                || expected.storageRevision() == null
                || expected.storageRevision().isBlank()) return false;
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                String encoded;
                try (PreparedStatement ps = c.prepareStatement("SELECT access_token_enc FROM clever_oauth_token "
                        + "WHERE gateway_id=? AND user_id=? FOR UPDATE")) {
                    ps.setString(1, expected.gatewayId());
                    ps.setString(2, expected.userId());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.commit();
                            return false;
                        }
                        encoded = rs.getString(1);
                    }
                }
                if (!MessageDigest.isEqual(
                        tokenRevision(encoded).getBytes(StandardCharsets.US_ASCII),
                        expected.storageRevision().getBytes(StandardCharsets.US_ASCII))) {
                    c.commit();
                    return false;
                }
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {
                    ps.setString(1, expected.gatewayId());
                    ps.setString(2, expected.userId());
                    if (ps.executeUpdate() != 1)
                        throw new SQLException("OAuth credential disappeared during fenced invalidation");
                }
                c.commit();
                return true;
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean tryAcquireRefreshLease(
            String gatewayId, String userId, String leaseId, long nowEpochSeconds, long leaseUntilEpochSeconds)
            throws Exception {
        requireAvailable();
        if (leaseId == null || leaseId.isBlank()) throw new IllegalArgumentException("leaseId is required");
        if (leaseUntilEpochSeconds <= nowEpochSeconds)
            throw new IllegalArgumentException("refresh lease must expire in the future");
        String sql =
                """
                UPDATE clever_oauth_token
                SET refresh_lease_id=?,refresh_lease_until=?
                WHERE gateway_id=? AND user_id=?
                  AND (refresh_lease_until IS NULL OR refresh_lease_until<=?)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, leaseId);
            ps.setLong(2, leaseUntilEpochSeconds);
            ps.setString(3, gatewayId);
            ps.setString(4, userId);
            ps.setLong(5, nowEpochSeconds);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean refreshLeaseActive(String gatewayId, String userId, long nowEpochSeconds) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT refresh_lease_id,refresh_lease_until "
                        + "FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getString(1) != null && rs.getLong(2) > observedNow(nowEpochSeconds);
            }
        }
    }

    @Override
    public boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) throws Exception {
        requireAvailable();
        String sql =
                """
                UPDATE clever_oauth_token
                SET issuer=?,access_token_enc=?,refresh_token_enc=?,token_type=?,expires_at=?,scopes_json=?,
                    refresh_lease_id=NULL,refresh_lease_until=NULL,updated_at=?,endpoint_binding=?
                WHERE gateway_id=? AND user_id=? AND refresh_lease_id=? AND refresh_lease_until>?
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                long until = lockedRefreshLeaseUntil(c, token.gatewayId(), token.userId(), leaseId);
                if (until <= observedNow(token.updatedAt())) {
                    c.rollback();
                    return false;
                }
                int changed;
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    bindMutableToken(ps, token);
                    ps.setString(9, token.gatewayId());
                    ps.setString(10, token.userId());
                    ps.setString(11, leaseId);
                    ps.setLong(12, token.updatedAt());
                    changed = ps.executeUpdate();
                }
                if (changed != 1 || until <= observedNow(token.updatedAt())) {
                    c.rollback();
                    return false;
                }
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:266", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean deleteTokenIfRefreshLease(String gatewayId, String userId, String leaseId, long nowEpochSeconds)
            throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                long until = lockedRefreshLeaseUntil(c, gatewayId, userId, leaseId);
                if (until <= observedNow(nowEpochSeconds)) {
                    c.rollback();
                    return false;
                }
                int changed;
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_token WHERE gateway_id=? AND user_id=? "
                                + "AND refresh_lease_id=? AND refresh_lease_until>?")) {
                    ps.setString(1, gatewayId);
                    ps.setString(2, userId);
                    ps.setString(3, leaseId);
                    ps.setLong(4, nowEpochSeconds);
                    changed = ps.executeUpdate();
                }
                if (changed != 1 || until <= observedNow(nowEpochSeconds)) {
                    c.rollback();
                    return false;
                }
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:306", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private long observedNow(long supplied) {
        return Math.max(supplied, clock.instant().getEpochSecond());
    }

    private long lockedRefreshLeaseUntil(Connection c, String gatewayId, String userId, String leaseId)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT refresh_lease_id,refresh_lease_until "
                + "FROM clever_oauth_token WHERE gateway_id=? AND user_id=? FOR UPDATE")) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && Objects.equals(leaseId, rs.getString(1)) ? rs.getLong(2) : 0;
            }
        }
    }

    @Override
    public void releaseRefreshLease(String gatewayId, String userId, String leaseId) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_oauth_token SET refresh_lease_id=NULL,refresh_lease_until=NULL "
                                + "WHERE gateway_id=? AND user_id=? AND refresh_lease_id=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            ps.setString(3, leaseId);
            ps.executeUpdate();
        }
    }

    @Override
    public void createState(GatewayOAuthState state) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                lockAuthorizationScope(c, state.userId());
                // Starting a newer authorization transaction supersedes both unconsumed and already-consumed
                // predecessors for this exact Gateway/user. A slow predecessor callback therefore loses its
                // database commit capability even if its remote token exchange is already in flight.
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_state WHERE gateway_id=? AND user_id=?")) {
                    ps.setString(1, state.gatewayId());
                    ps.setString(2, state.userId());
                    ps.executeUpdate();
                }
                insertState(c, state);
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:366", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public Optional<GatewayOAuthState> consumeState(String stateHash, long nowEpochSeconds) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                int claimed;
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_oauth_state SET used=? WHERE state_hash=? AND used=? AND expires_at>?")) {
                    ps.setBoolean(1, true);
                    ps.setString(2, stateHash);
                    ps.setBoolean(3, false);
                    ps.setLong(4, nowEpochSeconds);
                    claimed = ps.executeUpdate();
                }
                if (claimed != 1) {
                    c.commit();
                    return Optional.empty();
                }
                GatewayOAuthState state;
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_oauth_state WHERE state_hash=?")) {
                    ps.setString(1, stateHash);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new SQLException("Consumed OAuth state disappeared before readback");
                        state = readState(rs);
                    }
                }
                c.commit();
                return Optional.of(state);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:407", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public int deleteExpiredStates(long nowEpochSeconds) throws Exception {
        requireAvailable();
        // A consumed state is intentionally retained until fenced callback publication succeeds. Removing all
        // used states here would let an unrelated beginAuthorization invalidate an in-flight callback globally.
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM clever_oauth_state WHERE expires_at<=?")) {
            ps.setLong(1, nowEpochSeconds);
            return ps.executeUpdate();
        }
    }

    private static final String REGISTERED_CLIENT_METADATA_COLUMNS =
            """
            gateway_id,issuer,client_id,redirect_uris_json,grant_types_json,response_types_json,scopes_json,
            token_endpoint_auth_method,registration_client_uri,client_secret_expires_at,created_at,updated_at,
            CASE WHEN client_secret_enc IS NULL THEN FALSE ELSE TRUE END AS client_secret_set,
            CASE WHEN registration_access_token_enc IS NULL THEN FALSE ELSE TRUE END AS registration_access_token_set
            """;

    @Override
    public List<RegisteredOAuthClientMetadata> listRegisteredClients() throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT " + REGISTERED_CLIENT_METADATA_COLUMNS
                        + " FROM clever_oauth_registered_client ORDER BY updated_at DESC,gateway_id,issuer_hash")) {
            try (ResultSet rs = ps.executeQuery()) {
                List<RegisteredOAuthClientMetadata> result = new ArrayList<>();
                while (rs.next()) result.add(readRegisteredClientMetadata(rs));
                return List.copyOf(result);
            }
        }
    }

    @Override
    public List<RegisteredOAuthClientMetadata> listRegisteredClients(String gatewayId) throws Exception {
        requireAvailable();
        if (gatewayId == null || gatewayId.isBlank()) throw new IllegalArgumentException("gatewayId is required");
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT " + REGISTERED_CLIENT_METADATA_COLUMNS
                                + " FROM clever_oauth_registered_client WHERE gateway_id=? ORDER BY updated_at DESC,issuer_hash")) {
            ps.setString(1, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                List<RegisteredOAuthClientMetadata> result = new ArrayList<>();
                while (rs.next()) result.add(readRegisteredClientMetadata(rs));
                return List.copyOf(result);
            }
        }
    }

    @Override
    public Optional<RegisteredOAuthClient> findRegisteredClient(String gatewayId, String issuer) throws Exception {
        requireAvailable();
        String hash = issuerHash(issuer);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT * FROM clever_oauth_registered_client WHERE gateway_id=? AND issuer_hash=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, hash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                RegisteredOAuthClient client = readRegisteredClient(rs);
                if (!issuer.equals(client.issuer())) {
                    throw new SQLException("OAuth issuer hash collision detected");
                }
                return Optional.of(client);
            }
        }
    }

    @Override
    public void saveRegisteredClient(RegisteredOAuthClient client) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection()) {
            if (updateRegisteredClient(c, client) > 0) return;
        }
        try (Connection c = dataSource.getConnection()) {
            insertRegisteredClient(c, client);
            return;
        } catch (SQLException insertFailure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:498",
                    insertFailure);
            try (Connection c = dataSource.getConnection()) {
                if (updateRegisteredClient(c, client) > 0) return;
            }
            throw insertFailure;
        }
    }

    @Override
    public boolean saveRegisteredClientIfRegistrationLease(RegisteredOAuthClient client, String leaseId)
            throws Exception {
        requireAvailable();
        if (leaseId == null || leaseId.isBlank()) throw new IllegalArgumentException("leaseId is required");
        String hash = issuerHash(client.issuer());
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                long until = ownsUnexpiredRegistrationLease(c, client, hash, leaseId);
                if (until <= observedNow(client.updatedAt())) {
                    c.commit();
                    return false;
                }
                if (updateRegisteredClient(c, client) == 0) insertRegisteredClient(c, client);
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_oauth_registration_lease WHERE gateway_id=? AND issuer_hash=? AND lease_id=?")) {
                    ps.setString(1, client.gatewayId());
                    ps.setString(2, hash);
                    ps.setString(3, leaseId);
                    if (ps.executeUpdate() != 1)
                        throw new SQLException("OAuth registration lease changed during fenced save");
                }
                if (until <= observedNow(client.updatedAt())) {
                    c.rollback();
                    return false;
                }
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:539", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean deleteRegisteredClient(String gatewayId, String issuer) throws Exception {
        requireAvailable();
        String hash = issuerHash(issuer);
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                // Deleting the lease first fences an already-running registration before its credential write.
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_oauth_registration_lease WHERE gateway_id=? AND issuer_hash=?")) {
                    ps.setString(1, gatewayId);
                    ps.setString(2, hash);
                    ps.executeUpdate();
                }
                int deleted;
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_oauth_registered_client WHERE gateway_id=? AND issuer_hash=?")) {
                    ps.setString(1, gatewayId);
                    ps.setString(2, hash);
                    deleted = ps.executeUpdate();
                }
                c.commit();
                return deleted > 0;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:574", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean tryAcquireRegistrationLease(
            String gatewayId, String issuer, String leaseId, long nowEpochSeconds, long leaseUntilEpochSeconds)
            throws Exception {
        requireAvailable();
        if (leaseId == null || leaseId.isBlank()) throw new IllegalArgumentException("leaseId is required");
        if (leaseUntilEpochSeconds <= nowEpochSeconds)
            throw new IllegalArgumentException("registration lease must expire in the future");
        String issuerHash = issuerHash(issuer);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_oauth_registration_lease SET lease_id=?,lease_until=? "
                                + "WHERE gateway_id=? AND issuer_hash=? AND lease_until<=?")) {
            ps.setString(1, leaseId);
            ps.setLong(2, leaseUntilEpochSeconds);
            ps.setString(3, gatewayId);
            ps.setString(4, issuerHash);
            ps.setLong(5, nowEpochSeconds);
            if (ps.executeUpdate() == 1) return true;
        }
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO clever_oauth_registration_lease(gateway_id,issuer_hash,lease_id,lease_until) VALUES (?,?,?,?)")) {
            ps.setString(1, gatewayId);
            ps.setString(2, issuerHash);
            ps.setString(3, leaseId);
            ps.setLong(4, leaseUntilEpochSeconds);
            ps.executeUpdate();
            return true;
        } catch (SQLException insertFailure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:614",
                    insertFailure);
            if (registrationLeaseExists(gatewayId, issuerHash)) return false;
            throw insertFailure;
        }
    }

    @Override
    public void releaseRegistrationLease(String gatewayId, String issuer, String leaseId) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_oauth_registration_lease WHERE gateway_id=? AND issuer_hash=? AND lease_id=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, issuerHash(issuer));
            ps.setString(3, leaseId);
            ps.executeUpdate();
        }
    }

    @Override
    public boolean supportsTokenExchangeCache() {
        return available();
    }

    @Override
    public Optional<GatewayOAuthExchangeToken> findExchangeToken(
            String gatewayId, String userId, String audienceHash, String exchangeKeyHash) throws Exception {
        requireAvailable();
        String sql = "SELECT * FROM clever_oauth_exchange_token "
                + "WHERE gateway_id=? AND user_id=? AND audience_hash=? AND exchange_key_hash=?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            bindExchangeKey(ps, gatewayId, userId, audienceHash, exchangeKeyHash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(new GatewayOAuthExchangeToken(
                        rs.getString("gateway_id"),
                        rs.getString("user_id"),
                        rs.getString("audience_hash"),
                        rs.getString("exchange_key_hash"),
                        secretCipher.decrypt(rs.getString("access_token_enc")),
                        rs.getLong("expires_at"),
                        rs.getLong("created_at"),
                        rs.getLong("updated_at")));
            }
        }
    }

    @Override
    public boolean tryAcquireExchangeLease(
            String gatewayId,
            String userId,
            String audienceHash,
            String exchangeKeyHash,
            String leaseId,
            long nowEpochSeconds,
            long leaseUntilEpochSeconds)
            throws Exception {
        requireAvailable();
        if (leaseId == null || leaseId.isBlank()) throw new IllegalArgumentException("leaseId is required");
        if (leaseUntilEpochSeconds <= nowEpochSeconds)
            throw new IllegalArgumentException("exchange lease must expire in the future");
        String update = "UPDATE clever_oauth_exchange_lease SET lease_id=?,lease_until=? "
                + "WHERE gateway_id=? AND user_id=? AND audience_hash=? AND exchange_key_hash=? AND lease_until<=?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(update)) {
            ps.setString(1, leaseId);
            ps.setLong(2, leaseUntilEpochSeconds);
            ps.setString(3, gatewayId);
            ps.setString(4, userId);
            ps.setString(5, audienceHash);
            ps.setString(6, exchangeKeyHash);
            ps.setLong(7, nowEpochSeconds);
            if (ps.executeUpdate() == 1) return true;
        }
        String insert = "INSERT INTO clever_oauth_exchange_lease"
                + "(gateway_id,user_id,audience_hash,exchange_key_hash,lease_id,lease_until) VALUES (?,?,?,?,?,?)";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(insert)) {
            ps.setString(1, gatewayId);
            ps.setString(2, userId);
            ps.setString(3, audienceHash);
            ps.setString(4, exchangeKeyHash);
            ps.setString(5, leaseId);
            ps.setLong(6, leaseUntilEpochSeconds);
            ps.executeUpdate();
            return true;
        } catch (SQLException insertFailure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:704",
                    insertFailure);
            if (exchangeLeaseExists(gatewayId, userId, audienceHash, exchangeKeyHash)) return false;
            throw insertFailure;
        }
    }

    @Override
    public boolean saveExchangeTokenIfLease(GatewayOAuthExchangeToken token, String leaseId) throws Exception {
        requireAvailable();
        if (leaseId == null || leaseId.isBlank()) throw new IllegalArgumentException("leaseId is required");
        if (token.expiresAt() <= token.updatedAt())
            throw new IllegalArgumentException("exchange token must expire in the future");
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                long until = ownsUnexpiredExchangeLease(c, token, leaseId);
                if (until <= observedNow(token.updatedAt())) {
                    c.commit();
                    return false;
                }
                if (updateExchangeToken(c, token) == 0) insertExchangeToken(c, token);
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_exchange_lease WHERE gateway_id=? AND user_id=? "
                                + "AND audience_hash=? AND exchange_key_hash=? AND lease_id=?")) {
                    bindExchangeKey(
                            ps, token.gatewayId(), token.userId(), token.audienceHash(), token.exchangeKeyHash());
                    ps.setString(5, leaseId);
                    if (ps.executeUpdate() != 1)
                        throw new SQLException("OAuth exchange lease changed during fenced save");
                }
                if (until <= observedNow(token.updatedAt())) {
                    c.rollback();
                    return false;
                }
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:744", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public void releaseExchangeLease(
            String gatewayId, String userId, String audienceHash, String exchangeKeyHash, String leaseId)
            throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_exchange_lease WHERE gateway_id=? AND user_id=? "
                                + "AND audience_hash=? AND exchange_key_hash=? AND lease_id=?")) {
            bindExchangeKey(ps, gatewayId, userId, audienceHash, exchangeKeyHash);
            ps.setString(5, leaseId);
            ps.executeUpdate();
        }
    }

    @Override
    public boolean deleteExchangeTokenIfAccessToken(
            String gatewayId, String userId, String audienceHash, String exchangeKeyHash, String rejectedAccessToken)
            throws Exception {
        requireAvailable();
        if (rejectedAccessToken == null || rejectedAccessToken.isBlank()) return false;
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                String encoded;
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT access_token_enc FROM clever_oauth_exchange_token "
                                + "WHERE gateway_id=? AND user_id=? AND audience_hash=? AND exchange_key_hash=? FOR UPDATE")) {
                    bindExchangeKey(ps, gatewayId, userId, audienceHash, exchangeKeyHash);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.commit();
                            return false;
                        }
                        encoded = rs.getString(1);
                    }
                }
                String currentAccessToken = secretCipher.decrypt(encoded);
                boolean same = MessageDigest.isEqual(
                        currentAccessToken.getBytes(StandardCharsets.UTF_8),
                        rejectedAccessToken.getBytes(StandardCharsets.UTF_8));
                if (!same) {
                    c.commit();
                    return false;
                }
                int deleted;
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM clever_oauth_exchange_token "
                        + "WHERE gateway_id=? AND user_id=? AND audience_hash=? AND exchange_key_hash=?")) {
                    bindExchangeKey(ps, gatewayId, userId, audienceHash, exchangeKeyHash);
                    deleted = ps.executeUpdate();
                }
                if (deleted != 1)
                    throw new SQLException("OAuth exchange credential disappeared during fenced 401 invalidation");
                c.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:811", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public int deleteExchangeTokens(String gatewayId, String userId, String audienceHash) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_oauth_exchange_lease WHERE gateway_id=? AND user_id=? AND audience_hash=?")) {
                    ps.setString(1, gatewayId);
                    ps.setString(2, userId);
                    ps.setString(3, audienceHash);
                    ps.executeUpdate();
                }
                int deleted;
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_oauth_exchange_token WHERE gateway_id=? AND user_id=? AND audience_hash=?")) {
                    ps.setString(1, gatewayId);
                    ps.setString(2, userId);
                    ps.setString(3, audienceHash);
                    deleted = ps.executeUpdate();
                }
                c.commit();
                return deleted;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:846", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public int deleteExpiredExchangeTokens(long nowEpochSeconds) throws Exception {
        requireAvailable();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_exchange_lease WHERE lease_until<=?")) {
                    ps.setLong(1, nowEpochSeconds);
                    ps.executeUpdate();
                }
                int deleted;
                try (PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_oauth_exchange_token WHERE expires_at<=?")) {
                    ps.setLong(1, nowEpochSeconds);
                    deleted = ps.executeUpdate();
                }
                c.commit();
                return deleted;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:877", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private long ownsUnexpiredExchangeLease(Connection c, GatewayOAuthExchangeToken token, String leaseId)
            throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT lease_id,lease_until FROM clever_oauth_exchange_lease WHERE gateway_id=? AND user_id=? "
                        + "AND audience_hash=? AND exchange_key_hash=? FOR UPDATE")) {
            bindExchangeKey(ps, token.gatewayId(), token.userId(), token.audienceHash(), token.exchangeKeyHash());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && leaseId.equals(rs.getString(1)) ? rs.getLong(2) : 0;
            }
        }
    }

    private boolean exchangeLeaseExists(String gatewayId, String userId, String audienceHash, String exchangeKeyHash)
            throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT 1 FROM clever_oauth_exchange_lease WHERE gateway_id=? AND user_id=? "
                                + "AND audience_hash=? AND exchange_key_hash=?")) {
            bindExchangeKey(ps, gatewayId, userId, audienceHash, exchangeKeyHash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private int updateExchangeToken(Connection c, GatewayOAuthExchangeToken token) throws Exception {
        String sql = "UPDATE clever_oauth_exchange_token SET access_token_enc=?,expires_at=?,updated_at=? "
                + "WHERE gateway_id=? AND user_id=? AND audience_hash=? AND exchange_key_hash=?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, secretCipher.encrypt(token.accessToken()));
            ps.setLong(2, token.expiresAt());
            ps.setLong(3, token.updatedAt());
            ps.setString(4, token.gatewayId());
            ps.setString(5, token.userId());
            ps.setString(6, token.audienceHash());
            ps.setString(7, token.exchangeKeyHash());
            return ps.executeUpdate();
        }
    }

    private void insertExchangeToken(Connection c, GatewayOAuthExchangeToken token) throws Exception {
        String sql = "INSERT INTO clever_oauth_exchange_token"
                + "(gateway_id,user_id,audience_hash,exchange_key_hash,access_token_enc,expires_at,created_at,updated_at) "
                + "VALUES (?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, token.gatewayId());
            ps.setString(2, token.userId());
            ps.setString(3, token.audienceHash());
            ps.setString(4, token.exchangeKeyHash());
            ps.setString(5, secretCipher.encrypt(token.accessToken()));
            ps.setLong(6, token.expiresAt());
            ps.setLong(7, token.createdAt());
            ps.setLong(8, token.updatedAt());
            ps.executeUpdate();
        }
    }

    private static void bindExchangeKey(
            PreparedStatement ps, String gatewayId, String userId, String audienceHash, String exchangeKeyHash)
            throws Exception {
        ps.setString(1, gatewayId);
        ps.setString(2, userId);
        ps.setString(3, audienceHash);
        ps.setString(4, exchangeKeyHash);
    }

    private long ownsUnexpiredRegistrationLease(
            Connection c, RegisteredOAuthClient client, String issuerHash, String leaseId) throws Exception {
        try (PreparedStatement ps =
                c.prepareStatement("SELECT lease_id,lease_until FROM clever_oauth_registration_lease "
                        + "WHERE gateway_id=? AND issuer_hash=? FOR UPDATE")) {
            ps.setString(1, client.gatewayId());
            ps.setString(2, issuerHash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && leaseId.equals(rs.getString(1)) ? rs.getLong(2) : 0;
            }
        }
    }

    private boolean registrationLeaseExists(String gatewayId, String issuerHash) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT 1 FROM clever_oauth_registration_lease WHERE gateway_id=? AND issuer_hash=?")) {
            ps.setString(1, gatewayId);
            ps.setString(2, issuerHash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private int updateRegisteredClient(Connection c, RegisteredOAuthClient client) throws Exception {
        String sql =
                """
                UPDATE clever_oauth_registered_client
                SET issuer=?,client_id=?,client_secret_enc=?,redirect_uris_json=?,grant_types_json=?,response_types_json=?,
                    scopes_json=?,token_endpoint_auth_method=?,registration_client_uri=?,registration_access_token_enc=?,
                    client_secret_expires_at=?,updated_at=?
                WHERE gateway_id=? AND issuer_hash=?
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindRegisteredClientMutable(ps, client);
            ps.setString(13, client.gatewayId());
            ps.setString(14, issuerHash(client.issuer()));
            return ps.executeUpdate();
        }
    }

    private void insertRegisteredClient(Connection c, RegisteredOAuthClient client) throws Exception {
        String sql =
                """
                INSERT INTO clever_oauth_registered_client
                (gateway_id,issuer_hash,issuer,client_id,client_secret_enc,redirect_uris_json,grant_types_json,response_types_json,
                 scopes_json,token_endpoint_auth_method,registration_client_uri,registration_access_token_enc,
                 client_secret_expires_at,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, client.gatewayId());
            ps.setString(2, issuerHash(client.issuer()));
            ps.setString(3, client.issuer());
            ps.setString(4, client.clientId());
            nullable(ps, 5, encryptNullable(client.clientSecret()));
            ps.setString(6, JSON.writeValueAsString(client.redirectUris()));
            ps.setString(7, JSON.writeValueAsString(client.grantTypes()));
            ps.setString(8, JSON.writeValueAsString(client.responseTypes()));
            ps.setString(9, JSON.writeValueAsString(client.scopes()));
            ps.setString(10, client.tokenEndpointAuthMethod());
            nullable(ps, 11, client.registrationClientUri());
            nullable(ps, 12, encryptNullable(client.registrationAccessToken()));
            nullableLong(ps, 13, client.clientSecretExpiresAt());
            ps.setLong(14, client.createdAt());
            ps.setLong(15, client.updatedAt());
            ps.executeUpdate();
        }
    }

    private void bindRegisteredClientMutable(PreparedStatement ps, RegisteredOAuthClient client) throws Exception {
        ps.setString(1, client.issuer());
        ps.setString(2, client.clientId());
        nullable(ps, 3, encryptNullable(client.clientSecret()));
        ps.setString(4, JSON.writeValueAsString(client.redirectUris()));
        ps.setString(5, JSON.writeValueAsString(client.grantTypes()));
        ps.setString(6, JSON.writeValueAsString(client.responseTypes()));
        ps.setString(7, JSON.writeValueAsString(client.scopes()));
        ps.setString(8, client.tokenEndpointAuthMethod());
        nullable(ps, 9, client.registrationClientUri());
        nullable(ps, 10, encryptNullable(client.registrationAccessToken()));
        nullableLong(ps, 11, client.clientSecretExpiresAt());
        ps.setLong(12, client.updatedAt());
    }

    private void lockAuthorizationScope(Connection c, String userId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM clever_user WHERE id=? FOR UPDATE")) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new SQLException("OAuth authorization user does not exist");
            }
        }
    }

    private boolean ownsConsumedAuthorizationState(Connection c, String gatewayId, String userId, String stateHash)
            throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT used FROM clever_oauth_state WHERE state_hash=? AND gateway_id=? AND user_id=? FOR UPDATE")) {
            ps.setString(1, stateHash);
            ps.setString(2, gatewayId);
            ps.setString(3, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private void insertState(Connection c, GatewayOAuthState state) throws Exception {
        String sql =
                """
                INSERT INTO clever_oauth_state
                (state_hash,gateway_id,gateway_version,user_id,client_id,code_verifier_enc,redirect_uri,expected_issuer,
                 authorization_response_iss_required,expires_at,used,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, state.stateHash());
            ps.setString(2, state.gatewayId());
            ps.setLong(3, state.gatewayVersion());
            ps.setString(4, state.userId());
            ps.setString(5, state.clientId());
            ps.setString(6, secretCipher.encrypt(state.codeVerifier()));
            ps.setString(7, state.redirectUri());
            ps.setString(8, state.expectedIssuer());
            ps.setBoolean(9, state.authorizationResponseIssuerRequired());
            ps.setLong(10, state.expiresAt());
            ps.setBoolean(11, false);
            ps.setLong(12, state.createdAt());
            ps.executeUpdate();
        }
    }

    private int updateToken(Connection c, GatewayOAuthToken token) throws Exception {
        String sql =
                """
                UPDATE clever_oauth_token
                SET issuer=?,access_token_enc=?,refresh_token_enc=?,token_type=?,expires_at=?,scopes_json=?,
                    refresh_lease_id=NULL,refresh_lease_until=NULL,updated_at=?,endpoint_binding=?
                WHERE gateway_id=? AND user_id=?
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindMutableToken(ps, token);
            ps.setString(9, token.gatewayId());
            ps.setString(10, token.userId());
            return ps.executeUpdate();
        }
    }

    private void insertToken(Connection c, GatewayOAuthToken token) throws Exception {
        String sql =
                """
                INSERT INTO clever_oauth_token
                (gateway_id,user_id,issuer,access_token_enc,refresh_token_enc,token_type,expires_at,scopes_json,created_at,updated_at,endpoint_binding)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, token.gatewayId());
            ps.setString(2, token.userId());
            nullable(ps, 3, token.issuer());
            ps.setString(4, secretCipher.encrypt(token.accessToken()));
            nullable(ps, 5, encryptNullable(token.refreshToken()));
            ps.setString(6, token.tokenType());
            nullableLong(ps, 7, token.expiresAt());
            ps.setString(8, JSON.writeValueAsString(token.scopes()));
            ps.setLong(9, token.createdAt());
            ps.setLong(10, token.updatedAt());
            nullable(ps, 11, token.endpointBinding());
            ps.executeUpdate();
        }
    }

    private void bindMutableToken(PreparedStatement ps, GatewayOAuthToken token) throws Exception {
        nullable(ps, 1, token.issuer());
        ps.setString(2, secretCipher.encrypt(token.accessToken()));
        nullable(ps, 3, encryptNullable(token.refreshToken()));
        ps.setString(4, token.tokenType());
        nullableLong(ps, 5, token.expiresAt());
        ps.setString(6, JSON.writeValueAsString(token.scopes()));
        ps.setLong(7, token.updatedAt());
        nullable(ps, 8, token.endpointBinding());
    }

    private GatewayOAuthToken readToken(ResultSet rs) throws Exception {
        String accessEnvelope = rs.getString("access_token_enc");
        return new GatewayOAuthToken(
                rs.getString("gateway_id"),
                rs.getString("user_id"),
                rs.getString("issuer"),
                secretCipher.decrypt(accessEnvelope),
                decryptNullable(rs.getString("refresh_token_enc")),
                rs.getString("token_type"),
                nullableLong(rs, "expires_at"),
                scopes(rs.getString("scopes_json")),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getString("endpoint_binding"),
                tokenRevision(accessEnvelope));
    }

    private static String tokenRevision(String envelope) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(envelope.getBytes(StandardCharsets.UTF_8)));
    }

    private GatewayOAuthState readState(ResultSet rs) throws Exception {
        return new GatewayOAuthState(
                rs.getString("state_hash"),
                rs.getString("gateway_id"),
                rs.getLong("gateway_version"),
                rs.getString("user_id"),
                rs.getString("client_id"),
                secretCipher.decrypt(rs.getString("code_verifier_enc")),
                rs.getString("redirect_uri"),
                rs.getString("expected_issuer"),
                rs.getBoolean("authorization_response_iss_required"),
                rs.getLong("expires_at"),
                rs.getLong("created_at"));
    }

    private RegisteredOAuthClientMetadata readRegisteredClientMetadata(ResultSet rs) throws Exception {
        return new RegisteredOAuthClientMetadata(
                rs.getString("gateway_id"),
                rs.getString("issuer"),
                rs.getString("client_id"),
                rs.getBoolean("client_secret_set"),
                jsonStringList(rs.getString("redirect_uris_json"), "redirect_uris_json"),
                jsonStringList(rs.getString("grant_types_json"), "grant_types_json"),
                jsonStringList(rs.getString("response_types_json"), "response_types_json"),
                jsonStringList(rs.getString("scopes_json"), "scopes_json"),
                rs.getString("token_endpoint_auth_method"),
                rs.getString("registration_client_uri"),
                rs.getBoolean("registration_access_token_set"),
                nullableLong(rs, "client_secret_expires_at"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"));
    }

    private RegisteredOAuthClient readRegisteredClient(ResultSet rs) throws Exception {
        return new RegisteredOAuthClient(
                rs.getString("gateway_id"),
                rs.getString("issuer"),
                rs.getString("client_id"),
                decryptNullable(rs.getString("client_secret_enc")),
                jsonStringList(rs.getString("redirect_uris_json"), "redirect_uris_json"),
                jsonStringList(rs.getString("grant_types_json"), "grant_types_json"),
                jsonStringList(rs.getString("response_types_json"), "response_types_json"),
                jsonStringList(rs.getString("scopes_json"), "scopes_json"),
                rs.getString("token_endpoint_auth_method"),
                rs.getString("registration_client_uri"),
                decryptNullable(rs.getString("registration_access_token_enc")),
                nullableLong(rs, "client_secret_expires_at"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"));
    }

    private List<String> jsonStringList(String raw, String column) throws Exception {
        if (raw == null || raw.isBlank()) return List.of();
        JsonNode node = JSON.readTree(raw);
        if (node == null || !node.isArray()) throw new SQLException("Invalid clever OAuth " + column);
        List<String> result = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) throw new SQLException("Invalid clever OAuth " + column + " item");
            result.add(item.asText());
        }
        return List.copyOf(result);
    }

    private static String issuerHash(String issuer) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(issuer.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayOAuthStore.java:1219", e);
            throw new IllegalStateException(e);
        }
    }

    private List<String> scopes(String raw) throws Exception {
        return jsonStringList(raw, "scopes_json");
    }

    private String encryptNullable(String value) {
        return value == null || value.isBlank() ? null : secretCipher.encrypt(value);
    }

    private String decryptNullable(String value) {
        return value == null || value.isBlank() ? null : secretCipher.decrypt(value);
    }

    private void requireAvailable() {
        if (!available())
            throw new IllegalStateException(
                    "CLEVER_ENCRYPTION_KEY is required for durable OAuth state, tokens, DCR credentials and token-exchange cache");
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
}
