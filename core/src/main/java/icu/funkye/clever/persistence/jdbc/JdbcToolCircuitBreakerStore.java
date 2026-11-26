package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.governance.ToolCircuitBreakerStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/** JDBC rolling event window plus a row-locked distributed breaker state machine. */
public final class JdbcToolCircuitBreakerStore implements ToolCircuitBreakerStore {
    private final DataSource dataSource;

    public JdbcToolCircuitBreakerStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource);
    }

    @Override
    public Permit acquire(String rawScope, Policy policy, long now) throws Exception {
        String scope = scope(rawScope);
        java.util.Objects.requireNonNull(policy, "policy");
        for (; ; ) {
            try (Connection connection = dataSource.getConnection()) {
                boolean old = connection.getAutoCommit();
                connection.setAutoCommit(false);
                try {
                    Row row = lock(connection, scope);
                    if (row == null) {
                        connection.rollback();
                        connection.setAutoCommit(old);
                        ensureState(scope, now);
                        continue;
                    }
                    long cooldown = policy.cooldownSeconds() * 1000L;
                    if (row.state == State.OPEN) {
                        if (now < row.openUntil) {
                            connection.commit();
                            connection.setAutoCommit(old);
                            return new Permit(false, State.OPEN, row.openUntil);
                        }
                        row = new Row(State.HALF_OPEN, row.consecutiveFailures, 0L, now, now);
                        save(connection, scope, row);
                        connection.commit();
                        connection.setAutoCommit(old);
                        return new Permit(true, State.HALF_OPEN, 0L);
                    }
                    if (row.state == State.HALF_OPEN) {
                        if (row.probeStartedAt > 0 && now - row.probeStartedAt <= cooldown) {
                            connection.commit();
                            connection.setAutoCommit(old);
                            return new Permit(false, State.HALF_OPEN, now + 1000L);
                        }
                        Row reopened = new Row(State.OPEN, row.consecutiveFailures, now + cooldown, 0L, now);
                        save(connection, scope, reopened);
                        connection.commit();
                        connection.setAutoCommit(old);
                        return new Permit(false, State.OPEN, reopened.openUntil);
                    }
                    connection.commit();
                    connection.setAutoCommit(old);
                    return new Permit(true, State.CLOSED, 0L);
                } catch (Exception failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcToolCircuitBreakerStore.java:64",
                            failure);
                    connection.rollback();
                    connection.setAutoCommit(old);
                    throw failure;
                }
            }
        }
    }

    @Override
    public Snapshot record(String rawScope, Policy policy, long now, boolean success) throws Exception {
        String scope = scope(rawScope);
        java.util.Objects.requireNonNull(policy, "policy");
        for (; ; ) {
            try (Connection connection = dataSource.getConnection()) {
                boolean old = connection.getAutoCommit();
                connection.setAutoCommit(false);
                try {
                    Row row = lock(connection, scope);
                    if (row == null) {
                        connection.rollback();
                        connection.setAutoCommit(old);
                        ensureState(scope, now);
                        continue;
                    }
                    long cutoff = now - policy.windowSeconds() * 1000L;
                    try (PreparedStatement delete = connection.prepareStatement(
                            "DELETE FROM clever_tool_circuit_event WHERE scope_key=? AND event_at<?")) {
                        delete.setString(1, scope);
                        delete.setLong(2, cutoff);
                        delete.executeUpdate();
                    }
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO clever_tool_circuit_event(event_id,scope_key,event_at,success) VALUES (?,?,?,?)")) {
                        insert.setString(1, UUID.randomUUID().toString());
                        insert.setString(2, scope);
                        insert.setLong(3, now);
                        insert.setBoolean(4, success);
                        insert.executeUpdate();
                    }
                    Counts counts = counts(connection, scope);
                    int consecutive = success ? 0 : Math.min(Integer.MAX_VALUE, row.consecutiveFailures + 1);
                    State state = row.state;
                    long openUntil = row.openUntil;
                    long probe = row.probeStartedAt;
                    long cooldown = policy.cooldownSeconds() * 1000L;
                    if (state == State.HALF_OPEN) {
                        if (success) {
                            state = State.CLOSED;
                            consecutive = 0;
                            openUntil = 0;
                            probe = 0;
                        } else {
                            state = State.OPEN;
                            openUntil = now + cooldown;
                            probe = 0;
                        }
                    } else if (state == State.CLOSED) {
                        double rate = counts.calls == 0 ? 0.0 : (double) counts.failures / counts.calls;
                        if ((!success && consecutive >= policy.consecutiveFailureThreshold())
                                || (counts.calls >= policy.minCalls() && rate >= policy.errorRateThreshold())) {
                            state = State.OPEN;
                            openUntil = now + cooldown;
                            probe = 0;
                        }
                    }
                    Row updated = new Row(state, consecutive, openUntil, probe, now);
                    save(connection, scope, updated);
                    Snapshot result = new Snapshot(state, counts.calls, counts.failures, consecutive, openUntil, probe);
                    connection.commit();
                    connection.setAutoCommit(old);
                    return result;
                } catch (Exception failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcToolCircuitBreakerStore.java:139",
                            failure);
                    connection.rollback();
                    connection.setAutoCommit(old);
                    throw failure;
                }
            }
        }
    }

    @Override
    public Snapshot snapshot(String rawScope, Policy policy, long now) throws Exception {
        String scope = scope(rawScope);
        java.util.Objects.requireNonNull(policy, "policy");
        try (Connection connection = dataSource.getConnection()) {
            Row row = read(connection, scope);
            if (row == null) return new Snapshot(State.CLOSED, 0, 0, 0, 0, 0);
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM clever_tool_circuit_event WHERE scope_key=? AND event_at<?")) {
                delete.setString(1, scope);
                delete.setLong(2, now - policy.windowSeconds() * 1000L);
                delete.executeUpdate();
            }
            Counts counts = counts(connection, scope);
            return new Snapshot(
                    row.state,
                    counts.calls,
                    counts.failures,
                    row.consecutiveFailures,
                    row.openUntil,
                    row.probeStartedAt);
        }
    }

    private void ensureState(String scope, long now) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO clever_tool_circuit_state(scope_key,state,consecutive_failures,open_until,probe_started_at,updated_at) VALUES (?,?,?,?,?,?)")) {
            insert.setString(1, scope);
            insert.setString(2, State.CLOSED.name());
            insert.setInt(3, 0);
            insert.setLong(4, 0);
            insert.setLong(5, 0);
            insert.setLong(6, now);
            try {
                insert.executeUpdate();
            } catch (SQLException race) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcToolCircuitBreakerStore.java:187",
                        race);
                if (read(connection, scope) == null) throw race;
            }
        }
    }

    private static Row lock(Connection c, String scope) throws SQLException {
        return select(c, scope, true);
    }

    private static Row read(Connection c, String scope) throws SQLException {
        return select(c, scope, false);
    }

    private static Row select(Connection c, String scope, boolean lock) throws SQLException {
        String sql =
                "SELECT state,consecutive_failures,open_until,probe_started_at,updated_at FROM clever_tool_circuit_state WHERE scope_key=?"
                        + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, scope);
            try (ResultSet r = s.executeQuery()) {
                return r.next()
                        ? new Row(State.valueOf(r.getString(1)), r.getInt(2), r.getLong(3), r.getLong(4), r.getLong(5))
                        : null;
            }
        }
    }

    private static void save(Connection c, String scope, Row row) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE clever_tool_circuit_state SET state=?,consecutive_failures=?,open_until=?,probe_started_at=?,updated_at=? WHERE scope_key=?")) {
            s.setString(1, row.state.name());
            s.setInt(2, row.consecutiveFailures);
            s.setLong(3, row.openUntil);
            s.setLong(4, row.probeStartedAt);
            s.setLong(5, row.updatedAt);
            s.setString(6, scope);
            if (s.executeUpdate() != 1) throw new SQLException("tool circuit state disappeared");
        }
    }

    private static Counts counts(Connection c, String scope) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT COUNT(*),SUM(CASE WHEN success=FALSE THEN 1 ELSE 0 END) FROM clever_tool_circuit_event WHERE scope_key=?")) {
            s.setString(1, scope);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return new Counts(r.getInt(1), r.getInt(2));
            }
        }
    }

    private static String scope(String value) {
        if (value == null || value.isBlank() || value.length() > 64)
            throw new IllegalArgumentException("scope key is invalid");
        return value.trim();
    }

    private record Row(State state, int consecutiveFailures, long openUntil, long probeStartedAt, long updatedAt) {}

    private record Counts(int calls, int failures) {}
}
