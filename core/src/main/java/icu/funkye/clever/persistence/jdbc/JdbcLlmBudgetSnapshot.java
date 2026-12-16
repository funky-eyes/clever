package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.persistence.StableKeyHash;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Budget configuration and charged baselines loaded with the authorized routing generation. */
public record JdbcLlmBudgetSnapshot(
        Map<String, LlmSpendStore.BudgetState> teams,
        Map<ScopedKey, LlmSpendStore.ScopedBudgetState> scoped,
        Map<String, List<LlmSpendStore.ConditionalBudgetState>> conditional,
        Map<ScopedKey, LlmSpendStore.Totals> members,
        Map<LlmBudgetTags.Key, LlmBudgetTags.Assignment> tags) {
    public JdbcLlmBudgetSnapshot(
            Map<String, LlmSpendStore.BudgetState> teams,
            Map<ScopedKey, LlmSpendStore.ScopedBudgetState> scoped,
            Map<String, List<LlmSpendStore.ConditionalBudgetState>> conditional) {
        this(teams, scoped, conditional, Map.of(), Map.of());
    }

    public record ScopedKey(String team, LlmSpendStore.Scope scope, String targetHash) {}

    public JdbcLlmBudgetSnapshot {
        members = Map.copyOf(members);
        tags = Map.copyOf(tags);
        teams = Map.copyOf(teams);
        scoped = Map.copyOf(scoped);
        var copy = new HashMap<String, List<LlmSpendStore.ConditionalBudgetState>>();
        conditional.forEach((team, states) -> copy.put(team, List.copyOf(states)));
        conditional = Map.copyOf(copy);
    }

    boolean sameConfiguration(JdbcLlmBudgetSnapshot other) {
        if (other == null
                || !tags.equals(other.tags)
                || !teams.keySet().equals(other.teams.keySet())
                || !scoped.keySet().equals(other.scoped.keySet())
                || !conditional.keySet().equals(other.conditional.keySet())) return false;
        for (var entry : teams.entrySet())
            if (!entry.getValue()
                    .budget()
                    .equals(other.teams.get(entry.getKey()).budget())) return false;
        for (var entry : scoped.entrySet())
            if (!entry.getValue()
                    .budget()
                    .equals(other.scoped.get(entry.getKey()).budget())) return false;
        for (var entry : conditional.entrySet()) {
            var current = entry.getValue().stream()
                    .map(LlmSpendStore.ConditionalBudgetState::budget)
                    .toList();
            var previous = other.conditional.get(entry.getKey()).stream()
                    .map(LlmSpendStore.ConditionalBudgetState::budget)
                    .toList();
            if (!current.equals(previous)) return false;
        }
        return true;
    }

    private record AggregateKey(
            String team, LlmSpendStore.Scope scope, LlmSpendStore.Currency currency, LlmSpendStore.Window window) {}

    static JdbcLlmBudgetSnapshot load(Connection c) throws SQLException {
        long now = JdbcLlmQuotaStore.now(c);
        var teams = new HashMap<String, LlmSpendStore.BudgetState>();
        try (var s = c.prepareStatement(
                        """
                SELECT team_id,version,currency,daily_limit,budget_period,budget_timezone
                  FROM clever_llm_team_budget WHERE daily_limit IS NOT NULL
                """);
                var rows = s.executeQuery()) {
            while (rows.next()) {
                var budget = new LlmSpendStore.Budget(
                        rows.getLong(2),
                        LlmSpendStore.Currency.valueOf(rows.getString(3)),
                        rows.getBigDecimal(4),
                        LlmSpendStore.Period.valueOf(rows.getString(5)),
                        rows.getString(6));
                teams.put(rows.getString(1), JdbcLlmSpendStore.state(c, rows.getString(1), budget, now));
            }
        }
        var groups = new HashMap<AggregateKey, Map<ScopedKey, LlmSpendStore.ScopedBudget>>();
        try (var s = c.prepareStatement(
                        """
                SELECT scope_kind,version,currency,daily_limit,enforcement,thresholds,budget_period,budget_timezone,
                       team_id,target_key FROM clever_llm_scoped_budget WHERE daily_limit IS NOT NULL
                """);
                var rows = s.executeQuery()) {
            while (rows.next()) {
                var scope = LlmSpendStore.Scope.valueOf(rows.getString(1));
                var budget = JdbcLlmSpendStore.scoped(rows);
                var key = new ScopedKey(rows.getString(9), scope, rows.getString(10));
                var window = budget.period().window(now, budget.timezone());
                var group = new AggregateKey(key.team(), scope, budget.currency(), window);
                groups.computeIfAbsent(group, ignored -> new HashMap<>()).put(key, budget);
            }
        }
        var scoped = new HashMap<ScopedKey, LlmSpendStore.ScopedBudgetState>();
        var members = new HashMap<ScopedKey, LlmSpendStore.Totals>();
        for (var entry : groups.entrySet()) {
            loadScopedTotals(c, entry.getKey(), entry.getValue(), scoped, members, now);
        }
        var conditional = new HashMap<String, List<LlmSpendStore.ConditionalBudgetState>>();
        try (var s = c.prepareStatement(
                        "SELECT DISTINCT team_id FROM clever_llm_conditional_budget WHERE spend_limit IS NOT NULL");
                var rows = s.executeQuery()) {
            while (rows.next()) {
                String team = rows.getString(1);
                var states = new ArrayList<LlmSpendStore.ConditionalBudgetState>();
                for (var budget : JdbcLlmConditionalBudgets.list(c, team, true))
                    states.add(JdbcLlmConditionalBudgets.state(c, team, budget, now));
                conditional.put(team, states);
            }
        }
        return new JdbcLlmBudgetSnapshot(teams, scoped, conditional, members, JdbcLlmBudgetTags.snapshot(c));
    }

    // One aggregation per window, retaining only targets with a configured budget.
    private static void loadScopedTotals(
            Connection c,
            AggregateKey key,
            Map<ScopedKey, LlmSpendStore.ScopedBudget> remaining,
            Map<ScopedKey, LlmSpendStore.ScopedBudgetState> scoped,
            Map<ScopedKey, LlmSpendStore.Totals> members,
            long now)
            throws SQLException {
        var window = key.window();
        var currency = key.currency();
        String subject = JdbcLlmSpendStore.subjectColumn(key.scope());
        if ("MySQL".equals(c.getMetaData().getDatabaseProductName())) subject = "CAST(" + subject + " AS BINARY)";
        String sql = JdbcLlmSpendStore.SUMS + " AND s.currency=? AND s.admitted_ms>=? AND s.admitted_ms<?"
                + " GROUP BY s.currency," + subject;
        // The subject is selected separately to compare its stable hash in Java on both databases.
        sql = sql.replace("SELECT s.currency,", "SELECT s.currency," + subject + ",");
        try (var statement = JdbcLlmSpendStore.statement(
                        c, sql, now, now, key.team(), currency.name(), window.startsAtMs(), window.resetsAtMs());
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String id = rows.getString(2);
                if (id == null) continue;
                var target = new ScopedKey(key.team(), key.scope(), StableKeyHash.sha256(id));
                var total = new LlmSpendStore.Totals(
                        currency, rows.getBigDecimal(3), rows.getBigDecimal(4), rows.getBigDecimal(5));
                if (key.scope() == LlmSpendStore.Scope.MEMBER) {
                    members.put(target, total);
                    continue;
                }
                var budget = remaining.remove(target);
                if (budget == null) continue;
                scoped.put(
                        target,
                        new LlmSpendStore.ScopedBudgetState(budget, window.startsAtMs(), window.resetsAtMs(), total));
            }
        }
        var zero = new LlmSpendStore.Totals(currency, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        remaining.forEach((target, budget) -> scoped.put(
                target, new LlmSpendStore.ScopedBudgetState(budget, window.startsAtMs(), window.resetsAtMs(), zero)));
    }
}
