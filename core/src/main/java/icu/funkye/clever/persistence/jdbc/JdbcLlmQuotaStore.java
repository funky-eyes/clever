package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.NoSuchElementException;

public final class JdbcLlmQuotaStore implements LlmQuotaStore {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String MATCH = " WHERE team_id=? AND scope_kind=? AND target_id=?";
    private static final String SELECT = "SELECT version,rpm,concurrency_limit,tpm,daily_tokens,minute_slot,day_slot,"
            + "requests_used,minute_used,day_used FROM clever_llm_quota" + MATCH;
    static final String LOCK_ENABLED = SELECT + " AND enabled=TRUE FOR UPDATE";
    private static final long MINUTE = 60_000, DAY = 86_400_000;
    private static final Policy UNSET = new Policy(0, new Limits(null, null, null, null));
    private final DataSource db;
    private final JdbcLlmQuotaPolicies policies;

    public JdbcLlmQuotaStore(DataSource db) {
        this.db = db;
        this.policies = new JdbcLlmQuotaPolicies(db);
    }

    @Override
    public Policy get(String team, Scope scope, String id) throws SQLException {
        try (var c = db.getConnection()) {
            checkTarget(c, team, scope, id, false);
            try (var s = c.prepareStatement(SELECT)) {
                bindTarget(s, 1, team, scope, id);
                try (var r = s.executeQuery()) {
                    return r.next() ? policy(r) : UNSET;
                }
            }
        }
    }

