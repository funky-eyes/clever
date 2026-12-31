package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore.Budget;
import icu.funkye.clever.llm.LlmSpendStore.Scope;
import icu.funkye.clever.llm.LlmUsageEvent;
import icu.funkye.clever.llm.LlmUsageEvent.AttemptCompleted;
import icu.funkye.clever.llm.LlmUsageEvent.ExplanationCreated;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.StableKeyHash;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;

/** Direct final-state inserts for provider-reported token usage, including deferred quotas without database holds. */
final class PostgresLlmUsageBatch {
    private PostgresLlmUsageBatch() {}

    static boolean supports(LlmUsageEvent event) {
        if (event instanceof ExplanationCreated) return true;
        if (!(event instanceof AttemptCompleted a)
                || a.outcome() != LlmStreamOutcome.SUCCESS
                || a.audio()
                || a.countOnly()
                || a.refundable()
                || a.audioMillis() != null
                || a.pricing() == null
                || a.pricing().price() == null) return false;
        var model = a.model();
        if (LlmRegistry.PLATFORM.equals(model.teamId())
                || !model.selectedProviderTags().isEmpty()
                || !model.selectedAccountTags().isEmpty()
                || !LlmBudgetTags.EMPTY.equals(model.budgetTags())) return false;
        if (a.route() != null
                && !switch (a.route().kind()) {
                    case CHAT, MESSAGES, RESPONSES, COMPLETIONS, EMBEDDINGS, RERANK, DECISIONS -> true;
                    default -> false;
                }) return false;
        var n = a.counts();
        return n != null
                && !n.estimated()
                && n.total() >= 0
                && n.input() >= 0
                && n.output() >= 0
                && (n.cached() == null || n.cached() >= 0 && n.cached() <= n.input());
    }

    private record Charge(AttemptCompleted attempt, BigDecimal amount) {}

    private static final class Total {
        BigDecimal amount = BigDecimal.ZERO;
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;

        void add(Charge charge) {
            amount = amount.add(charge.amount());
            first = Math.min(first, charge.attempt().startedMillis());
            last = Math.max(last, charge.attempt().startedMillis());
        }
    }

    static boolean write(Connection c, List<LlmUsageEvent> events) throws SQLException {
        if (!"PostgreSQL JDBC Driver".equals(c.getMetaData().getDriverName())) return false;
        var charges = new ArrayList<Charge>();
        var explanations = new ArrayList<ExplanationCreated>();
        var totals = new TreeMap<String, TreeMap<String, Total>>();
        for (var event : events) {
            if (event instanceof ExplanationCreated created) {
                explanations.add(created);
            } else {
                var a = (AttemptCompleted) event;
                var price = a.pricing().price();
                var charge = new Charge(a, price.estimate(a.counts()));
                charges.add(charge);
                totals.computeIfAbsent(a.model().teamId(), ignored -> new TreeMap<>())
                        .computeIfAbsent(price.currency().name(), ignored -> new Total())
                        .add(charge);
            }
        }
        JdbcLlmQuotaStore.transaction(c);
        try {
            // Strict inserts make a duplicate roll back the entire batch, including its balance delta.
            // The queue then uses the per-record idempotency and explanation ownership checks.
            String clock = JdbcLlmQuotaStore.clockMillis(c);
            if (!charges.isEmpty()) {
                boolean metered = charges.stream()
                        .map(Charge::attempt)
                        .anyMatch(a -> !a.quotaScopes().isEmpty() || !a.rates().isEmpty());
                var quotas = new PostgresLlmQuotaBatch(metered ? JdbcLlmQuotaStore.now(c) : 0);
                if (metered) {
                    for (var charge : charges) quotas.add(charge.attempt());
                    quotas.applyQuotas(c);
                }
                // As in single settlement, acquire the scope FK before any conditional policy lock.
                insertUsage(c, charges, clock, quotas);
                if (metered) quotas.applyRates(c);
                insertSpend(c, charges);
            }
            if (!explanations.isEmpty()) insertExplanations(c, explanations, clock);
            // Acquire policy locks late and in stable team order. A policy change forces a full rollback.
            if (!totals.isEmpty()) {
                var budgets = JdbcLlmSpendStore.lockBatch(c, totals.keySet());
                if (budgets == null) {
                    c.rollback();
                    return false;
                }
                addSettled(c, budgets, totals, charges);
            }
            c.commit();
            return true;
        } catch (SQLException | RuntimeException failure) {
            c.rollback();
            throw failure;
        }
    }

    private record Subject(String team, String scope, String target, String currency, long version) {}

