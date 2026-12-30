package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmQuotaStore.Scope;
import icu.funkye.clever.llm.LlmUsageEvent.AttemptCompleted;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.DeferredRate;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.Key;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;
import static icu.funkye.clever.persistence.jdbc.PostgresLlmUsageBatch.rows;

/** Final provider receipts, in the ledger transaction. No database admission or provisional token. */
final class PostgresLlmQuotaBatch {
    private static final long MINUTE = 60000, DAY = 86400000;
    private final long minute, day, now;
    private final Map<Key, Delta> quotas = new HashMap<>();
    private final Map<DeferredRate, Long> rates = new HashMap<>();
    private final Set<Key> applied = new HashSet<>();

    private static final class Delta {
        long requests;
        BigDecimal minuteTokens = BigDecimal.ZERO;
        BigDecimal dayTokens = BigDecimal.ZERO;
    }

    PostgresLlmQuotaBatch(long now) {
        this.now = now;
        minute = now / MINUTE;
        day = now / DAY;
    }

    private static Key key(AttemptCompleted a, Scope scope) {
        return new Key(
                a.model().teamId(),
                scope,
                switch (scope) {
                    case CALLER -> a.credentialId();
                    case MODEL -> a.model().id();
                    case TARGET -> a.model().providerId();
                });
    }

    void add(AttemptCompleted a) {
        // Iterate the enum, like recordDeferred, even if a replay repeats a scope.
        for (var scope : Scope.values()) {
            if (!a.quotaScopes().contains(scope)) continue;
            Delta delta = quotas.computeIfAbsent(key(a, scope), ignored -> new Delta());
            var tokens = BigDecimal.valueOf(a.counts().total());
            if (a.startedMillis() / MINUTE == minute) {
                delta.requests++;
                delta.minuteTokens = delta.minuteTokens.add(tokens);
            }
            if (a.startedMillis() / DAY == day) delta.dayTokens = delta.dayTokens.add(tokens);
        }
        for (var rate : a.rates()) {
            if (rate.window().slot(now) == rate.slot()) rates.merge(rate, 1L, Long::sum);
        }
    }

    Long lease(AttemptCompleted a, Scope scope) {
        return a.quotaScopes().contains(scope) && applied.contains(key(a, scope))
                ? Math.addExact(a.startedMillis(), a.leaseMillis())
                : null;
    }

    void apply(Connection c) throws SQLException {
        if (!quotas.isEmpty()) applyQuotas(c);
        if (!rates.isEmpty()) applyRates(c);
    }

    private void applyQuotas(Connection c) throws SQLException {
        // Lock in the same CALLER, MODEL, TARGET order as single-attempt settlement.
        // Advance stale windows but never charge an old receipt to the new window or rewind a future slot.
        String sql =
                """
            WITH delta(team_id,scope_kind,target_id,requests,mt,dt) AS (VALUES %s),
            locked AS (
                SELECT d.* FROM delta d JOIN clever_llm_quota q USING(team_id,scope_kind,target_id)
                WHERE q.enabled=TRUE ORDER BY q.scope_kind,q.team_id,q.target_id FOR UPDATE OF q
            )
            UPDATE clever_llm_quota q SET
              requests_used=CASE WHEN minute_slot>? THEN requests_used WHEN minute_slot=? THEN requests_used+d.requests ELSE d.requests END,
              minute_used=CASE WHEN minute_slot>? THEN minute_used WHEN minute_slot=? THEN minute_used+d.mt ELSE d.mt END,
              day_used=CASE WHEN day_slot>? THEN day_used WHEN day_slot=? THEN day_used+d.dt ELSE d.dt END,
              minute_slot=GREATEST(minute_slot,?),day_slot=GREATEST(day_slot,?)
            FROM locked d WHERE q.team_id=d.team_id AND q.scope_kind=d.scope_kind AND q.target_id=d.target_id
            RETURNING q.team_id,q.scope_kind,q.target_id
            """
                        .formatted(rows(quotas.size(), "(?,?,?,?,?,?)"));
        var args = new ArrayList<Object>();
        quotas.forEach((key, delta) -> {
            args.add(key.team());
            args.add(key.scope().name());
            args.add(key.target());
            args.add(delta.requests);
            args.add(delta.minuteTokens);
            args.add(delta.dayTokens);
        });
        java.util.Collections.addAll(args, minute, minute, minute, minute, day, day, minute, day);
        try (var s = statement(c, sql, args.toArray());
                var r = s.executeQuery()) {
            while (r.next()) applied.add(new Key(r.getString(1), Scope.valueOf(r.getString(2)), r.getString(3)));
        }
    }

    private void applyRates(Connection c) throws SQLException {
        // Fixed request windows only. Policy replacement holds this same row lock through counter deletion.
        String sql =
                """
            WITH delta(policy_id,version,bucket_id,slot,n) AS (VALUES %s),
            active AS (
              SELECT d.* FROM delta d JOIN clever_llm_rate_policy p ON p.id=d.policy_id AND p.version=d.version
              WHERE p.enabled=TRUE ORDER BY p.id,d.bucket_id FOR UPDATE OF p
            )
            INSERT INTO clever_llm_rate_counter AS c(policy_id,bucket_id,window_slot,requests_used)
            SELECT policy_id,bucket_id,slot,n FROM active
            ON CONFLICT (policy_id,bucket_id) DO UPDATE SET window_slot=EXCLUDED.window_slot,
            requests_used=CASE WHEN c.window_slot=EXCLUDED.window_slot THEN c.requests_used+EXCLUDED.requests_used
                               ELSE EXCLUDED.requests_used END
            WHERE c.window_slot<=EXCLUDED.window_slot
            """
                        .formatted(rows(rates.size(), "(?,?,?,?,?)"));
        var args = new ArrayList<Object>();
        rates.forEach((r, n) -> java.util.Collections.addAll(args, r.policy(), r.version(), r.bucket(), r.slot(), n));
        try (var s = statement(c, sql, args.toArray())) {
            s.executeUpdate();
        }
    }
}
