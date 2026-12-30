package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.persistence.StableKeyHash;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;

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

    private static LlmSpendStore.BudgetState teamState(Connection c, String team, LlmSpendStore.Budget budget, long now)
            throws SQLException {
        if ("PostgreSQL".equals(c.getMetaData().getDatabaseProductName())) {
            var window = budget.period().window(now, budget.timezone());
            // Only a fully settled projection can represent the estimated/held/uncertain split.
            // Check legacy markers and the projection in one statement, against one MVCC snapshot.
            try (var s = JdbcLlmSpendStore.statement(
                            c,
                            """
                SELECT settled_amount FROM clever_llm_budget_balance
                WHERE team_id=? AND scope_kind='TEAM' AND target_key=? AND policy_version=? AND currency=?
                  AND starts_at_ms=? AND resets_at_ms=? AND pending_amount=0
                  AND NOT EXISTS (SELECT 1 FROM clever_llm_spend WHERE team_id=? AND balance_phase IN (0,1))
                  AND NOT EXISTS (SELECT 1 FROM clever_llm_spend WHERE team_id=? AND balance_phase=2
                                   AND quote_state IN ('uncertain','pending'))
                """,
                            team,
                            StableKeyHash.sha256(team),
                            budget.version(),
                            budget.currency().name(),
                            window.startsAtMs(),
                            window.resetsAtMs(),
                            team,
                            team);
                    var row = s.executeQuery()) {
                if (row.next())
                    return new LlmSpendStore.BudgetState(
                            budget,
                            window.startsAtMs(),
                            window.resetsAtMs(),
                            new LlmSpendStore.Totals(
                                    budget.currency(), row.getBigDecimal(1), BigDecimal.ZERO, BigDecimal.ZERO));
            }
        }
        return JdbcLlmSpendStore.state(c, team, budget, now);
    }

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
                teams.put(rows.getString(1), teamState(c, rows.getString(1), budget, now));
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
        if ("PostgreSQL".equals(c.getMetaData().getDatabaseProductName())) {
            loadSharedWindows(c, groups, scoped, members, now);
        } else {
            for (var entry : groups.entrySet()) {
                loadScopedTotals(c, entry.getKey(), entry.getValue(), scoped, members, now);
            }
        }
        for (var entry : groups.entrySet()) {
            var window = entry.getKey().window();
            var zero = new LlmSpendStore.Totals(
                    entry.getKey().currency(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
            entry.getValue()
                    .forEach((target, budget) -> scoped.put(
                            target,
                            new LlmSpendStore.ScopedBudgetState(
                                    budget, window.startsAtMs(), window.resetsAtMs(), zero)));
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

    private record SharedWindow(LlmSpendStore.Currency currency, LlmSpendStore.Window window) {}

    // Aggregate the ledger join once per currency and time range. Each grouping set includes
    // team_id; an identically named caller or member of another team must never share a total.
    private static void loadSharedWindows(
            Connection c,
            Map<AggregateKey, Map<ScopedKey, LlmSpendStore.ScopedBudget>> groups,
            Map<ScopedKey, LlmSpendStore.ScopedBudgetState> scoped,
            Map<ScopedKey, LlmSpendStore.Totals> members,
            long now)
            throws SQLException {
        var windows = new HashMap<SharedWindow, Map<String, EnumSet<LlmSpendStore.Scope>>>();
        for (var key : groups.keySet()) {
            windows.computeIfAbsent(new SharedWindow(key.currency(), key.window()), ignored -> new TreeMap<>())
                    .computeIfAbsent(key.team(), ignored -> EnumSet.noneOf(LlmSpendStore.Scope.class))
                    .add(key.scope());
        }
        for (var entry : windows.entrySet()) {
            var key = entry.getKey();
            var teams = List.copyOf(entry.getValue().keySet());
            var window = key.window();
            for (int start = 0; start < teams.size(); start += 256) {
                var chunk = teams.subList(start, Math.min(start + 256, teams.size()));
                var scopes = EnumSet.noneOf(LlmSpendStore.Scope.class);
                for (String team : chunk) scopes.addAll(entry.getValue().get(team));
                String sql = sharedTotalsSql(scopes, chunk.size());
                var args = new ArrayList<Object>();
                args.add(now);
                args.add(now);
                args.addAll(chunk);
                java.util.Collections.addAll(args, key.currency().name(), window.startsAtMs(), window.resetsAtMs());
                try (var statement = JdbcLlmSpendStore.statement(c, sql, args.toArray());
                        var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        var scope = LlmSpendStore.Scope.valueOf(rows.getString(3));
                        var group = new AggregateKey(rows.getString(2), scope, key.currency(), window);
                        var budgets = groups.get(group);
                        if (budgets != null) putTotal(rows, 4, group, budgets, scoped, members);
                    }
                }
            }
        }
    }

    // Only enum names and known column expressions enter the query. GROUPING distinguishes
    // a missing member ID from a column omitted by a different grouping set.
    private static String sharedTotalsSql(EnumSet<LlmSpendStore.Scope> scopes, int teamCount) {
        var kind = new StringBuilder("CASE ");
        var subjects = new StringJoiner(",", "COALESCE(", ")");
        var sets = new StringJoiner(",", "GROUPING SETS (", ")");
        for (var scope : scopes) {
            String column = JdbcLlmSpendStore.subjectColumn(scope);
            kind.append("WHEN GROUPING(")
                    .append(column)
                    .append(")=0 THEN '")
                    .append(scope.name())
                    .append("' ");
            subjects.add(column);
            sets.add("(" + column + ")");
        }
        String select = "SELECT s.currency,s.team_id," + kind + "END," + subjects + ",";
        return JdbcLlmSpendStore.SCOPED_SUMS.replace("SELECT s.currency,", select)
                + " IN (" + String.join(",", java.util.Collections.nCopies(teamCount, "?")) + ")"
                + " AND s.currency=? AND s.admitted_ms>=? AND s.admitted_ms<?"
                + " GROUP BY s.currency,s.team_id," + sets;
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
            while (rows.next()) putTotal(rows, 2, key, remaining, scoped, members);
        }
    }

    private static void putTotal(
            java.sql.ResultSet rows,
            int column,
            AggregateKey key,
            Map<ScopedKey, LlmSpendStore.ScopedBudget> remaining,
            Map<ScopedKey, LlmSpendStore.ScopedBudgetState> scoped,
            Map<ScopedKey, LlmSpendStore.Totals> members)
            throws SQLException {
        String id = rows.getString(column);
        if (id == null) return;
        var target = new ScopedKey(key.team(), key.scope(), StableKeyHash.sha256(id));
        var total = new LlmSpendStore.Totals(
                key.currency(),
                rows.getBigDecimal(column + 1),
                rows.getBigDecimal(column + 2),
                rows.getBigDecimal(column + 3));
        if (key.scope() == LlmSpendStore.Scope.MEMBER) {
            members.put(target, total);
            return;
        }
        var budget = remaining.remove(target);
        if (budget == null) return;
        var window = key.window();
        scoped.put(
                target, new LlmSpendStore.ScopedBudgetState(budget, window.startsAtMs(), window.resetsAtMs(), total));
    }
}