    private static void addSettled(
            Connection c,
            JdbcLlmSpendStore.BatchBudget budgets,
            TreeMap<String, TreeMap<String, Total>> totals,
            List<Charge> charges)
            throws SQLException {
        var deltas = new HashMap<Subject, Total>();
        var missing = new TreeMap<String, Total>();
        totals.forEach((team, currencies) -> {
            var budget = budgets.terms().get(team);
            var currency = budget.currency().name();
            var total = currencies.get(currency);
            if (total != null) {
                missing.put(team, total);
                deltas.put(new Subject(team, "TEAM", StableKeyHash.sha256(team), currency, budget.version()), total);
            }
        });
        if (!budgets.warmScopes().isEmpty()) addScoped(deltas, budgets.warmScopes(), charges);
        if (deltas.isEmpty()) return;

        // One atomic update under all the team policy locks. Never initialize cold scoped balances
        // from a partial ledger, advance pending holds or carry an old charge across a rollover.
        String sql =
                """
                WITH updated AS (
                    UPDATE clever_llm_budget_balance AS b
                    SET settled_amount=b.settled_amount+d.amount,
                        policy_version=CASE WHEN b.starts_at_ms<=d.first_ms AND b.resets_at_ms>d.last_ms
                                            THEN b.policy_version ELSE 0 END
                    FROM (VALUES %s) AS d(team,scope,target,currency,version,amount,first_ms,last_ms)
                    WHERE b.team_id=d.team AND b.scope_kind=d.scope AND b.target_key=d.target AND b.currency=d.currency
                      AND b.policy_version<>0 AND (d.scope<>'TEAM' OR b.policy_version=d.version)
                    RETURNING b.team_id,b.scope_kind
                )
                SELECT team_id FROM updated WHERE scope_kind='TEAM'
                """
                        .formatted(rows(deltas.size(), "(?,?,?,?,?,?,?,?)"));
        var args = new ArrayList<Object>(8 * deltas.size());
        deltas.forEach((k, v) -> Collections.addAll(
                args, k.team(), k.scope(), k.target(), k.currency(), k.version(), v.amount, v.first, v.last));
        try (var s = statement(c, sql, args.toArray());
                var r = s.executeQuery()) {
            while (r.next()) missing.remove(r.getString(1));
        }
        for (var entry : missing.entrySet()) {
            var team = entry.getKey();
            rebuild(c, team, budgets.terms().get(team), entry.getValue());
        }
    }

    private static void rebuild(Connection c, String team, Budget budget, Total total) throws SQLException {
        var target = StableKeyHash.sha256(team);
        var currency = budget.currency().name();
        // The locked policy serializes rebuilds with other writers. This transaction's new spend
        // is already in the ledger, so replace the totals without adding this batch a second time.
        var window = budget.period().window(total.last, budget.timezone());
        var totals = JdbcLlmSpendStore.rebuildTeamBalance(c, team, budget, window);
        try (var s = statement(
                c,
                """
                INSERT INTO clever_llm_budget_balance
                  (team_id,scope_kind,target_key,policy_version,currency,starts_at_ms,resets_at_ms,settled_amount,pending_amount)
                VALUES (?,'TEAM',?,?,?,?,?,?,?)
                ON CONFLICT (team_id,scope_kind,target_key) DO UPDATE SET
                  policy_version=EXCLUDED.policy_version,currency=EXCLUDED.currency,
                  starts_at_ms=EXCLUDED.starts_at_ms,resets_at_ms=EXCLUDED.resets_at_ms,
                  settled_amount=EXCLUDED.settled_amount,pending_amount=EXCLUDED.pending_amount
                """,
                team,
                target,
                budget.version(),
                currency,
                window.startsAtMs(),
                window.resetsAtMs(),
                totals.estimated().add(totals.uncertain()),
                totals.held())) {
            check(s.executeUpdate(), 1);
        }
    }

    private static void addScoped(
            Map<Subject, Total> totals, Map<String, EnumSet<Scope>> warmScopes, List<Charge> charges) {
        for (var charge : charges) {
            var a = charge.attempt();
            var model = a.model();
            var team = model.teamId();
            var scopes = warmScopes.get(team);
            if (scopes == null) continue;
            var currency = a.pricing().price().currency().name();
            for (var scope : scopes) {
                String subject =
                        switch (scope) {
                            case CALLER -> a.credentialId();
                            case MEMBER -> model.selectedMemberId();
                            case PROVIDER -> model.providerId();
                        };
                if (subject != null)
                    totals.computeIfAbsent(
                                    new Subject(team, scope.name(), StableKeyHash.sha256(subject), currency, 0),
                                    ignored -> new Total())
                            .add(charge);
            }
        }
    }

    static String rows(int size, String values) {
        return String.join(",", Collections.nCopies(size, values));
    }

