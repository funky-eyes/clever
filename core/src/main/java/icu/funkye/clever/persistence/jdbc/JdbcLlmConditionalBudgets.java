package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmResourceTags;
import icu.funkye.clever.llm.LlmSpendStore.ConditionalBudget;
import icu.funkye.clever.llm.LlmSpendStore.ConditionalBudgetState;
import icu.funkye.clever.llm.LlmSpendStore.ConditionalSelectors;
import icu.funkye.clever.llm.LlmSpendStore.ConditionalTerms;
import icu.funkye.clever.llm.LlmSpendStore.Currency;
import icu.funkye.clever.llm.LlmSpendStore.Exceeded;
import icu.funkye.clever.llm.LlmSpendStore.Period;
import icu.funkye.clever.llm.LlmSpendStore.Price;
import icu.funkye.clever.llm.LlmSpendStore.PriceRequired;
import icu.funkye.clever.llm.LlmSpendStore.Scope;
import icu.funkye.clever.llm.LlmSpendStore.Totals;
import icu.funkye.clever.llm.LlmSpendStore.Window;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.SUMS;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.lockTeam;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.union;

final class JdbcLlmConditionalBudgets {
    private static final String SELECT =
            """
            SELECT id,version,caller_id,model_id,provider_id,currency,spend_limit,budget_period,budget_timezone,
              provider_tags,account_id,account_tags,member_id
            FROM clever_llm_conditional_budget WHERE team_id=?
            """;
    private final DataSource db;

    JdbcLlmConditionalBudgets(DataSource db) {
        this.db = db;
    }

    List<ConditionalBudgetState> list(String team) throws SQLException {
        requireTeam(team);
        try (var c = db.getConnection()) {
            long now = JdbcLlmQuotaStore.now(c);
            var result = new ArrayList<ConditionalBudgetState>();
            for (var policy : list(c, team, false)) result.add(state(c, team, policy, now));
            return List.copyOf(result);
        }
    }

    ConditionalBudgetState get(String team, String id) throws SQLException {
        requireTeam(team);
        try (var c = db.getConnection()) {
            return state(c, team, get(c, team, id), JdbcLlmQuotaStore.now(c));
        }
    }

