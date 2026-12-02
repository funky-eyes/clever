package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmSpendStore.Alert;
import icu.funkye.clever.llm.LlmSpendStore.AlertStatus;
import icu.funkye.clever.llm.LlmSpendStore.Currency;
import icu.funkye.clever.llm.LlmSpendStore.Period;
import icu.funkye.clever.llm.LlmSpendStore.Scope;
import icu.funkye.clever.llm.LlmSpendStore.ScopedBudget;
import icu.funkye.clever.llm.LlmSpendStore.Window;
import icu.funkye.clever.persistence.StableKeyHash;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.DAY;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;

/** Durable alert outbox. Settlement inserts events while holding the same team lock as budget admission. */
final class JdbcLlmBudgetAlerts {
    private static final int MAX_ATTEMPTS = 6;
    private static final String SELECT =
            """
            SELECT id,team_id,scope_kind,target_id,threshold_percent,period_start_ms,currency,budget_limit,charged_amount,
                   created_at_ms,status,attempts,next_attempt_ms,budget_period,period_reset_ms
            FROM clever_llm_budget_alert
            """;

    private JdbcLlmBudgetAlerts() {}

    static void record(
            Connection c,
            String team,
            Scope scope,
            String subject,
            ScopedBudget budget,
            BigDecimal charged,
            Window window,
            long now)
            throws SQLException {
        var hundredTimesCharged = charged.movePointRight(2);
        String target = StableKeyHash.composite(team, StableKeyHash.composite(scope.name(), subject));
        // Preserve the UTC daily outbox keys already issued to webhook consumers.
        String intervalKey = budget.period().isUtcDay(budget.timezone())
                ? Long.toString(window.startsAtMs())
                : budget.period().wireName() + ":" + window.startsAtMs() + ":" + window.resetsAtMs();
        for (int percent : budget.thresholds()) {
            if (hundredTimesCharged.compareTo(budget.limit().multiply(BigDecimal.valueOf(percent))) < 0) break;
            String id = StableKeyHash.composite(target, intervalKey + ":" + percent);
            try (var s = statement(
                    c,
                    """
                    INSERT INTO clever_llm_budget_alert
                      (id,team_id,scope_kind,target_id,threshold_percent,period_start_ms,currency,budget_limit,
                       charged_amount,created_at_ms,status,attempts,next_attempt_ms,lease_active,
                       budget_period,period_reset_ms)
                    SELECT ?,?,?,?,?,?,?,?,?,?,'PENDING',0,?,FALSE,?,?
                    WHERE NOT EXISTS (SELECT 1 FROM clever_llm_budget_alert WHERE id=?)
                    """,
                    id,
                    team,
                    scope.name(),
                    subject,
                    percent,
                    window.startsAtMs(),
                    budget.currency().name(),
                    budget.limit(),
                    charged,
                    now,
                    now,
                    budget.period().name(),
                    window.resetsAtMs(),
                    id)) {
                s.executeUpdate();
            }
        }
    }

    static List<Alert> history(DataSource db, String team, int limit) throws SQLException {
        if (limit < 1 || limit > 100)
            throw new IllegalArgumentException("Budget alert limit must be from 1 through 100");
        try (var c = db.getConnection();
                var s = statement(c, SELECT + " WHERE team_id=? ORDER BY created_at_ms DESC,id LIMIT ?", team, limit);
                var rows = s.executeQuery()) {
            var result = new ArrayList<Alert>();
            while (rows.next()) {
                var alert = read(rows);
                if (team.equals(alert.team())) result.add(alert);
            }
            return List.copyOf(result);
        }
    }

    static List<Alert> claim(DataSource db, int limit, long leaseMillis) throws SQLException {
        if (limit < 1 || limit > 50 || leaseMillis < 1_000 || leaseMillis > 300_000)
            throw new IllegalArgumentException("Invalid budget alert batch or lease");
        try (var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                long now = JdbcLlmQuotaStore.now(c);
                var queued = new ArrayList<Alert>(limit);
                try (var s = statement(
                                c,
                                SELECT + " WHERE status='PENDING' AND next_attempt_ms<=?"
                                        + " ORDER BY next_attempt_ms,id LIMIT ? FOR UPDATE",
                                now,
                                limit);
                        var rows = s.executeQuery()) {
                    while (rows.next()) queued.add(read(rows));
                }
                long expires = JdbcLlmQuotaStore.now(c) + leaseMillis;
                var claimed = new ArrayList<Alert>(queued.size());
                for (var row : queued) {
                    if (row.attempts() == MAX_ATTEMPTS) {
                        update(c, row.id(), row.attempts(), AlertStatus.FAILED, 0, false);
                        continue;
                    }
                    int attempt = row.attempts() + 1;
                    update(c, row.id(), attempt, AlertStatus.PENDING, expires, true);
                    claimed.add(new Alert(
                            row.id(),
                            row.team(),
                            row.scope(),
                            row.subject(),
                            row.thresholdPercent(),
                            row.startsAtMs(),
                            row.resetsAtMs(),
                            row.currency(),
                            row.limit(),
                            row.charged(),
                            row.createdAtMs(),
                            AlertStatus.PENDING,
                            attempt,
                            expires,
                            row.period()));
                }
                c.commit();
                return List.copyOf(claimed);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    static boolean complete(DataSource db, String id, int attempt, boolean delivered) throws SQLException {
        if (id == null || attempt < 1 || attempt > MAX_ATTEMPTS) return false;
        var status =
                delivered ? AlertStatus.DELIVERED : attempt == MAX_ATTEMPTS ? AlertStatus.FAILED : AlertStatus.PENDING;
        long retryDelay = status == AlertStatus.PENDING ? 1_000L << (attempt - 1) : 0;
        try (var c = db.getConnection()) {
            String clock = JdbcLlmQuotaStore.clockMillis(c);
            try (var update = statement(
                    c,
                    """
                    UPDATE clever_llm_budget_alert
                    SET status=?,next_attempt_ms=CASE WHEN ?=0 THEN 0 ELSE (%s)+? END,lease_active=FALSE
                    WHERE id=? AND attempts=? AND status='PENDING' AND lease_active=TRUE AND next_attempt_ms>(%s)
                    """
                            .formatted(clock, clock),
                    status.name(),
                    retryDelay,
                    retryDelay,
                    id,
                    attempt)) {
                return update.executeUpdate() == 1;
            }
        }
    }

    private static void update(
            Connection c, String id, int attempt, AlertStatus status, long nextAttempt, boolean leased)
            throws SQLException {
        try (var update = statement(
                c,
                """
                UPDATE clever_llm_budget_alert SET attempts=?,status=?,next_attempt_ms=?,lease_active=? WHERE id=?
                """,
                attempt,
                status.name(),
                nextAttempt,
                leased,
                id)) {
            update.executeUpdate();
        }
    }

    private static Alert read(ResultSet row) throws SQLException {
        long periodStart = row.getLong(6);
        long periodReset = row.getLong(15);
        if (row.wasNull()) periodReset = periodStart + DAY;
        return new Alert(
                row.getString(1),
                row.getString(2),
                Scope.valueOf(row.getString(3)),
                row.getString(4),
                row.getInt(5),
                periodStart,
                periodReset,
                Currency.valueOf(row.getString(7)),
                row.getBigDecimal(8),
                row.getBigDecimal(9),
                row.getLong(10),
                AlertStatus.valueOf(row.getString(11)),
                row.getInt(12),
                row.getLong(13),
                Period.valueOf(row.getString(14)));
    }
}
