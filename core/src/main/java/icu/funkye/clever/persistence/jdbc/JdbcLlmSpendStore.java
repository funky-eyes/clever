package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.StableKeyHash;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class JdbcLlmSpendStore implements LlmSpendStore {
    private static final long DAY = 86_400_000;
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final String PRICING =
            """
            SELECT version,currency,input_rate,cached_rate,output_rate,hold_amount
            FROM clever_llm_price WHERE provider_id=? AND model_key=?
            """;
    private static final String BUDGET =
            """
            SELECT version,currency,daily_limit FROM clever_llm_team_budget WHERE team_id=?
            """;
    private static final String SUMS =
            """
            SELECT s.currency,
              SUM(CASE WHEN s.quote_state='estimated' THEN s.estimated_amount ELSE 0 END),
              SUM(CASE WHEN s.quote_state='pending' AND s.hold_until>? THEN s.hold_amount ELSE 0 END),
              SUM(CASE WHEN s.quote_state='uncertain' OR (s.quote_state='pending' AND s.hold_until<=?)
                       THEN s.hold_amount ELSE 0 END)
            FROM clever_llm_usage u JOIN clever_llm_spend s
              ON u.request_id=s.request_id AND u.attempt_no=s.attempt_no
            WHERE s.team_id=?
            """;
    private final DataSource db;

    JdbcLlmSpendStore(DataSource db) {
        this.db = db;
    }

    @Override
    public Pricing pricing(String provider, String model) throws SQLException {
        try (var c = db.getConnection()) {
            return pricing(c, provider, StableKeyHash.sha256(model), false);
        }
    }

    @Override
    public Pricing replacePricing(String provider, String model, long version, Price price) throws SQLException {
        String modelKey = StableKeyHash.sha256(model);
        try (var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                var old = pricing(c, provider, modelKey, true);
                if (old.version() != version) throw new LlmRegistry.Conflict();
                String sql = version == 0
                        ? """
                        INSERT INTO clever_llm_price
                          (version,currency,input_rate,cached_rate,output_rate,hold_amount,provider_id,model_key)
                        VALUES (?,?,?,?,?,?,?,?)
                        """
                        : """
                        UPDATE clever_llm_price SET version=?,currency=?,input_rate=?,cached_rate=?,output_rate=?,hold_amount=?
                        WHERE provider_id=? AND model_key=?
                        """;
                try (var s = statement(
                        c,
                        sql,
                        version + 1,
                        price == null ? null : price.currency().name(),
                        price == null ? null : price.input(),
                        price == null ? null : price.cachedInput(),
                        price == null ? null : price.output(),
                        price == null ? null : price.hold(),
                        provider,
                        modelKey)) {
                    s.executeUpdate();
                }
                c.commit();
                return new Pricing(version + 1, price);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql && JdbcLlmQuotaStore.duplicate(sql)) throw new LlmRegistry.Conflict();
                throw e;
            }
        }
    }

    @Override
    public BudgetState budget(String team) throws SQLException {
        try (var c = db.getConnection()) {
            return state(c, team, budget(c, team, false), JdbcLlmQuotaStore.now(c));
        }
    }

    @Override
    public BudgetState replaceBudget(String team, Budget requested) throws SQLException {
        try (var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                var old = budget(c, team, true);
                if (old.version() != requested.version()) throw new LlmRegistry.Conflict();
                long now = JdbcLlmQuotaStore.now(c);
                if (old.version() > 0
                        && old.currency() != requested.currency()
                        && period(c, team, old.currency(), now).charged().signum() > 0)
                    throw new LlmRegistry.Conflict();
                var next = new Budget(old.version() + 1, requested.currency(), requested.dailyLimit());
                String sql = old.version() == 0
                        ? """
                        INSERT INTO clever_llm_team_budget (version,currency,daily_limit,team_id) VALUES (?,?,?,?)
                        """
                        : """
                        UPDATE clever_llm_team_budget SET version=?,currency=?,daily_limit=? WHERE team_id=?
                        """;
                try (var s = statement(c, sql, next.version(), next.currency().name(), next.dailyLimit(), team)) {
                    s.executeUpdate();
                }
                var result = state(c, team, next, now);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql && JdbcLlmQuotaStore.duplicate(sql)) throw new LlmRegistry.Conflict();
                throw e;
            }
        }
    }

    @Override
    public List<Totals> totals(String team, String caller, String model, String provider) throws SQLException {
        StringBuilder sql = new StringBuilder(SUMS);
        try (var c = db.getConnection()) {
            long now = JdbcLlmQuotaStore.now(c);
            var args = new ArrayList<Object>(List.of(now, now, team));
            if (caller != null) {
                sql.append(" AND u.caller_id=?");
                args.add(caller);
            }
            if (model != null) {
                sql.append(" AND u.model_id=?");
                args.add(model);
            }
            if (provider != null) {
                sql.append(" AND u.provider_id=?");
                args.add(provider);
            }
            sql.append(" GROUP BY s.currency ORDER BY s.currency");
            try (var s = statement(c, sql.toString(), args.toArray());
                    var rows = s.executeQuery()) {
                var totals = new ArrayList<Totals>();
                while (rows.next()) totals.add(totals(rows));
                return totals;
            }
        }
    }

    static void reserve(
            Connection c, LlmUsageStore.Key key, LlmRegistry.Model model, long leaseMillis, Long expectedPriceVersion)
            throws SQLException {
        String team = model.teamId();
        var budget = budget(c, team, true);
        var pricing = pricing(c, model.providerId(), StableKeyHash.sha256(model.providerModel()), false);
        var price = pricing.price();
        if (expectedPriceVersion != null && (price == null || pricing.version() != expectedPriceVersion))
            throw new PriceChanged();
        long now = JdbcLlmQuotaStore.now(c);
        if (budget.dailyLimit() != null) {
            if (price == null || price.currency() != budget.currency()) throw new PriceRequired();
            var charged = period(c, team, budget.currency(), now).charged();
            if (charged.add(price.hold()).compareTo(budget.dailyLimit()) > 0)
                throw new Exceeded((dayStart(now) + DAY - now + 999) / 1000);
        }
        if (price == null) return;
        try (var s = statement(
                c,
                """
                INSERT INTO clever_llm_spend
                  (request_id,attempt_no,team_id,price_version,currency,input_rate,cached_rate,output_rate,hold_amount,
                   admitted_ms,hold_until,quote_state)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,'pending')
                """,
                key.requestId(),
                key.attempt(),
                team,
                pricing.version(),
                price.currency().name(),
                price.input(),
                price.cachedInput(),
                price.output(),
                price.hold(),
                now,
                Math.addExact(now, leaseMillis))) {
            s.executeUpdate();
        }
    }

    static void settle(Connection c, LlmUsageStore.Key key, LlmUsageStore.Counts counts, boolean refundable)
            throws SQLException {
        Price price;
        String team;
        boolean unsupportedPricing;
        try (var s = statement(
                        c,
                        """
                SELECT s.currency,s.input_rate,s.cached_rate,s.output_rate,s.hold_amount,u.team_id,u.route_kind
                FROM clever_llm_spend s JOIN clever_llm_usage u
                  ON s.request_id=u.request_id AND s.attempt_no=u.attempt_no
                WHERE s.request_id=? AND s.attempt_no=? AND s.quote_state='pending'
                """,
                        key.requestId(),
                        key.attempt());
                var r = s.executeQuery()) {
            if (!r.next()) return;
            price = readPrice(r, 1);
            team = r.getString(6);
            unsupportedPricing = switch (r.getString(7)) {
                case "IMAGE_GENERATION", "IMAGE_EDITING", "TRANSCRIPTION", "TRANSLATION" -> true;
                case null, default -> false;
            };
        }
        // Use the same per-team lock as admission. The usage row is already fenced in this transaction.
        budget(c, team, true);
        // Media can have modality-specific prices. Keep the hold until there is a supported price basis.
        boolean known = !unsupportedPricing
                && counts != null
                && counts.input() >= 0
                && counts.output() >= 0
                && (counts.cached() == null || counts.cached() >= 0 && counts.cached() <= counts.input());
        String state = known ? "estimated" : refundable ? "refunded" : "uncertain";
        try (var s = statement(
                c,
                """
                UPDATE clever_llm_spend SET quote_state=?,estimated_amount=? WHERE request_id=? AND attempt_no=?
                """,
                state,
                known ? price.estimate(counts) : null,
                key.requestId(),
                key.attempt())) {
            s.executeUpdate();
        }
    }

    static Pricing pricing(Connection c, String provider, String modelKey, boolean lock) throws SQLException {
        try (var s = statement(c, lock ? PRICING + " FOR UPDATE" : PRICING, provider, modelKey);
                var r = s.executeQuery()) {
            return r.next() ? new Pricing(r.getLong(1), readPrice(r, 2)) : new Pricing(0, null);
        }
    }

    private static Price readPrice(ResultSet r, int start) throws SQLException {
        String currency = r.getString(start);
        return currency == null
                ? null
                : new Price(
                        Currency.valueOf(currency),
                        r.getBigDecimal(start + 1),
                        r.getBigDecimal(start + 2),
                        r.getBigDecimal(start + 3),
                        r.getBigDecimal(start + 4));
    }

    private static Budget budget(Connection c, String team, boolean lock) throws SQLException {
        if (LlmRegistry.PLATFORM.equals(team)) return new Budget(0, Currency.USD, null);
        try (var s = statement(c, lock ? BUDGET + " FOR UPDATE" : BUDGET, team);
                var r = s.executeQuery()) {
            return r.next()
                    ? new Budget(r.getLong(1), Currency.valueOf(r.getString(2)), r.getBigDecimal(3))
                    : new Budget(0, Currency.USD, null);
        }
    }

    private static long dayStart(long now) {
        return Math.floorDiv(now, DAY) * DAY;
    }

    private static BudgetState state(Connection c, String team, Budget budget, long now) throws SQLException {
        long start = dayStart(now);
        return new BudgetState(budget, start, start + DAY, period(c, team, budget.currency(), now));
    }

    private static Totals period(Connection c, String team, Currency currency, long now) throws SQLException {
        try (var s = statement(
                        c,
                        SUMS + " AND s.currency=? AND s.admitted_ms>=? AND s.admitted_ms<? GROUP BY s.currency",
                        now,
                        now,
                        team,
                        currency.name(),
                        dayStart(now),
                        dayStart(now) + DAY);
                var r = s.executeQuery()) {
            return r.next() ? totals(r) : new Totals(currency, ZERO, ZERO, ZERO);
        }
    }

    private static Totals totals(ResultSet r) throws SQLException {
        return new Totals(Currency.valueOf(r.getString(1)), r.getBigDecimal(2), r.getBigDecimal(3), r.getBigDecimal(4));
    }

    private static PreparedStatement statement(Connection c, String sql, Object... values) throws SQLException {
        var result = c.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) result.setObject(i + 1, values[i]);
            return result;
        } catch (SQLException e) {
            result.close();
            throw e;
        }
    }
}
