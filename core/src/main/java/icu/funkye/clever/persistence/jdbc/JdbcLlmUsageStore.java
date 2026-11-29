package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.Types;

public final class JdbcLlmUsageStore implements LlmUsageStore {
    private final DataSource db;

    public JdbcLlmUsageStore(DataSource db) {
        this.db = db;
    }

    @Override
    public boolean begin(Key key, String credential, LlmRegistry.Model model, boolean streaming, long started)
            throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                INSERT INTO clever_llm_usage (request_id, attempt_no, team_id, caller_id, model_id, alias_name,
                  provider_id, provider_model, streaming, started_ms, usage_state, outcome)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 'pending')
                """)) {
            s.setString(1, key.requestId());
            s.setInt(2, key.attempt());
            s.setString(3, model.teamId());
            s.setString(4, credential);
            s.setString(5, model.id());
            s.setString(6, model.name());
            s.setString(7, model.providerId());
            s.setString(8, model.providerModel());
            s.setBoolean(9, streaming);
            s.setLong(10, started);
            return s.executeUpdate() == 1;
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState()) || ("23000".equals(e.getSQLState()) && e.getErrorCode() == 1062))
                return false;
            throw e;
        }
    }

    @Override
    public boolean finish(Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long first)
            throws SQLException {
        String state = outcome != LlmStreamOutcome.SUCCESS
                ? "incomplete"
                : counts == null ? "unavailable" : "provider_reported";
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                UPDATE clever_llm_usage SET outcome=?, usage_state=?, duration_ns=?, first_content_ns=?,
                  input_tokens=?, output_tokens=?, cached_tokens=?, total_tokens=?
                WHERE request_id=? AND attempt_no=? AND outcome='pending'
                """)) {
            s.setString(1, outcome.name());
            s.setString(2, state);
            s.setLong(3, duration);
            s.setObject(4, first, Types.BIGINT);
            s.setObject(5, counts == null ? null : counts.input(), Types.BIGINT);
            s.setObject(6, counts == null ? null : counts.output(), Types.BIGINT);
            s.setObject(7, counts == null ? null : counts.cached(), Types.BIGINT);
            s.setObject(8, counts == null ? null : counts.total(), Types.BIGINT);
            s.setString(9, key.requestId());
            s.setInt(10, key.attempt());
            return s.executeUpdate() == 1;
        }
    }

    @Override
    public Aggregate aggregate(String team, String caller, String model) throws SQLException {
        String sql =
                """
                SELECT COUNT(DISTINCT request_id), COUNT(*),
                 COUNT(CASE WHEN usage_state='pending' THEN 1 END),
                 COUNT(CASE WHEN usage_state='provider_reported' THEN 1 END),
                 COUNT(CASE WHEN usage_state='unavailable' THEN 1 END),
                 COUNT(CASE WHEN usage_state='incomplete' THEN 1 END),
                 COUNT(CASE WHEN outcome='SUCCESS' THEN 1 END),
                 COUNT(CASE WHEN outcome='CLIENT_CLOSED' THEN 1 END),
                 COUNT(CASE WHEN outcome='TIMEOUT' THEN 1 END),
                 COUNT(CASE WHEN outcome='UPSTREAM_ERROR' THEN 1 END),
                 COUNT(CASE WHEN outcome='SHUTDOWN' THEN 1 END), COUNT(first_content_ns),
                 SUM(CAST(input_tokens AS DECIMAL(38,0))), SUM(CAST(output_tokens AS DECIMAL(38,0))),
                 SUM(CAST(cached_tokens AS DECIMAL(38,0))), SUM(CAST(total_tokens AS DECIMAL(38,0)))
                FROM clever_llm_usage WHERE team_id=?
                """
                        + (caller == null ? "" : " AND caller_id=?") + (model == null ? "" : " AND model_id=?");
        try (var c = db.getConnection();
                var s = c.prepareStatement(sql)) {
            s.setString(1, team);
            int i = 2;
            if (caller != null) s.setString(i++, caller);
            if (model != null) s.setString(i, model);
            try (var r = s.executeQuery()) {
                r.next();
                return new Aggregate(
                        r.getLong(1),
                        r.getLong(2),
                        r.getLong(3),
                        r.getLong(4),
                        r.getLong(5),
                        r.getLong(6),
                        r.getLong(7),
                        r.getLong(8),
                        r.getLong(9),
                        r.getLong(10),
                        r.getLong(11),
                        r.getLong(12),
                        r.getBigDecimal(13),
                        r.getBigDecimal(14),
                        r.getBigDecimal(15),
                        r.getBigDecimal(16));
            }
        }
    }
}
