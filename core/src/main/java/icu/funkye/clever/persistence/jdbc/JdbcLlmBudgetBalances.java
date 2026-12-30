package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore.Currency;
import icu.funkye.clever.llm.LlmSpendStore.Scope;
import icu.funkye.clever.llm.LlmSpendStore.Totals;
import icu.funkye.clever.llm.LlmSpendStore.Window;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.StableKeyHash;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;

/**
 * One rebuildable projection per blocking policy and concrete subject. Both admission and settlement
 * hold the corresponding budget locks. Spend, usage, quota and balance writes commit or roll back together.
 * Reports and warning thresholds always consult the ledger.
 */
final class JdbcLlmBudgetBalances {
    // A hold remains chargeable after expiry. Reading as of the beginning of time separates all pending
    // holds (including expired ones) from terminal estimates and terminal unknown outcomes.
    static final long BEFORE_HOLDS = Long.MIN_VALUE;
    static final String CONDITIONAL = "CONDITIONAL";
    static final String TEAM = "TEAM";
    private static final String KEY = " WHERE team_id=? AND scope_kind=? AND target_key=?";
    private static final String WINDOW =
            KEY + " AND policy_version=? AND currency=? AND starts_at_ms=? AND resets_at_ms=?";
    private final Connection c;
    private final String team;
    private Boolean tracked;

    JdbcLlmBudgetBalances(Connection c, String team) {
        this.c = c;
        this.team = team;
    }

    @FunctionalInterface
    interface Ledger {
        Totals read() throws SQLException;
    }

    // A pre-migration writer either omits balance_phase on insert (0) or leaves an old pending marker (1)
    // when settling. A committed bypass disables all balance reads in the team until a coordinated rebuild.
    private static final String UNTRACKED =
            """
            SELECT 1 FROM clever_llm_spend WHERE team_id=? AND balance_phase=0
            UNION ALL
            SELECT 1 FROM clever_llm_spend WHERE team_id=? AND balance_phase=1 AND quote_state<'pending'
            UNION ALL
            SELECT 1 FROM clever_llm_spend WHERE team_id=? AND balance_phase=1 AND quote_state>'pending'
            LIMIT 1
            """;

    // Fold the first marker probe into the write. Once checked, the same transaction holds all
    // overlapping budget locks and the team fence until the entire reservation commits or rolls back.
    private String guard(List<Object> args) {
        if (Boolean.TRUE.equals(tracked)) return "";
        args.addAll(List.of(team, team, team));
        return " AND NOT EXISTS (" + UNTRACKED + ")";
    }

    private boolean tracked() throws SQLException {
        if (tracked == null) {
            try (var s = statement(c, UNTRACKED, team, team, team);
                    var row = s.executeQuery()) {
                tracked = !row.next();
            }
        }
        return tracked;
    }

    boolean reserve(
            String scope,
            String subject,
            long version,
            Currency currency,
            Window window,
            BigDecimal limit,
            BigDecimal hold,
            Ledger ledger)
            throws SQLException {
        return reserve(scope, subject, version, currency, window, limit, hold, ledger, false);
    }