    @Override
    public Policy replace(String team, Scope scope, String id, long expected, Limits limits) throws SQLException {
        try (var c = db.getConnection()) {
            transaction(c);
            try {
                prepareQuotaScope(c, team);
                checkTarget(c, team, scope, id, true);
                String sql = expected == 0
                        ? """
                    INSERT INTO clever_llm_quota (rpm,concurrency_limit,tpm,daily_tokens,enabled,
                      team_id,scope_kind,target_id,caller_fk,model_fk,version) VALUES (?,?,?,?,?,?,?,?,?,?,1)
                    """
                        : "UPDATE clever_llm_quota SET rpm=?,concurrency_limit=?,tpm=?,daily_tokens=?,enabled=?,version=version+1"
                                + MATCH + " AND version=?";
                try (var s = c.prepareStatement(sql)) {
                    s.setObject(1, limits.rpm(), Types.BIGINT);
                    s.setObject(2, limits.concurrency(), Types.BIGINT);
                    s.setObject(3, limits.tpm(), Types.BIGINT);
                    s.setObject(4, limits.dailyTokens(), Types.BIGINT);
                    s.setBoolean(5, limits.enabled());
                    bindTarget(s, 6, team, scope, id);
                    if (expected == 0) {
                        s.setString(9, scope == Scope.CALLER ? id : null);
                        s.setString(10, scope == Scope.MODEL ? id : null);
                    } else s.setLong(9, expected);
                    if (s.executeUpdate() != 1) throw new LlmRegistry.Conflict();
                }
                c.commit();
                return new Policy(expected + 1, limits);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql && duplicate(sql)) throw new LlmRegistry.Conflict();
                throw e;
            }
        }
    }

    @Override
    public List<LlmQuotaPolicy> policies(String team) throws SQLException {
        return policies.list(team);
    }

    @Override
    public LlmQuotaPolicy policy(String team, String id) throws SQLException {
        return policies.get(team, id);
    }

    @Override
    public LlmQuotaPolicy createPolicy(String team, LlmQuotaPolicy.Definition definition) throws SQLException {
        return policies.create(team, definition);
    }

    @Override
    public LlmQuotaPolicy replacePolicy(String team, String id, long expected, LlmQuotaPolicy.Definition definition)
            throws SQLException {
        return policies.replace(team, id, expected, definition);
    }

    @Override
    public void deletePolicy(String team, String id, long expected) throws SQLException {
        policies.delete(team, id, expected);
    }

    /**
     * First operation in a quota write. Deferred accounting takes the team lock after its
     * quota and usage rows, so an editor must not hold the parent while waiting on either.
     */
    static void prepareQuotaScope(Connection c, String team) throws SQLException {
        if (LlmRegistry.PLATFORM.equals(team) || existingTeamScope(c, team)) return;
        if (JdbcLlmRegistry.ensureTeamScope(c, team)) return;
        // Another creator won. No mutation has run, release the initialization lock before proceeding.
        c.rollback();
        if (!existingTeamScope(c, team)) throw new NoSuchElementException();
    }

    private static boolean existingTeamScope(Connection c, String team) throws SQLException {
        try (var s = c.prepareStatement(
                """
                SELECT s.id,s.team_id,t.id FROM clever_llm_scope s
                LEFT JOIN clever_team t ON t.id=s.team_id WHERE s.id=?
                """)) {
            s.setString(1, team);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) return false;
                if (!team.equals(rows.getString(1))
                        || !team.equals(rows.getString(2))
                        || !team.equals(rows.getString(3))) throw new NoSuchElementException();
                return true;
            }
        }
    }

    static String checkTarget(Connection c, String team, Scope scope, String id, boolean lock) throws SQLException {
        String sql =
                switch (scope) {
                    case MODEL -> "SELECT id FROM clever_llm_model WHERE id=? AND team_id=?";
                    case TARGET ->
                        "SELECT p.id FROM clever_llm_provider p WHERE p.id=? AND " + JdbcLlmRegistry.TEAM_PROVIDER;
                    case CALLER -> "SELECT jti,teams_json FROM clever_api_token WHERE jti=?";
                };
        try (var s = c.prepareStatement(sql + (lock ? " FOR UPDATE" : ""))) {
            s.setString(1, id);
            if (scope != Scope.CALLER) s.setString(2, team);
            if (scope == Scope.TARGET) s.setString(3, team);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new NoSuchElementException();
                if (scope == Scope.CALLER) {
                    if (!id.equals(r.getString(1))) throw new NoSuchElementException();
                    String raw = r.getString(2);
                    var teams = raw == null ? null : JSON.readTree(raw);
                    if (teams == null || !teams.isArray()) throw new NoSuchElementException();
                    if (LlmRegistry.PLATFORM.equals(team)
                            ? !teams.isEmpty()
                            : teams.size() != 1 || !team.equals(teams.get(0).textValue()))
                        throw new NoSuchElementException();
                }
                return r.getString(1);
            }
        }
    }

    static void transaction(Connection c) throws SQLException {
        c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        c.setAutoCommit(false);
    }

    static boolean duplicate(SQLException e) {
        return "23505".equals(e.getSQLState()) || ("23000".equals(e.getSQLState()) && e.getErrorCode() == 1062);
    }

    private static void bindTarget(PreparedStatement s, int index, String team, Scope scope, String id)
            throws SQLException {
        s.setString(index, team);
        s.setString(index + 1, scope.name());
        s.setString(index + 2, id);
    }

    private static Policy policy(ResultSet r) throws SQLException {
        return new Policy(
                r.getLong(1),
                new Limits(
                        r.getObject(2, Long.class),
                        r.getObject(3, Long.class),
                        r.getObject(4, Long.class),
                        r.getObject(5, Long.class)));
    }

    record Window(Limits limits, long minute, long day, long requests, BigDecimal minuteTokens, BigDecimal dayTokens) {}

    // Always lock caller before model, including settlement. Disabled rows retain their current windows.
    static Window lock(Connection c, String team, Scope scope, String id) throws SQLException {
        try (var s = c.prepareStatement(LOCK_ENABLED)) {
            bindTarget(s, 1, team, scope, id);
            try (var r = s.executeQuery()) {
                return r.next() ? window(r) : null;
            }
        }
    }

    static Window window(ResultSet r) throws SQLException {
        return new Window(
                policy(r).limits(), r.getLong(6), r.getLong(7), r.getLong(8), r.getBigDecimal(9), r.getBigDecimal(10));
    }

    static String clockMillis(Connection c) throws SQLException {
        return switch (c.getMetaData().getDatabaseProductName()) {
            case "PostgreSQL" -> "FLOOR(EXTRACT(EPOCH FROM clock_timestamp())*1000)";
            case "MySQL" -> "FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000)";
            case "H2" -> "FLOOR(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP)*1000)";
            default -> throw new SQLException("Unsupported LLM quota clock");
        };
    }

    static long now(Connection c) throws SQLException {
        String sql = "SELECT " + clockMillis(c);
        try (var s = c.createStatement();
                var r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    /**
     * A stored quota window lies ahead of the database clock. Such a row is never treated as empty or current, so
     * admission fails instead of charging a request against a window that has not started.
     */
    static final class ClockRegression extends SQLException {
        private static final long serialVersionUID = 1L;

        ClockRegression() {
            super("LLM quota window is ahead of the database clock");
        }
    }

    // A zero wait on a concurrency refusal means the slot release time is unknown.
    static Refusal refusal(
            Connection c,
            String team,
            Scope scope,
            String id,
            Window w,
            long now,
            boolean meteredTokens,
            boolean localRates)
            throws SQLException {
        if (w == null) return null;
        if (w.minute() > now / MINUTE || w.day() > now / DAY) throw new ClockRegression();
        var l = w.limits();
        if (meteredTokens && w.day() == now / DAY && exhausted(w.dayTokens(), l.dailyTokens()))
            return new Refusal(Dimension.DAILY_TOKENS, l.dailyTokens(), reset(now, DAY));
        if (w.minute() == now / MINUTE) {
            if (!localRates && l.rpm() != null && w.requests() >= l.rpm())
                return new Refusal(Dimension.RPM, l.rpm(), reset(now, MINUTE));
            if (meteredTokens && exhausted(w.minuteTokens(), l.tpm()))
                return new Refusal(Dimension.TPM, l.tpm(), reset(now, MINUTE));
        }
        if (localRates || l.concurrency() == null) return null;
        String column =
                switch (scope) {
                    case CALLER -> "caller";
                    case MODEL -> "model";
                    case TARGET -> "provider";
                };
        String sql = "SELECT COUNT(*) FROM clever_llm_usage WHERE team_id=? AND " + column
                + "_id=? AND outcome='pending' AND " + column + "_lease_ms>?";
        try (var s = c.prepareStatement(sql)) {
            s.setString(1, team);
            s.setString(2, id);
            s.setLong(3, now);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1) >= l.concurrency() ? new Refusal(Dimension.CONCURRENCY, l.concurrency(), 0) : null;
            }
        }
    }

    static RequestWindow requestWindow(Window window, long now) {
        if (window == null || window.limits().rpm() == null) return null;
        long limit = window.limits().rpm();
        long reserved = window.minute() == now / MINUTE ? window.requests() + 1 : 1;
        return new RequestWindow(limit, limit - reserved, reset(now, MINUTE));
    }

    private static long reset(long now, long window) {
        return (window - now % window + 999) / 1000;
    }

    private static boolean exhausted(BigDecimal used, Long limit) {
        return limit != null && used.compareTo(BigDecimal.valueOf(limit)) >= 0;
    }

    static void reserve(
            Connection c,
            String team,
            Scope scope,
            String id,
            Window w,
            long now,
            boolean meteredTokens,
            boolean localRates)
            throws SQLException {
        if (w == null) return;
        boolean minute = w.minute() == now / MINUTE;
        var tokens = meteredTokens ? BigDecimal.ONE : BigDecimal.ZERO;
        try (var s = c.prepareStatement(
                "UPDATE clever_llm_quota SET minute_slot=?,day_slot=?,requests_used=?,minute_used=?,day_used=?"
                        + MATCH)) {
            s.setLong(1, now / MINUTE);
            s.setLong(2, now / DAY);
            s.setLong(3, (minute ? w.requests() : 0) + (localRates ? 0 : 1));
            s.setBigDecimal(4, minute ? w.minuteTokens().add(tokens) : tokens);
            s.setBigDecimal(5, w.day() == now / DAY ? w.dayTokens().add(tokens) : tokens);
            bindTarget(s, 6, team, scope, id);
            s.executeUpdate();
        }
    }

    /** Record an already accepted local reservation without re-admitting it against today's limits. */
    static boolean reserveDeferred(
            Connection c, String team, Scope scope, String id, long started, long now, boolean meteredTokens)
            throws SQLException {
        var window = lock(c, team, scope, id);
        if (window == null) return false;
        long minute = Math.max(window.minute(), now / MINUTE);
        long day = Math.max(window.day(), now / DAY);
        boolean sameMinute = started / MINUTE == now / MINUTE && now / MINUTE == minute;
        boolean sameDay = started / DAY == now / DAY && now / DAY == day;
        long requests = window.minute() == minute ? window.requests() : 0;
        BigDecimal minuteTokens = window.minute() == minute ? window.minuteTokens() : BigDecimal.ZERO;
        BigDecimal dayTokens = window.day() == day ? window.dayTokens() : BigDecimal.ZERO;
        if (sameMinute) {
            requests++;
            if (meteredTokens) minuteTokens = minuteTokens.add(BigDecimal.ONE);
        }
        if (sameDay && meteredTokens) dayTokens = dayTokens.add(BigDecimal.ONE);
        try (var s = c.prepareStatement("UPDATE clever_llm_quota SET minute_slot=?,day_slot=?,requests_used=?,"
                + "minute_used=?,day_used=?" + MATCH)) {
            s.setLong(1, minute);
            s.setLong(2, day);
            s.setLong(3, requests);
            s.setBigDecimal(4, minuteTokens);
            s.setBigDecimal(5, dayTokens);
            bindTarget(s, 6, team, scope, id);
            s.executeUpdate();
        }
        return true;
    }

    static void reconcile(Connection c, String team, Scope scope, String id, long started, long delta)
            throws SQLException {
        try (var s = c.prepareStatement(
                """
                UPDATE clever_llm_quota SET minute_used=minute_used+CASE WHEN minute_slot=? THEN CAST(? AS DECIMAL(38,0)) ELSE 0 END,
                  day_used=day_used+CASE WHEN day_slot=? THEN CAST(? AS DECIMAL(38,0)) ELSE 0 END
                """
                        + MATCH)) {
            s.setLong(1, started / MINUTE);
            s.setLong(2, delta);
            s.setLong(3, started / DAY);
            s.setLong(4, delta);
            bindTarget(s, 5, team, scope, id);
            s.executeUpdate();
        }
    }
}
