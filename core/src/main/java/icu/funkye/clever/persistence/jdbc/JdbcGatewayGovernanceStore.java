package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.governance.GatewayGovernanceStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Portable JDBC governance store. Circuit transitions are serialized per Gateway row. */
public final class JdbcGatewayGovernanceStore implements GatewayGovernanceStore {
    private static final String HEADER_NAME = "[!#$%&'*+.^_`|~0-9A-Za-z-]+";
    private final DataSource dataSource;

    public JdbcGatewayGovernanceStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    @Override
    public Optional<CircuitBreakerPolicy> circuitBreakerPolicy(String gatewayId) throws Exception {
        validateGatewayId(gatewayId);
        try (Connection connection = dataSource.getConnection()) {
            return Optional.ofNullable(readCircuitPolicy(connection, gatewayId));
        }
    }

    @Override
    public CircuitBreakerPolicy saveCircuitBreakerPolicy(CircuitBreakerPolicy requested, Long expectedVersion)
            throws Exception {
        CircuitBreakerPolicy policy = normalize(requested);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                CircuitBreakerPolicy existing = readCircuitPolicyForUpdate(connection, policy.gatewayId());
                long now = System.currentTimeMillis();
                CircuitBreakerPolicy saved;
                if (existing == null) {
                    if (expectedVersion != null && expectedVersion != 0L) {
                        throw conflict("circuit-breaker policy does not exist at version " + expectedVersion);
                    }
                    saved = new CircuitBreakerPolicy(
                            policy.gatewayId(),
                            policy.enabled(),
                            policy.failureThreshold(),
                            policy.successThreshold(),
                            policy.openSeconds(),
                            policy.halfOpenMaxProbes(),
                            1L,
                            now);
                    insertCircuitPolicy(connection, saved);
                } else {
                    requireVersion("circuit-breaker", existing.version(), expectedVersion);
                    saved = new CircuitBreakerPolicy(
                            policy.gatewayId(),
                            policy.enabled(),
                            policy.failureThreshold(),
                            policy.successThreshold(),
                            policy.openSeconds(),
                            policy.halfOpenMaxProbes(),
                            existing.version() + 1L,
                            now);
                    if (updateCircuitPolicy(connection, saved, existing.version()) != 1) {
                        throw conflict("circuit-breaker policy was modified concurrently");
                    }
                }
                connection.commit();
                return saved;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:82", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean deleteCircuitBreakerPolicy(String gatewayId, Long expectedVersion) throws Exception {
        validateGatewayId(gatewayId);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                CircuitBreakerPolicy existing = readCircuitPolicyForUpdate(connection, gatewayId);
                if (existing == null) {
                    connection.commit();
                    return false;
                }
                requireVersion("circuit-breaker", existing.version(), expectedVersion);
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM clever_gateway_circuit_breaker WHERE gateway_id=? AND version=?")) {
                    statement.setString(1, gatewayId);
                    statement.setLong(2, existing.version());
                    if (statement.executeUpdate() != 1)
                        throw conflict("circuit-breaker policy was modified concurrently");
                }
                try (PreparedStatement statement =
                        connection.prepareStatement("DELETE FROM clever_gateway_circuit_state WHERE gateway_id=?")) {
                    statement.setString(1, gatewayId);
                    statement.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:120", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public Optional<HeaderPolicy> headerPolicy(String gatewayId) throws Exception {
        validateGatewayId(gatewayId);
        try (Connection connection = dataSource.getConnection()) {
            return Optional.ofNullable(readHeaderPolicy(connection, gatewayId));
        }
    }