    ConditionalBudgetState create(String team, ConditionalSelectors selectors, ConditionalTerms terms)
            throws SQLException {
        var policy = new ConditionalBudget(UUID.randomUUID().toString(), 1, selectors, terms);
        var match = selectors.ids();
        return write(team, c -> {
            if (match.callerId() != null) JdbcLlmSpendStore.verifyCaller(c, team, Scope.CALLER, match.callerId());
            if (selectors.memberId() != null) verifyMember(c, team, selectors.memberId());
            try (var s = statement(c, "SELECT COUNT(*) FROM clever_llm_conditional_budget WHERE team_id=?", team);
                    var row = s.executeQuery()) {
                if (!row.next() || row.getInt(1) >= ConditionalBudget.MAX_PER_TEAM) throw new LlmRegistry.Conflict();
            }
            try (var s = statement(
                    c,
                    """
                    INSERT INTO clever_llm_conditional_budget
                      (team_id,id,version,caller_id,model_id,provider_id,currency,spend_limit,budget_period,budget_timezone,
                       provider_tags,account_id,account_tags,member_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    team,
                    policy.id(),
                    policy.version(),
                    match.callerId(),
                    match.modelId(),
                    match.providerId(),
                    terms.currency().name(),
                    terms.limit(),
                    terms.period().name(),
                    terms.timezone(),
                    LlmResourceTags.toStorage(selectors.providerTags()),
                    selectors.accountId(),
                    LlmResourceTags.toStorage(selectors.accountTags()),
                    selectors.memberId())) {
                s.executeUpdate();
            }
            return state(c, team, policy, JdbcLlmQuotaStore.now(c));
        });
    }

    ConditionalBudgetState replace(String team, String id, long version, ConditionalTerms terms) throws SQLException {
        return write(team, c -> {
            var old = get(c, team, id);
            if (old.version() != version || version == Long.MAX_VALUE) throw new LlmRegistry.Conflict();
            long now = JdbcLlmQuotaStore.now(c);
            var former = old.terms();
            if (former.currency() != terms.currency()) {
                var window = union(
                        former.period().window(now, former.timezone()),
                        terms.period().window(now, terms.timezone()));
                if (charged(c, team, old, former.currency(), window, now)
                                .charged()
                                .signum()
                        > 0) throw new LlmRegistry.Conflict();
            }
            var next = new ConditionalBudget(id, version + 1, old.selectors(), terms);
            try (var s = statement(
                    c,
                    """
                    UPDATE clever_llm_conditional_budget
                    SET version=?,currency=?,spend_limit=?,budget_period=?,budget_timezone=? WHERE team_id=? AND id=?
                    """,
                    next.version(),
                    terms.currency().name(),
                    terms.limit(),
                    terms.period().name(),
                    terms.timezone(),
                    team,
                    id)) {
                s.executeUpdate();
            }
            return state(c, team, next, now);
        });
    }

    void delete(String team, String id, long version) throws SQLException {
        write(team, c -> {
            if (get(c, team, id).version() != version) throw new LlmRegistry.Conflict();
            try (var s = statement(c, "DELETE FROM clever_llm_conditional_budget WHERE team_id=? AND id=?", team, id)) {
                s.executeUpdate();
            }
            return null;
        });
    }

    private <T> T write(String team, Mutation<T> operation) throws SQLException {
        requireTeam(team);
        try (var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                lockTeam(c, team);
                T result = operation.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static void requireTeam(String team) {
        if (team == null || team.isBlank() || team.length() > 36 || LlmRegistry.PLATFORM.equals(team))
            throw new IllegalArgumentException("A team is required for a conditional spend budget");
    }

    @FunctionalInterface
    private interface Mutation<T> {
        T run(Connection c) throws SQLException;
    }

    private static void verifyMember(Connection c, String team, String member) throws SQLException {
        try (var s = statement(
                        c, "SELECT user_id FROM clever_team_member WHERE team_id=? AND user_id=?", team, member);
                var row = s.executeQuery()) {
            if (!row.next() || !member.equals(row.getString(1))) throw new NoSuchElementException();
        }
    }

    static List<ConditionalBudget> matching(Connection c, String caller, LlmRegistry.Model model) throws SQLException {
        if (LlmRegistry.PLATFORM.equals(model.teamId())) return List.of();
        return list(c, model.teamId(), true).stream()
                .filter(policy -> policy.selectors().matches(caller, model))
                .toList();
    }

    static Exceeded exceeded(ConditionalTerms terms, long now) {
        return exceeded(terms.period(), terms.period().window(now, terms.timezone()), now);
    }

    static void checkLimit(Connection c, String team, ConditionalBudget budget, Price price, long now)
            throws SQLException {
        var terms = budget.terms();
        if (price == null || price.currency() != terms.currency()) throw PriceRequired.conditional();
        var window = terms.period().window(now, terms.timezone());
        var used = charged(c, team, budget, terms.currency(), window, now).charged();
        if (used.compareTo(terms.limit()) >= 0 || used.add(price.hold()).compareTo(terms.limit()) > 0)
            throw exceeded(terms.period(), window, now);
    }

    private static Exceeded exceeded(Period period, Window window, long now) {
        return Exceeded.conditional((window.resetsAtMs() - now + 999) / 1000, period, window.resetsAtMs());
    }

    private static ConditionalBudget get(Connection c, String team, String id) throws SQLException {
        try (var s = statement(c, SELECT + " AND id=?", team, id);
                var row = s.executeQuery()) {
            if (!row.next() || !id.equals(row.getString(1))) throw new NoSuchElementException();
            return read(row);
        }
    }

    private static List<ConditionalBudget> list(Connection c, String team, boolean activeOnly) throws SQLException {
        try (var s = statement(c, SELECT + (activeOnly ? " AND spend_limit IS NOT NULL" : "") + " ORDER BY id", team);
                var row = s.executeQuery()) {
            var result = new ArrayList<ConditionalBudget>();
            while (row.next()) result.add(read(row));
            return result;
        }
    }

    private static ConditionalBudget read(ResultSet row) throws SQLException {
        return new ConditionalBudget(
                row.getString(1),
                row.getLong(2),
                new ConditionalSelectors(
                        new LlmQuotaPolicy.Match(row.getString(3), row.getString(4), row.getString(5)),
                        LlmResourceTags.fromStorage(row.getString(10)),
                        row.getString(11),
                        LlmResourceTags.fromStorage(row.getString(12)),
                        row.getString(13)),
                new ConditionalTerms(
                        Currency.valueOf(row.getString(6)),
                        row.getBigDecimal(7),
                        Period.valueOf(row.getString(8)),
                        row.getString(9)));
    }

    private static ConditionalBudgetState state(Connection c, String team, ConditionalBudget budget, long now)
            throws SQLException {
        var terms = budget.terms();
        var window = terms.period().window(now, terms.timezone());
        return new ConditionalBudgetState(
                budget,
                window.startsAtMs(),
                window.resetsAtMs(),
                charged(c, team, budget, terms.currency(), window, now));
    }

    private static Totals charged(
            Connection c, String team, ConditionalBudget budget, Currency currency, Window window, long now)
            throws SQLException {
        var selectors = budget.selectors();
        var match = selectors.ids();
        var args = new ArrayList<Object>(
                List.of(now, now, team, currency.name(), window.startsAtMs(), window.resetsAtMs()));
        var sql = new StringBuilder(SUMS).append(" AND s.currency=? AND s.admitted_ms>=? AND s.admitted_ms<?");
        boolean mysql = "MySQL".equals(c.getMetaData().getDatabaseProductName());
        equality(sql, args, "u.caller_id", match.callerId(), mysql);
        equality(sql, args, "u.model_id", match.modelId(), mysql);
        equality(sql, args, "u.provider_id", match.providerId(), mysql);
        equality(sql, args, "u.account_id", selectors.accountId(), mysql);
        equality(sql, args, "u.member_id", selectors.memberId(), mysql);
        tags(sql, args, "clever_llm_usage_provider_tag", selectors.providerTags(), mysql);
        tags(sql, args, "clever_llm_usage_account_tag", selectors.accountTags(), mysql);
        sql.append(" GROUP BY s.currency");
        try (var s = statement(c, sql.toString(), args.toArray());
                var row = s.executeQuery()) {
            return row.next()
                    ? JdbcLlmSpendStore.totals(row)
                    : new Totals(currency, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
    }

    private static void tags(
            StringBuilder sql, List<Object> args, String table, Map<String, String> tags, boolean mysql) {
        for (var tag : tags.entrySet()) {
            sql.append(" AND EXISTS (SELECT 1 FROM ")
                    .append(table)
                    .append(" t" + " WHERE t.request_id=u.request_id AND t.attempt_no=u.attempt_no AND t.tag_key=?");
            args.add(tag.getKey());
            equality(sql, args, "t.tag_value", tag.getValue(), mysql);
            sql.append(')');
        }
    }

    private static void equality(StringBuilder sql, List<Object> args, String column, String value, boolean mysql) {
        if (value == null) return;
        sql.append(" AND ");
        if (mysql) sql.append("CAST(").append(column).append(" AS BINARY)=CAST(? AS BINARY)");
        else sql.append(column).append("=?");
        args.add(value);
    }
}
