package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmHealthStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

/** The model row serializes observations. Recovery admission only updates the matching state row. */
final class JdbcLlmHealthStore implements LlmHealthStore {
    private final DataSource db;
    private final JdbcLlmBackgroundHealth background;

    JdbcLlmHealthStore(DataSource db) {
        this.db = db;
        this.background = new JdbcLlmBackgroundHealth(db);
    }

    @Override
    public Permit acquire(Target target, long leaseMillis) throws SQLException {
        try (var c = db.getConnection()) {
            if (JdbcLlmBackgroundHealth.blocked(c, target)) return null;
            var reading = read(c, target, false);
            if (reading == null || !reading.state().matches(target)) return new Permit(target, 0, null);
            var state = reading.state();
            var phase = state.phase(reading.now());
            if (phase.blocked()) return null;
            if (phase == Phase.HEALTHY) return new Permit(target, state.generation(), null);
            String recoveryId = UUID.randomUUID().toString();
            try (var update = c.prepareStatement(
                    """
                    UPDATE clever_llm_target_health SET recovery_id=?,recovery_until=?
                    WHERE model_id=? AND provider_id=? AND model_version=? AND provider_version=?
                      AND generation=? AND cooldown_until=? AND recovery_until<=?
                    """)) {
                update.setString(1, recoveryId);
                update.setLong(2, reading.now() + leaseMillis);
                update.setString(3, target.modelId());
                update.setString(4, target.providerId());
                update.setLong(5, target.modelVersion());
                update.setLong(6, target.providerVersion());
                update.setLong(7, state.generation());
                update.setLong(8, state.cooldownUntil());
                update.setLong(9, reading.now());
                return update.executeUpdate() == 1 ? new Permit(target, state.generation(), recoveryId) : null;
            }
        }
    }

    @Override
    public void observe(Permit permit, Outcome outcome) throws SQLException {
        observe(permit, outcome, 0);
    }