    @Override
    public HeaderPolicy saveHeaderPolicy(HeaderPolicy requested, Long expectedVersion) throws Exception {
        HeaderPolicy policy = normalize(requested);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                HeaderPolicy existing = readHeaderPolicyForUpdate(connection, policy.gatewayId());
                long now = System.currentTimeMillis();
                HeaderPolicy saved;
                if (existing == null) {
                    if (expectedVersion != null && expectedVersion != 0L) {
                        throw conflict("header policy does not exist at version " + expectedVersion);
                    }
                    saved = new HeaderPolicy(
                            policy.gatewayId(), policy.passthroughHeaders(), policy.removeHeaders(), 1L, now);
                    insertHeaderPolicy(connection, saved);
                } else {
                    requireVersion("header", existing.version(), expectedVersion);
                    saved = new HeaderPolicy(
                            policy.gatewayId(),
                            policy.passthroughHeaders(),
                            policy.removeHeaders(),
                            existing.version() + 1L,
                            now);
                    if (updateHeaderPolicy(connection, saved, existing.version()) != 1) {
                        throw conflict("header policy was modified concurrently");
                    }
                }
                connection.commit();
                return saved;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:170", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public boolean deleteHeaderPolicy(String gatewayId, Long expectedVersion) throws Exception {
        validateGatewayId(gatewayId);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                HeaderPolicy existing = readHeaderPolicyForUpdate(connection, gatewayId);
                if (existing == null) {
                    connection.commit();
                    return false;
                }
                requireVersion("header", existing.version(), expectedVersion);
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM clever_gateway_header_policy WHERE gateway_id=? AND version=?")) {
                    statement.setString(1, gatewayId);
                    statement.setLong(2, existing.version());
                    if (statement.executeUpdate() != 1) throw conflict("header policy was modified concurrently");
                }
                connection.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:202", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public CircuitPermit acquireCircuitPermit(String gatewayId, long now) throws Exception {
        validateGatewayId(gatewayId);
        if (now <= 0) throw new IllegalArgumentException("circuit time must be positive");
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                CircuitBreakerPolicy policy = readCircuitPolicy(connection, gatewayId);
                if (policy == null || !policy.enabled()) {
                    connection.commit();
                    return CircuitPermit.closed();
                }
                State state = ensureLockedState(connection, gatewayId, now);
                CircuitPermit permit;
                if (state.state == CircuitState.CLOSED) {
                    permit = CircuitPermit.closed();
                } else if (state.state == CircuitState.OPEN) {
                    if (now < state.openUntil) {
                        permit = new CircuitPermit(false, CircuitState.OPEN, state.openUntil);
                    } else {
                        State halfOpen = new State(gatewayId, CircuitState.HALF_OPEN, 0, 0, 1, 0L, now);
                        writeState(connection, halfOpen);
                        permit = new CircuitPermit(true, CircuitState.HALF_OPEN, 0L);
                    }
                } else if (state.halfOpenProbes >= policy.halfOpenMaxProbes()) {
                    permit = new CircuitPermit(false, CircuitState.HALF_OPEN, 0L);
                } else {
                    State next = new State(
                            gatewayId,
                            CircuitState.HALF_OPEN,
                            state.failures,
                            state.halfOpenSuccesses,
                            state.halfOpenProbes + 1,
                            0L,
                            now);
                    writeState(connection, next);
                    permit = new CircuitPermit(true, CircuitState.HALF_OPEN, 0L);
                }
                connection.commit();
                return permit;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:254", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public void recordCircuitResult(String gatewayId, long now, boolean success) throws Exception {
        validateGatewayId(gatewayId);
        if (now <= 0) throw new IllegalArgumentException("circuit time must be positive");
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                CircuitBreakerPolicy policy = readCircuitPolicy(connection, gatewayId);
                if (policy == null || !policy.enabled()) {
                    connection.commit();
                    return;
                }
                State state = ensureLockedState(connection, gatewayId, now);
                State next = transition(policy, state, now, success);
                writeState(connection, next);
                connection.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:282", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public CircuitSnapshot circuitSnapshot(String gatewayId) throws Exception {
        validateGatewayId(gatewayId);
        try (Connection connection = dataSource.getConnection()) {
            State state = readState(connection, gatewayId, false);
            if (state == null) return new CircuitSnapshot(gatewayId, CircuitState.CLOSED, 0, 0, 0, 0L, 0L);
            return snapshot(state);
        }
    }

    @Override
    public void resetCircuit(String gatewayId, long now) throws Exception {
        validateGatewayId(gatewayId);
        if (now <= 0) throw new IllegalArgumentException("circuit time must be positive");
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                State state = ensureLockedState(connection, gatewayId, now);
                writeState(connection, new State(gatewayId, CircuitState.CLOSED, 0, 0, 0, 0L, now));
                connection.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:314", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static State transition(CircuitBreakerPolicy policy, State state, long now, boolean success) {
        if (success) {
            if (state.state == CircuitState.HALF_OPEN) {
                int successes = state.halfOpenSuccesses + 1;
                if (successes >= policy.successThreshold()) {
                    return new State(state.gatewayId, CircuitState.CLOSED, 0, 0, 0, 0L, now);
                }
                return new State(state.gatewayId, CircuitState.HALF_OPEN, 0, successes, state.halfOpenProbes, 0L, now);
            }
            if (state.state == CircuitState.CLOSED) {
                return new State(state.gatewayId, CircuitState.CLOSED, 0, 0, 0, 0L, now);
            }
            return state;
        }

        long openUntil = now + policy.openSeconds() * 1000L;
        if (state.state == CircuitState.HALF_OPEN) {
            return new State(state.gatewayId, CircuitState.OPEN, 0, 0, 0, openUntil, now);
        }
        if (state.state == CircuitState.OPEN) {
            return new State(
                    state.gatewayId,
                    CircuitState.OPEN,
                    state.failures,
                    0,
                    0,
                    Math.max(state.openUntil, openUntil),
                    now);
        }
        int failures = state.failures + 1;
        if (failures >= policy.failureThreshold()) {
            return new State(state.gatewayId, CircuitState.OPEN, failures, 0, 0, openUntil, now);
        }
        return new State(state.gatewayId, CircuitState.CLOSED, failures, 0, 0, 0L, now);
    }

    private static CircuitBreakerPolicy normalize(CircuitBreakerPolicy policy) {
        return new CircuitBreakerPolicy(
                policy.gatewayId(),
                policy.enabled(),
                policy.failureThreshold(),
                policy.successThreshold(),
                policy.openSeconds(),
                policy.halfOpenMaxProbes(),
                policy.version(),
                policy.updatedAt());
    }

    private static HeaderPolicy normalize(HeaderPolicy policy) {
        return new HeaderPolicy(
                policy.gatewayId(),
                normalizeHeaders(policy.passthroughHeaders()),
                normalizeHeaders(policy.removeHeaders()),
                policy.version(),
                policy.updatedAt());
    }

    private static Set<String> normalizeHeaders(Set<String> values) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (values == null) return Set.of();
        for (String value : values) {
            if (value == null || value.isBlank()) continue;
            String header = value.trim().toLowerCase(Locale.ROOT);
            if (header.length() > 128 || !header.matches(HEADER_NAME)) {
                throw new IllegalArgumentException("invalid HTTP header name: " + value);
            }
            out.add(header);
        }
        if (out.size() > 128) throw new IllegalArgumentException("a header policy may contain at most 128 names");
        return Set.copyOf(out);
    }

    private static CircuitBreakerPolicy readCircuitPolicy(Connection connection, String gatewayId) throws SQLException {
        return readCircuitPolicy(connection, gatewayId, false);
    }

    private static CircuitBreakerPolicy readCircuitPolicyForUpdate(Connection connection, String gatewayId)
            throws SQLException {
        return readCircuitPolicy(connection, gatewayId, true);
    }

    private static CircuitBreakerPolicy readCircuitPolicy(Connection connection, String gatewayId, boolean lock)
            throws SQLException {
        String sql =
                "SELECT enabled,failure_threshold,success_threshold,open_seconds,half_open_max_probes,version,updated_at "
                        + "FROM clever_gateway_circuit_breaker WHERE gateway_id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, gatewayId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                return new CircuitBreakerPolicy(
                        gatewayId,
                        rows.getBoolean(1),
                        rows.getInt(2),
                        rows.getInt(3),
                        rows.getInt(4),
                        rows.getInt(5),
                        rows.getLong(6),
                        rows.getLong(7));
            }
        }
    }

    private static void insertCircuitPolicy(Connection connection, CircuitBreakerPolicy policy) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO clever_gateway_circuit_breaker
                  (gateway_id,enabled,failure_threshold,success_threshold,open_seconds,half_open_max_probes,version,updated_at)
                VALUES (?,?,?,?,?,?,?,?)
                """)) {
            bindCircuitPolicy(statement, policy, false);
            statement.executeUpdate();
        }
    }

    private static int updateCircuitPolicy(Connection connection, CircuitBreakerPolicy policy, long expectedVersion)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE clever_gateway_circuit_breaker SET
                  enabled=?,failure_threshold=?,success_threshold=?,open_seconds=?,half_open_max_probes=?,version=?,updated_at=?
                WHERE gateway_id=? AND version=?
                """)) {
            statement.setBoolean(1, policy.enabled());
            statement.setInt(2, policy.failureThreshold());
            statement.setInt(3, policy.successThreshold());
            statement.setInt(4, policy.openSeconds());
            statement.setInt(5, policy.halfOpenMaxProbes());
            statement.setLong(6, policy.version());
            statement.setLong(7, policy.updatedAt());
            statement.setString(8, policy.gatewayId());
            statement.setLong(9, expectedVersion);
            return statement.executeUpdate();
        }
    }

    private static void bindCircuitPolicy(PreparedStatement statement, CircuitBreakerPolicy policy, boolean ignored)
            throws SQLException {
        statement.setString(1, policy.gatewayId());
        statement.setBoolean(2, policy.enabled());
        statement.setInt(3, policy.failureThreshold());
        statement.setInt(4, policy.successThreshold());
        statement.setInt(5, policy.openSeconds());
        statement.setInt(6, policy.halfOpenMaxProbes());
        statement.setLong(7, policy.version());
        statement.setLong(8, policy.updatedAt());
    }

    private static HeaderPolicy readHeaderPolicy(Connection connection, String gatewayId) throws SQLException {
        return readHeaderPolicy(connection, gatewayId, false);
    }

    private static HeaderPolicy readHeaderPolicyForUpdate(Connection connection, String gatewayId) throws SQLException {
        return readHeaderPolicy(connection, gatewayId, true);
    }

    private static HeaderPolicy readHeaderPolicy(Connection connection, String gatewayId, boolean lock)
            throws SQLException {
        String sql = "SELECT passthrough_headers,remove_headers,version,updated_at FROM clever_gateway_header_policy "
                + "WHERE gateway_id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, gatewayId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                return new HeaderPolicy(
                        gatewayId,
                        decodeHeaders(rows.getString(1)),
                        decodeHeaders(rows.getString(2)),
                        rows.getLong(3),
                        rows.getLong(4));
            }
        }
    }

    private static void insertHeaderPolicy(Connection connection, HeaderPolicy policy) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO clever_gateway_header_policy
                  (gateway_id,passthrough_headers,remove_headers,version,updated_at)
                VALUES (?,?,?,?,?)
                """)) {
            statement.setString(1, policy.gatewayId());
            statement.setString(2, encodeHeaders(policy.passthroughHeaders()));
            statement.setString(3, encodeHeaders(policy.removeHeaders()));
            statement.setLong(4, policy.version());
            statement.setLong(5, policy.updatedAt());
            statement.executeUpdate();
        }
    }

    private static int updateHeaderPolicy(Connection connection, HeaderPolicy policy, long expectedVersion)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE clever_gateway_header_policy SET passthrough_headers=?,remove_headers=?,version=?,updated_at=?
                 WHERE gateway_id=? AND version=?
                """)) {
            statement.setString(1, encodeHeaders(policy.passthroughHeaders()));
            statement.setString(2, encodeHeaders(policy.removeHeaders()));
            statement.setLong(3, policy.version());
            statement.setLong(4, policy.updatedAt());
            statement.setString(5, policy.gatewayId());
            statement.setLong(6, expectedVersion);
            return statement.executeUpdate();
        }
    }

    private static State ensureLockedState(Connection connection, String gatewayId, long now) throws SQLException {
        State state = readState(connection, gatewayId, true);
        if (state != null) return state;
        Savepoint savepoint = connection.setSavepoint();
        try {
            State created = new State(gatewayId, CircuitState.CLOSED, 0, 0, 0, 0L, now);
            insertState(connection, created);
            return created;
        } catch (SQLException race) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGatewayGovernanceStore.java:540", race);
            connection.rollback(savepoint);
            state = readState(connection, gatewayId, true);
            if (state != null) return state;
            throw race;
        }
    }

    private static State readState(Connection connection, String gatewayId, boolean lock) throws SQLException {
        String sql = "SELECT state,consecutive_failures,half_open_successes,half_open_probes,open_until,updated_at "
                + "FROM clever_gateway_circuit_state WHERE gateway_id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, gatewayId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                return new State(
                        gatewayId,
                        CircuitState.valueOf(rows.getString(1)),
                        rows.getInt(2),
                        rows.getInt(3),
                        rows.getInt(4),
                        rows.getLong(5),
                        rows.getLong(6));
            }
        }
    }

    private static void insertState(Connection connection, State state) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO clever_gateway_circuit_state
                  (gateway_id,state,consecutive_failures,half_open_successes,half_open_probes,open_until,updated_at)
                VALUES (?,?,?,?,?,?,?)
                """)) {
            bindState(statement, state);
            statement.executeUpdate();
        }
    }

    private static void writeState(Connection connection, State state) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE clever_gateway_circuit_state SET state=?,consecutive_failures=?,half_open_successes=?,
                  half_open_probes=?,open_until=?,updated_at=? WHERE gateway_id=?
                """)) {
            statement.setString(1, state.state.name());
            statement.setInt(2, state.failures);
            statement.setInt(3, state.halfOpenSuccesses);
            statement.setInt(4, state.halfOpenProbes);
            statement.setLong(5, state.openUntil);
            statement.setLong(6, state.updatedAt);
            statement.setString(7, state.gatewayId);
            if (statement.executeUpdate() != 1) throw new SQLException("circuit state disappeared during transaction");
        }
    }

    private static void bindState(PreparedStatement statement, State state) throws SQLException {
        statement.setString(1, state.gatewayId);
        statement.setString(2, state.state.name());
        statement.setInt(3, state.failures);
        statement.setInt(4, state.halfOpenSuccesses);
        statement.setInt(5, state.halfOpenProbes);
        statement.setLong(6, state.openUntil);
        statement.setLong(7, state.updatedAt);
    }

    private static CircuitSnapshot snapshot(State state) {
        return new CircuitSnapshot(
                state.gatewayId,
                state.state,
                state.failures,
                state.halfOpenSuccesses,
                state.halfOpenProbes,
                state.openUntil,
                state.updatedAt);
    }

    private static String encodeHeaders(Set<String> headers) {
        List<String> sorted = new ArrayList<>(headers);
        sorted.sort(String::compareTo);
        return String.join("\n", sorted);
    }

    private static Set<String> decodeHeaders(String encoded) {
        if (encoded == null || encoded.isBlank()) return Set.of();
        return normalizeHeaders(Set.of(encoded.split("\\n")));
    }

    private static void validateGatewayId(String gatewayId) {
        if (gatewayId == null || gatewayId.isBlank() || gatewayId.length() > 128) {
            throw new IllegalArgumentException("gateway id is required");
        }
    }

    private static void requireVersion(String type, long actual, Long expected) {
        if (expected == null) throw conflict(type + " policy version is required for update/delete");
        if (expected != actual)
            throw conflict(type + " policy version conflict: expected " + expected + ", current " + actual);
    }

    private static ConcurrentModificationException conflict(String message) {
        return new ConcurrentModificationException(message);
    }

    private record State(
            String gatewayId,
            CircuitState state,
            int failures,
            int halfOpenSuccesses,
            int halfOpenProbes,
            long openUntil,
            long updatedAt) {}
}