    boolean reserve(
            String scope,
            String subject,
            long version,
            Currency currency,
            Window window,
            BigDecimal limit,
            BigDecimal hold,
            Ledger ledger,
            boolean allowAtLimit)
            throws SQLException {
        var target = StableKeyHash.sha256(subject);
        long start = window.startsAtMs(), end = window.resetsAtMs();
        if (!Boolean.FALSE.equals(tracked)) {
            var args = new ArrayList<Object>(
                    List.of(hold, team, scope, target, version, currency.name(), start, end, limit, hold, limit));
            try (var s = statement(
                    c,
                    "UPDATE clever_llm_budget_balance SET pending_amount=pending_amount+?" + WINDOW
                            + " AND settled_amount+pending_amount" + (allowAtLimit ? "<=?" : "<?")
                            + " AND settled_amount+pending_amount+?<=?" + guard(args),
                    args.toArray())) {
                if (s.executeUpdate() == 1) {
                    tracked = true;
                    return true;
                }
            }
        }
        if (!tracked()) return fits(ledger.read().charged(), limit, hold, allowAtLimit);
        // A full balance is a warm denial, not a cache miss. MySQL may report zero for a zero-cost update.
        try (var s = statement(
                        c,
                        "SELECT settled_amount+pending_amount FROM clever_llm_budget_balance" + WINDOW,
                        team,
                        scope,
                        target,
                        version,
                        currency.name(),
                        start,
                        end);
                var row = s.executeQuery()) {
            if (row.next()) return hold.signum() == 0 && fits(row.getBigDecimal(1), limit, hold, allowAtLimit);
        }
        var totals = ledger.read();
        if (!fits(totals.charged(), limit, hold, allowAtLimit)) return false;
        try (var s = statement(c, "DELETE FROM clever_llm_budget_balance" + KEY, team, scope, target)) {
            s.executeUpdate();
        }
        try (var s = statement(
                c,
                """
                INSERT INTO clever_llm_budget_balance
                  (team_id,scope_kind,target_key,policy_version,currency,starts_at_ms,resets_at_ms,settled_amount,pending_amount)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,
                team,
                scope,
                target,
                version,
                currency.name(),
                start,
                end,
                totals.estimated().add(totals.uncertain()),
                totals.held().add(hold))) {
            if (s.executeUpdate() != 1) throw new SQLException("Could not backfill LLM budget balance");
        }
        return true;
    }

    private static boolean fits(BigDecimal used, BigDecimal limit, BigDecimal hold, boolean allowAtLimit) {
        return (allowAtLimit || used.compareTo(limit) < 0) && used.add(hold).compareTo(limit) <= 0;
    }

    // A deferred quote belongs to an already-dispatched request. Invalidate under the exclusive team
    // lock so a delayed local-mode journal write can never leave an earlier database-mode balance usable.
    static void invalidate(Connection c, String team) throws SQLException {
        if (LlmRegistry.PLATFORM.equals(team)) return;
        JdbcLlmSpendStore.lockTeam(c, team);
        try (var s = statement(c, "DELETE FROM clever_llm_budget_balance WHERE team_id=?", team)) {
            s.executeUpdate();
        }
    }

    static void discard(Connection c, String team, String scope, String subject) throws SQLException {
        String sql = "DELETE FROM clever_llm_budget_balance";
        // Policy changes already hold the exclusive team lock. A writer from before migration 51
        // could have affected any subject, so discard every projection before adopting its quotes.
        if (!new JdbcLlmBudgetBalances(c, team).tracked()) {
            try (var delete = statement(c, sql + " WHERE team_id=?", team);
                    var adopt = statement(
                            c,
                            """
                     UPDATE clever_llm_spend SET balance_phase=CASE WHEN quote_state='pending' THEN 1 ELSE 2 END
                     WHERE team_id=? AND (balance_phase=0 OR (balance_phase=1 AND quote_state<>'pending'))
                     """,
                            team)) {
                delete.executeUpdate();
                adopt.executeUpdate();
            }
            return;
        }
        try (var s = Scope.MEMBER.name().equals(scope)
                ? statement(c, sql + " WHERE team_id=? AND scope_kind=?", team, scope)
                : statement(c, sql + KEY, team, scope, StableKeyHash.sha256(subject))) {
            s.executeUpdate();
        }
    }

    void settle(
            LlmUsageStore.Key key,
            String caller,
            String provider,
            String member,
            long admitted,
            Currency currency,
            BigDecimal hold,
            BigDecimal terminal,
            boolean mayHaveConditional)
            throws SQLException {
        settle(key, caller, provider, member, admitted, currency, hold, terminal, mayHaveConditional, null);
    }

    record SpendUpdate(String state, BigDecimal estimated) {}

    void settle(
            LlmUsageStore.Key key,
            String caller,
            String provider,
            String member,
            long admitted,
            Currency currency,
            BigDecimal hold,
            BigDecimal terminal,
            boolean mayHaveConditional,
            SpendUpdate spend)
            throws SQLException {
        if (LlmRegistry.PLATFORM.equals(team)) return;
        var args = new ArrayList<Object>(List.of(
                admitted,
                admitted,
                terminal,
                admitted,
                admitted,
                hold,
                team,
                currency.name(),
                StableKeyHash.sha256(caller),
                StableKeyHash.sha256(provider)));
        // A calendar rollover or a backdated settlement must not consume a new window's reservation.
        // Mark an out-of-window projection cold so its next use rechecks the authoritative ledger.
        StringBuilder sql = new StringBuilder(
                """
                UPDATE clever_llm_budget_balance
                SET policy_version=CASE WHEN starts_at_ms<=? AND resets_at_ms>? THEN policy_version ELSE 0 END,
                    settled_amount=settled_amount+?,
                    pending_amount=CASE WHEN starts_at_ms<=? AND resets_at_ms>? THEN pending_amount-? ELSE 0 END
                WHERE team_id=? AND currency=? AND policy_version<>0
                  AND (scope_kind='TEAM' OR (scope_kind='CALLER' AND target_key=?) OR (scope_kind='PROVIDER' AND target_key=?)
                """);
        if (member != null) {
            sql.append(" OR (scope_kind='MEMBER' AND target_key=?)");
            args.add(StableKeyHash.sha256(member));
        }
        if (mayHaveConditional) {
            for (var policy : JdbcLlmConditionalBudgets.list(c, team, true)) {
                if (policy.terms().currency() != currency || !JdbcLlmConditionalBudgets.matches(c, key, policy))
                    continue;
                sql.append(" OR (scope_kind='CONDITIONAL' AND target_key=?)");
                args.add(StableKeyHash.sha256(policy.id()));
            }
        }
        sql.append(")").append(guard(args));
        if (spend != null) {
            // Keep two sequential statements: the marker guard must observe the quote update.
            sql.insert(0, JdbcLlmSpendStore.UPDATE_QUOTE + "; ");
            args.addAll(0, java.util.Arrays.asList(spend.state(), spend.estimated(), key.requestId(), key.attempt()));
        }
        try (var s = statement(c, sql.toString(), args.toArray())) {
            if (spend == null) {
                s.executeUpdate();
                return;
            }
            if (s.execute() || s.getUpdateCount() != 1) throw new SQLException("Invalid LLM spend update result");
            // A cold or untracked projection legitimately updates zero rows. A missing result is -1.
            if (s.getMoreResults() || s.getUpdateCount() < 0)
                throw new SQLException("Missing LLM balance update result");
        }
    }
}