    @Override
    public void observe(Permit permit, Outcome outcome, long retryAfterMs) throws SQLException {
        if (outcome == Outcome.NEUTRAL && permit.recoveryId() == null) return;
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                update(c, permit, outcome, retryAfterMs);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    @Override
    public BackgroundPermit claimBackground(Target target) throws SQLException {
        return background.claim(target);
    }

    @Override
    public boolean backgroundLeaseCurrent(BackgroundPermit permit) throws SQLException {
        return background.canDispatch(permit);
    }

    @Override
    public void observeBackground(BackgroundPermit permit, BackgroundOutcome outcome, Integer status)
            throws SQLException {
        background.finish(permit, outcome, status);
    }

    private static void update(Connection c, Permit permit, Outcome outcome, long retryAfterMs) throws SQLException {
        var target = permit.target();
        // Never let an old observation replace state for a changed endpoint, secret or model.
        if (!current(c, target)) return;
        var reading = read(c, target, true);
        var stored = reading == null ? null : reading.state();
        var state = stored != null && stored.matches(target) ? stored : State.empty(target, 0);
        if (state.generation() != permit.generation() || !Objects.equals(state.recoveryId(), permit.recoveryId()))
            return;
        if (permit.recoveryId() == null && state.cooldownUntil() != 0) return;
        long now = reading == null ? databaseTime(c) : reading.now();
        if (permit.recoveryId() != null && state.recoveryUntil() <= now) return;
        var next = state.record(target, outcome, now, retryAfterMs);
        if (state.equals(next)) return;
        try (var prune =
                c.prepareStatement("DELETE FROM clever_llm_target_health WHERE model_id=? AND model_version<>?")) {
            prune.setString(1, target.modelId());
            prune.setLong(2, target.modelVersion());
            prune.executeUpdate();
        }
        save(c, target, next, stored != null && stored.modelVersion() == target.modelVersion());
    }

    private static boolean current(Connection c, Target target) throws SQLException {
        try (var model =
                c.prepareStatement("SELECT version FROM clever_llm_model WHERE id=? AND enabled=TRUE FOR UPDATE")) {
            model.setString(1, target.modelId());
            try (var rows = model.executeQuery()) {
                if (!rows.next() || rows.getLong(1) != target.modelVersion()) return false;
            }
        }
        try (var provider = c.prepareStatement(
                "SELECT version FROM clever_llm_provider WHERE id=? AND enabled=TRUE AND secret_enc IS NOT NULL")) {
            provider.setString(1, target.providerId());
            try (var rows = provider.executeQuery()) {
                return rows.next() && rows.getLong(1) == target.providerVersion();
            }
        }
    }

    private static Reading read(Connection c, Target target, boolean lock) throws SQLException {
        String sql =
                """
                SELECT model_version,provider_version,generation,failures,cooldown_until,recovery_id,recovery_until,
                       CURRENT_TIMESTAMP(3) FROM clever_llm_target_health WHERE model_id=? AND provider_id=?
                """;
        try (var select = c.prepareStatement(lock ? sql + " FOR UPDATE" : sql)) {
            bindTarget(select, 1, target);
            try (var rows = select.executeQuery()) {
                if (!rows.next()) return null;
                return new Reading(
                        new State(
                                rows.getLong(1),
                                rows.getLong(2),
                                rows.getLong(3),
                                rows.getInt(4),
                                rows.getLong(5),
                                rows.getString(6),
                                rows.getLong(7)),
                        rows.getTimestamp(8).getTime());
            }
        }
    }

    static long databaseTime(Connection c) throws SQLException {
        try (var statement = c.createStatement();
                var rows = statement.executeQuery("SELECT CURRENT_TIMESTAMP(3)")) {
            if (!rows.next()) throw new SQLException("Missing database time");
            return rows.getTimestamp(1).getTime();
        }
    }

    private static void save(Connection c, Target target, State state, boolean exists) throws SQLException {
        String sql = exists
                ? """
                UPDATE clever_llm_target_health
                SET model_version=?,provider_version=?,generation=?,failures=?,cooldown_until=?,recovery_id=?,recovery_until=?
                WHERE model_id=? AND provider_id=?
                """
                : """
                INSERT INTO clever_llm_target_health
                  (model_version,provider_version,generation,failures,cooldown_until,recovery_id,recovery_until,model_id,provider_id)
                VALUES (?,?,?,?,?,?,?,?,?)
                """;
        try (var statement = c.prepareStatement(sql)) {
            statement.setLong(1, state.modelVersion());
            statement.setLong(2, state.providerVersion());
            statement.setLong(3, state.generation());
            statement.setInt(4, state.failures());
            statement.setLong(5, state.cooldownUntil());
            statement.setString(6, state.recoveryId());
            statement.setLong(7, state.recoveryUntil());
            bindTarget(statement, 8, target);
            statement.executeUpdate();
        }
    }

    private static void bindTarget(PreparedStatement statement, int start, Target target) throws SQLException {
        statement.setString(start, target.modelId());
        statement.setString(start + 1, target.providerId());
    }

    private record Reading(State state, long now) {}

    private record State(
            long modelVersion,
            long providerVersion,
            long generation,
            int failures,
            long cooldownUntil,
            String recoveryId,
            long recoveryUntil) {
        static State empty(Target target, long generation) {
            return new State(target.modelVersion(), target.providerVersion(), generation, 0, 0, null, 0);
        }

        boolean matches(Target target) {
            return modelVersion == target.modelVersion() && providerVersion == target.providerVersion();
        }

        Phase phase(long now) {
            return Phase.from(now, cooldownUntil, recoveryUntil);
        }

        State record(Target target, Outcome outcome, long now, long retryAfterMs) {
            return switch (outcome) {
                case SUCCESS -> empty(target, generation);
                case NEUTRAL -> new State(modelVersion, providerVersion, generation, failures, cooldownUntil, null, 0);
                case FAILURE -> {
                    if (recoveryId != null || failures + 1 >= target.policy().failureThreshold())
                        yield new State(
                                modelVersion,
                                providerVersion,
                                generation + 1,
                                0,
                                now + target.policy().cooldownMillis(retryAfterMs),
                                null,
                                0);
                    yield new State(modelVersion, providerVersion, generation, failures + 1, 0, null, 0);
                }
            };
        }
    }
}