    private static void insertUsage(Connection c, List<Charge> charges, String clock, PostgresLlmQuotaBatch quotas)
            throws SQLException {
        String sql = JdbcLlmUsageStore.USAGE_COLUMNS
                + """
                ,duration_ns,first_content_ns,input_tokens,output_tokens,cached_tokens,total_tokens,cache_creation_tokens)
                VALUES
                """
                + rows(
                        charges.size(),
                        """
                (?,?,?,?,?,?,?,?,?,?,'provider_reported','SUCCESS',?,?,?,?,?,?,%s,%s+?,
                 ?,?,?,?,?,?, ?,?,?,?,?,?,?)
                """
                                .formatted(clock, clock));
        try (var s = c.prepareStatement(sql)) {
            int i = 1;
            for (var charge : charges) {
                var a = charge.attempt();
                var m = a.model();
                var r = a.route();
                var attribution = r == null ? null : r.attribution();
                var counts = a.counts();
                s.setString(i++, a.requestId());
                s.setInt(i++, a.key().attempt());
                s.setString(i++, m.teamId());
                s.setString(i++, a.credentialId());
                s.setString(i++, m.id());
                s.setString(i++, m.name());
                s.setString(i++, m.providerId());
                s.setString(i++, m.providerModel());
                s.setBoolean(i++, a.streaming());
                s.setLong(i++, a.startedMillis());
                s.setObject(i++, quotas.lease(a, LlmQuotaStore.Scope.CALLER), java.sql.Types.BIGINT);
                s.setObject(i++, quotas.lease(a, LlmQuotaStore.Scope.MODEL), java.sql.Types.BIGINT);
                s.setObject(i++, quotas.lease(a, LlmQuotaStore.Scope.TARGET), java.sql.Types.BIGINT);
                s.setString(i++, r == null ? null : r.kind().name());
                s.setObject(i++, r == null ? null : r.providerVersion());
                s.setString(i++, r == null ? null : StableKeyHash.sha256(m.providerModel()));
                s.setLong(i++, r == null ? 0 : r.leaseMillis());
                s.setObject(i++, r == null ? null : r.fallback());
                s.setString(i++, m.selectedAccountId() == null ? a.accountId() : m.selectedAccountId());
                s.setString(i++, m.selectedMemberId());
                s.setString(i++, attribution == null ? null : attribution.userKey());
                s.setString(i++, attribution == null ? null : attribution.issuerKey());
                s.setString(i++, attribution == null ? null : attribution.mappingKey());
                s.setLong(i++, a.duration());
                s.setObject(i++, a.first());
                s.setLong(i++, counts.input());
                s.setLong(i++, counts.output());
                s.setObject(i++, counts.cached());
                s.setLong(i++, counts.total());
                s.setObject(i++, counts.cacheCreation());
            }
            check(s.executeUpdate(), charges.size());
        }
    }

    private static void insertSpend(Connection c, List<Charge> charges) throws SQLException {
        String sql =
                """
                INSERT INTO clever_llm_spend
                (request_id,attempt_no,team_id,price_version,currency,input_rate,cached_rate,output_rate,
                 hold_amount,audio_rate,admitted_ms,hold_until,quote_state,balance_phase,estimated_amount)
                VALUES
                """
                        + rows(charges.size(), "(?,?,?,?,?,?,?,?,?,?,?,?,'estimated',2,?)");
        try (var s = c.prepareStatement(sql)) {
            int i = 1;
            for (var charge : charges) {
                var a = charge.attempt();
                var p = a.pricing().price();
                s.setString(i++, a.requestId());
                s.setInt(i++, a.key().attempt());
                s.setString(i++, a.model().teamId());
                s.setLong(i++, a.pricing().version());
                s.setString(i++, p.currency().name());
                s.setBigDecimal(i++, p.input());
                s.setBigDecimal(i++, p.cachedInput());
                s.setBigDecimal(i++, p.output());
                s.setBigDecimal(i++, p.hold());
                s.setBigDecimal(i++, p.audioPerSecond());
                s.setLong(i++, a.startedMillis());
                s.setLong(i++, Math.addExact(a.startedMillis(), a.leaseMillis()));
                s.setBigDecimal(i++, charge.amount());
            }
            check(s.executeUpdate(), charges.size());
        }
    }

    private static void insertExplanations(Connection c, List<ExplanationCreated> items, String clock)
            throws SQLException {
        String sql =
                """
                INSERT INTO clever_llm_route_explanation (request_id,team_id,caller_id,identity_key,
                local_token,recorded_ms,alias_name,route_strategy,response_status,response_reason,decisions_json)
                VALUES
                """
                        + rows(items.size(), "(?,?,?,?,?," + clock + ",?,?,?,?,?)");
        try (var s = c.prepareStatement(sql)) {
            int i = 1;
            for (var item : items) {
                var owner = item.owner();
                var explanation = item.explanation();
                s.setString(i++, item.requestId());
                s.setString(i++, owner.scope());
                s.setString(i++, owner.callerId());
                s.setString(i++, owner.identityKey());
                s.setBoolean(i++, owner.localToken());
                s.setString(i++, explanation.alias());
                s.setString(i++, explanation.strategy());
                s.setInt(i++, explanation.status());
                s.setString(i++, explanation.reason());
                s.setString(i++, JdbcLlmUsageStore.encodeExplanation(explanation));
            }
            check(s.executeUpdate(), items.size());
        }
    }

    private static void check(int inserted, int expected) throws SQLException {
        if (inserted != expected) throw new SQLException("Incomplete LLM usage batch");
    }
}
