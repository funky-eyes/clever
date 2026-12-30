package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.StableKeyHash;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Collectors;

final class JdbcLlmSpendStore implements LlmSpendStore {
    static final long DAY = 86_400_000;
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final ScopedBudget EMPTY_SCOPED =
            new ScopedBudget(0, Currency.USD, null, Enforcement.BLOCK, List.of());
    private static final String SCOPED_BUDGET =
            """
            SELECT scope_kind,version,currency,daily_limit,enforcement,thresholds,budget_period,budget_timezone
            FROM clever_llm_scoped_budget WHERE team_id=?
            """;
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final String PRICING =
            """
            SELECT version,currency,input_rate,cached_rate,output_rate,hold_amount,audio_rate
            FROM clever_llm_price WHERE provider_id=? AND model_key=?
            """;
    private static final String BUDGET_COLUMNS =
            """
            SELECT version,currency,daily_limit,budget_period,budget_timezone,posted_start_ms,posted_end_ms,
                   CASE WHEN posted_version=version AND posted_currency=currency THEN posted_amount END
            """;
    private static final String BUDGET = BUDGET_COLUMNS + "FROM clever_llm_team_budget WHERE team_id=?";
    // The preceding team fence stabilizes policy membership. Only read terms and the posted subtotal from
    // the locked row itself. A balance or ledger subquery here could be stale after a lock wait.
    private static final String LOCKED_BUDGET = BUDGET_COLUMNS
            + """
              , EXISTS(SELECT 1 FROM clever_llm_scoped_budget s WHERE s.team_id=b.team_id AND s.daily_limit IS NOT NULL)
              , EXISTS(SELECT 1 FROM clever_llm_conditional_budget a WHERE a.team_id=b.team_id AND a.spend_limit IS NOT NULL)
              %s
            FROM clever_llm_team_budget b WHERE b.team_id=? AND b.daily_limit IS NOT NULL FOR UPDATE
            """;
    // Tag writers also hold the exclusive team fence. Include cleared rows in the probe to avoid
    // scanning an entire team's history. A positive result just selects the usual five subject keys.
    private static final String ADMISSION_BUDGET =
            LOCKED_BUDGET.formatted(", EXISTS(SELECT 1 FROM clever_llm_budget_tags t WHERE t.team_id=b.team_id)");
    private static final String SETTLEMENT_BUDGET = LOCKED_BUDGET.formatted("");
    private static final String AMOUNTS =
            """
            SELECT s.currency,
              SUM(CASE WHEN s.quote_state='estimated' THEN s.estimated_amount ELSE 0 END),
              SUM(CASE WHEN s.quote_state='pending' AND s.hold_until>? THEN s.hold_amount ELSE 0 END),
              SUM(CASE WHEN s.quote_state='uncertain' OR (s.quote_state='pending' AND s.hold_until<=?)
                       THEN s.hold_amount ELSE 0 END)
            """;
    // The spend row already identifies the team. Avoid joining every charge to usage while holding admission locks.
    private static final String TEAM_SUMS = AMOUNTS + "FROM clever_llm_spend s WHERE s.team_id=?";
    static final String SCOPED_SUMS = AMOUNTS
            + """
            FROM clever_llm_usage u JOIN clever_llm_spend s
              ON u.request_id=s.request_id AND u.attempt_no=s.attempt_no
            WHERE s.team_id""";
    static final String SUMS = SCOPED_SUMS + "=?";
    private final DataSource db;
    private final JdbcLlmConditionalBudgets conditional;

    JdbcLlmSpendStore(DataSource db) {
        this.db = db;
        this.conditional = new JdbcLlmConditionalBudgets(db);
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
                          (version,currency,input_rate,cached_rate,output_rate,hold_amount,audio_rate,provider_id,model_key)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """
                        : """
                        UPDATE clever_llm_price
                        SET version=?,currency=?,input_rate=?,cached_rate=?,output_rate=?,hold_amount=?,audio_rate=?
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
                        price == null ? null : price.audioPerSecond(),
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
            return state(c, team, budget(c, team), JdbcLlmQuotaStore.now(c));
        }
    }

    @Override
    public BudgetState replaceBudget(String team, Budget requested) throws SQLException {
        try (var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                lockTeam(c, team);
                var old = budget(c, team);
                if (old.version() != requested.version()) throw new LlmRegistry.Conflict();
                long now = JdbcLlmQuotaStore.now(c);
                if (old.version() > 0 && old.currency() != requested.currency()) {
                    var window = union(
                            old.period().window(now, old.timezone()),
                            requested.period().window(now, requested.timezone()));
                    if (period(c, team, old.currency(), now, window).charged().signum() > 0)
                        throw new LlmRegistry.Conflict();
                }
                var next = new Budget(
                        old.version() + 1,
                        requested.currency(),
                        requested.limit(),
                        requested.period(),
                        requested.timezone());
                String sql = old.version() == 0
                        ? """
                        INSERT INTO clever_llm_team_budget
                          (version,currency,daily_limit,budget_period,budget_timezone,team_id)
                        VALUES (?,?,?,?,?,?)
                        """
                        : """
                        UPDATE clever_llm_team_budget
                        SET version=?,currency=?,daily_limit=?,budget_period=?,budget_timezone=? WHERE team_id=?
                        """;
                try (var s = statement(
                        c,
                        sql,
                        next.version(),
                        next.currency().name(),
                        next.limit(),
                        next.period().name(),
                        next.timezone(),
                        team)) {
                    s.executeUpdate();
                }
                JdbcLlmBudgetBalances.discard(c, team, JdbcLlmBudgetBalances.TEAM, team);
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
    public ScopedBudgetState scopedBudget(String team, Scope scope, String subject) throws SQLException {
        validateTarget(team, scope, subject);
        try (var c = db.getConnection()) {
            verifyCaller(c, team, scope, subject);
            long now = JdbcLlmQuotaStore.now(c);
            return scopedState(c, team, scope, subject, scoped(c, team, scope, subject), now);
        }
    }

    @Override
    public ScopedBudgetState replaceScopedBudget(String team, Scope scope, String subject, ScopedBudget requested)
            throws SQLException {
        validateTarget(team, scope, subject);
        if (scope == Scope.MEMBER
                && (requested.enforcement() != Enforcement.BLOCK
                        || !requested.thresholds().isEmpty()))
            throw new IllegalArgumentException("Invalid member enforcement");
        try (var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                lockTeam(c, team);
                verifyCaller(c, team, scope, subject);
                var old = scoped(c, team, scope, subject);
                if (old.version() != requested.version() || old.version() == Long.MAX_VALUE)
                    throw new LlmRegistry.Conflict();
                long now = JdbcLlmQuotaStore.now(c);
                if (old.version() > 0 && old.currency() != requested.currency()) {
                    var window = union(
                            old.period().window(now, old.timezone()),
                            requested.period().window(now, requested.timezone()));
                    if (scopedPeriod(
                                            c,
                                            team,
                                            scope,
                                            scope == Scope.MEMBER ? null : subject,
                                            old.currency(),
                                            now,
                                            window,
                                            false)
                                    .charged()
                                    .signum()
                            > 0) throw new LlmRegistry.Conflict();
                }
                var next = new ScopedBudget(
                        old.version() + 1,
                        requested.currency(),
                        requested.limit(),
                        requested.enforcement(),
                        requested.thresholds(),
                        requested.period(),
                        requested.timezone());
                String sql = old.version() == 0
                        ? """
                        INSERT INTO clever_llm_scoped_budget
                          (version,currency,daily_limit,enforcement,thresholds,budget_period,budget_timezone,
                           team_id,scope_kind,target_key)
                        VALUES (?,?,?,?,?,?,?,?,?,?)
                        """
                        : """
                        UPDATE clever_llm_scoped_budget
                        SET version=?,currency=?,daily_limit=?,enforcement=?,thresholds=?,budget_period=?,budget_timezone=?
                        WHERE team_id=? AND scope_kind=? AND target_key=?
                        """;
                try (var s = statement(
                        c,
                        sql,
                        next.version(),
                        next.currency().name(),
                        next.limit(),
                        next.enforcement().name(),
                        next.thresholds().stream().map(String::valueOf).collect(Collectors.joining(",")),
                        next.period().name(),
                        next.timezone(),
                        team,
                        scope.name(),
                        StableKeyHash.sha256(subject))) {
                    s.executeUpdate();
                }
                JdbcLlmBudgetBalances.discard(c, team, scope.name(), subject);
                var result = scopedState(c, team, scope, subject, next, now);
                recordThresholds(c, team, new ScopedMatch(scope, subject, next), now, now);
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
    public LlmBudgetTags.Assignment budgetTags(LlmBudgetTags.Key key) throws SQLException {
        return conditional.assignment(key, null);
    }

    @Override
    public LlmBudgetTags.Assignment replaceBudgetTags(LlmBudgetTags.Key key, LlmBudgetTags.Assignment requested)
            throws SQLException {
        return conditional.assignment(key, requested);
    }

    @Override
    public List<ConditionalBudgetState> conditionalBudgets(String team) throws SQLException {
        return conditional.list(team);
    }

    @Override
    public ConditionalBudgetState conditionalBudget(String team, String id) throws SQLException {
        return conditional.get(team, id);
    }

    @Override
    public ConditionalBudgetState createConditionalBudget(
            String team, LlmQuotaPolicy.Match match, Map<String, String> providerTags, ConditionalTerms terms)
            throws SQLException {
        return createConditionalBudget(
                team, new ConditionalSelectors(match, providerTags, null, Map.of(), null), terms);
    }

    @Override
    public ConditionalBudgetState createConditionalBudget(
            String team, ConditionalSelectors selectors, ConditionalTerms terms) throws SQLException {
        return conditional.create(team, selectors, terms);
    }

    @Override
    public ConditionalBudgetState replaceConditionalBudget(String team, String id, long version, ConditionalTerms terms)
            throws SQLException {
        return conditional.replace(team, id, version, terms);
    }

    @Override
    public void deleteConditionalBudget(String team, String id, long version) throws SQLException {
        conditional.delete(team, id, version);
    }

    @Override
    public List<Alert> alerts(String team, int limit) throws SQLException {
        return JdbcLlmBudgetAlerts.history(db, team, limit);
    }

    @Override
    public List<Alert> claimPendingAlerts(int limit, long leaseMillis) throws SQLException {
        return JdbcLlmBudgetAlerts.claim(db, limit, leaseMillis);
    }

    @Override
    public boolean completeAlert(String id, int attempt, boolean delivered) throws SQLException {
        return JdbcLlmBudgetAlerts.complete(db, id, attempt, delivered);
    }

    private static void validateTarget(String team, Scope scope, String subject) {
        if (team == null
                || team.isBlank()
                || team.length() > 36
                || LlmRegistry.PLATFORM.equals(team)
                || scope == null
                || subject == null
                || subject.isBlank()
                || scope == Scope.MEMBER && !team.equals(subject)
                || subject.length() > (scope == Scope.CALLER ? 64 : 36)
                || subject.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid budget scope or target");
    }

    static void verifyCaller(Connection c, String team, Scope scope, String subject) throws SQLException {
        if (scope != Scope.CALLER) return;
        try (var s = statement(c, "SELECT jti,teams_json,permissions_json FROM clever_api_token WHERE jti=?", subject);
                var row = s.executeQuery()) {
            if (!row.next() || !subject.equals(row.getString(1)) || row.getString(2) == null)
                throw new NoSuchElementException();
            var teams = JSON.readTree(row.getString(2));
            var permissions = JSON.readTree(row.getString(3));
            if (!teams.isArray()
                    || teams.size() != 1
                    || !team.equals(teams.get(0).textValue())
                    || !permissions.isArray()) throw new NoSuchElementException();
            for (var permission : permissions) {
                if ("llm.invoke".equals(permission.textValue()) || "*".equals(permission.textValue())) return;
            }
            throw new NoSuchElementException();
        }
    }

    static void lockTeam(Connection c, String team) throws SQLException {
        lockTeam(c, team, false);
    }

    private static final String TEAM_SHARE = "SELECT id FROM clever_team WHERE id=? FOR SHARE";

    private static void lockTeam(Connection c, String team, boolean shared) throws SQLException {
        if (LlmRegistry.PLATFORM.equals(team)) return;
        String sql = shared ? TEAM_SHARE : "SELECT id FROM clever_team WHERE id=? FOR UPDATE";
        try (var s = statement(c, sql, team);
                var row = s.executeQuery()) {
            requireLockedTeam(row, team);
        }
    }

    private static void requireLockedTeam(ResultSet row, String team) throws SQLException {
        if (!row.next() || !team.equals(row.getString(1))) throw new NoSuchElementException();
    }

    enum Reservation {
        UNPRICED,
        PRICED,
        SHARED
    }

    private record BudgetLocks(TeamBudget team, boolean scoped, boolean conditional, boolean tags, Reservation priced) {
        static final BudgetLocks EXCLUSIVE = new BudgetLocks(null, true, true, true, Reservation.PRICED);
        static final BudgetLocks CONDITIONAL = new BudgetLocks(null, true, true, true, Reservation.SHARED);
        static final BudgetLocks SCOPED = new BudgetLocks(null, true, false, true, Reservation.PRICED);
    }

    /**
     * Policy writers take the exclusive team lock, including for first publication. On PostgreSQL, accounting
     * can share that fence. Read the policy rows in a subsequent statement so READ COMMITTED sees a writer
     * that committed while we waited. Likewise, charge queries must run after the budget locks are acquired.
     */
    private static BudgetLocks lockAccounting(
            Connection c, String team, String caller, String provider, boolean admission) throws SQLException {
        boolean shared = !LlmRegistry.PLATFORM.equals(team)
                && "PostgreSQL".equals(c.getMetaData().getDatabaseProductName());
        if (shared && pgjdbc(c)) {
            return lockBudgetRows(c, team, caller, provider, admission, true);
        }
        lockTeam(c, team, shared);
        return shared ? lockBudgetRows(c, team, caller, provider, admission) : BudgetLocks.EXCLUSIVE;
    }

    record BatchBudget(Map<String, Budget> terms, Map<String, EnumSet<Scope>> warmScopes) {}

    // PG JDBC sends the three statements in one round trip. Do not fold them into a single query:
    // after each lock wait, READ COMMITTED must see the preceding writer's policy or new projection.
    // Conditional rules and alert thresholds need the per-receipt path for the entire transaction.
    static BatchBudget lockBatch(Connection c, Set<String> teams) throws SQLException {
        String ids = String.join(",", Collections.nCopies(teams.size(), "?"));
        String sql = "SELECT id FROM clever_team WHERE id IN (" + ids + ") ORDER BY id FOR SHARE; "
                + BUDGET_COLUMNS
                + """
                , b.team_id
                FROM clever_llm_team_budget b
                WHERE b.team_id IN (%1$s) AND b.daily_limit IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM clever_llm_conditional_budget a
                                  WHERE a.team_id=b.team_id AND a.spend_limit IS NOT NULL)
                  AND NOT EXISTS (SELECT 1 FROM clever_llm_scoped_budget s
                                  WHERE s.team_id=b.team_id AND s.daily_limit IS NOT NULL AND s.thresholds<>'')
                ORDER BY b.team_id FOR UPDATE OF b;
                SELECT DISTINCT team_id,scope_kind FROM clever_llm_budget_balance
                WHERE team_id IN (%1$s) AND scope_kind IN ('CALLER','MEMBER','PROVIDER') AND policy_version<>0
                """
                        .formatted(ids);
        var args = new ArrayList<>(teams);
        args.addAll(teams);
        args.addAll(teams);
        try (var s = statement(c, sql, args.toArray())) {
            if (!s.execute()) throw new SQLException("Missing LLM team lock result");
            try (var row = s.getResultSet()) {
                var locked = new HashSet<String>();
                while (row.next()) locked.add(row.getString(1));
                if (!teams.equals(locked)) throw new NoSuchElementException();
            }
            if (!s.getMoreResults()) throw new SQLException("Missing LLM budget lock result");
            var terms = new HashMap<String, Budget>();
            try (var row = s.getResultSet()) {
                while (row.next())
                    terms.put(row.getString(9), readTeamBudget(row).terms());
            }
            if (!teams.equals(terms.keySet())) return null;
            if (!s.getMoreResults()) throw new SQLException("Missing LLM scoped projection result");
            var scopes = new HashMap<String, EnumSet<Scope>>();
            try (var row = s.getResultSet()) {
                while (row.next()) {
                    scopes.computeIfAbsent(row.getString(1), ignored -> EnumSet.noneOf(Scope.class))
                            .add(Scope.valueOf(row.getString(2)));
                }
            }
            return new BatchBudget(terms, scopes);
        }
    }

    private static boolean pgjdbc(Connection c) throws SQLException {
        return "PostgreSQL JDBC Driver".equals(c.getMetaData().getDriverName());
    }

    /**
     * An active team budget or the first active conditional policy gives every transaction a common lock.
     * Otherwise lock all overlapping scoped budgets in the same order, including WARN thresholds.
     */
    static BudgetLocks lockBudgetRows(Connection c, String team, String caller, String provider, boolean admission)
            throws SQLException {
        return lockBudgetRows(c, team, caller, provider, admission, false);
    }

    private static BudgetLocks lockBudgetRows(
            Connection c, String team, String caller, String provider, boolean admission, boolean includeTeamLock)
            throws SQLException {
        var active = lockActiveTeamBudget(c, team, admission, includeTeamLock);
        if (active != null) return active;
        if (lockConditionalBudget(c, team)) return BudgetLocks.CONDITIONAL;
        // Settlement has no member ID here. Conservatively serialize every member budget in this team.
        String sql =
                "SELECT scope_kind, target_key FROM clever_llm_scoped_budget WHERE team_id=? AND daily_limit IS NOT NULL"
                        + " AND ((scope_kind='CALLER' AND target_key=?) OR (scope_kind='PROVIDER' AND target_key=?)"
                        + " OR scope_kind='MEMBER') ORDER BY scope_kind, target_key FOR UPDATE";
        try (var s = statement(c, sql, team, StableKeyHash.sha256(caller), StableKeyHash.sha256(provider));
                var row = s.executeQuery()) {
            // Every row is consumed so that each lock is held until the transaction ends.
            while (row.next()) {
                // Nothing to collect: the rows are locked by the statement itself.
            }
        }
        return BudgetLocks.SCOPED;
    }

    private static BudgetLocks lockActiveTeamBudget(
            Connection c, String team, boolean admission, boolean includeTeamLock) throws SQLException {
        String budget = admission ? ADMISSION_BUDGET : SETTLEMENT_BUDGET;
        // pgjdbc can send these two fixed statements together. Each keeps its own READ COMMITTED
        // snapshot. A missing result is a driver error, distinct from a valid empty budget result.
        try (var s =
                includeTeamLock ? statement(c, TEAM_SHARE + "; " + budget, team, team) : statement(c, budget, team)) {
            if (includeTeamLock) {
                if (!s.execute()) throw new SQLException("Missing LLM team lock result");
                try (var row = s.getResultSet()) {
                    requireLockedTeam(row, team);
                }
                if (!s.getMoreResults()) throw new SQLException("Missing LLM budget lock result");
            }
            try (var row = includeTeamLock ? s.getResultSet() : s.executeQuery()) {
                return row.next()
                        ? new BudgetLocks(
                                admission ? readTeamBudget(row) : null,
                                row.getBoolean(9),
                                row.getBoolean(10),
                                admission && row.getBoolean(11),
                                Reservation.SHARED)
                        : null;
            }
        }
    }

    private static boolean lockConditionalBudget(Connection c, String team) throws SQLException {
        try (var s = statement(
                        c,
                        "SELECT id FROM clever_llm_conditional_budget WHERE team_id=? AND spend_limit IS NOT NULL ORDER BY id LIMIT 1 FOR UPDATE",
                        team);
                var row = s.executeQuery()) {
            return row.next();
        }
    }

    @Override
    public List<Totals> totals(String team, String caller, String model, String provider) throws SQLException {
        StringBuilder sql = new StringBuilder(SUMS);
        try (var c = db.getConnection()) {
            long now = JdbcLlmQuotaStore.now(c);
            var args = new ArrayList<Object>(List.of(now, now, team));
            appendReportFilters(c, sql, args, caller, model, provider);
            sql.append(" GROUP BY s.currency ORDER BY s.currency");
            try (var s = statement(c, sql.toString(), args.toArray());
                    var rows = s.executeQuery()) {
                var totals = new ArrayList<Totals>();
                while (rows.next()) totals.add(totals(rows));
                return totals;
            }
        }
    }

    /**
     * Adds the optional caller, model and provider selectors for a report over {@code clever_llm_usage u}. The
     * caller predicate keeps {@code u.caller_id=?} for the index and, on MySQL, a binary comparison, because its
     * default collation is case-insensitive and caller IDs are case-sensitive.
     */
    static void appendReportFilters(
            Connection c, StringBuilder sql, List<Object> args, String caller, String model, String provider)
            throws SQLException {
        if (caller != null) {
            sql.append(" AND u.caller_id=?");
            args.add(caller);
            if ("MySQL".equals(c.getMetaData().getDatabaseProductName())) {
                sql.append(" AND CAST(u.caller_id AS BINARY)=CAST(? AS BINARY)");
                args.add(caller);
            }
        }
        if (model != null) {
            sql.append(" AND u.model_id=?");
            args.add(model);
        }
        if (provider != null) {
            sql.append(" AND u.provider_id=?");
            args.add(provider);
        }
    }

    static Reservation reserve(
            Connection c,
            LlmUsageStore.Key key,
            String caller,
            LlmRegistry.Model model,
            long leaseMillis,
            Long expectedPriceVersion)
            throws SQLException {
        String team = model.teamId();
        var locked = lockAccounting(c, team, caller, model.providerId(), true);
        var stored = locked.team() == null ? readTeamBudget(c, team) : locked.team();
        var budget = stored.terms();
        if (budget.limit() != null && budget.limit().signum() == 0)
            throw zeroLimitExceeded(c, null, budget.period(), budget.timezone());
        var matches = locked.scoped()
                ? matching(c, team, caller, model.providerId(), model.selectedMemberId())
                : List.<ScopedMatch>of();
        model = locked.tags()
                ? JdbcLlmBudgetTags.resolve(c, caller, model)
                : LlmBudgetTags.resolve(Map.of(), caller, model);
        var conditionalMatches = locked.conditional()
                ? JdbcLlmConditionalBudgets.matching(c, caller, model)
                : List.<ConditionalBudget>of();
        // Read the budget clock after the locks, independently of the quota clock. Under the team
        // budget lock we can also check for a full batch in the posted window. An empty probe
        // never suppresses a rebuild or posting for a different window.
        boolean probe =
                stored.posted() != null && "PostgreSQL".equals(c.getMetaData().getDatabaseProductName());
        String batch = probe
                ? ", (SELECT 1 FROM clever_llm_spend" + TERMINAL_RANGE + " LIMIT 1 OFFSET " + (POST_BATCH - 1) + ")"
                : "";
        String modelKey = StableKeyHash.sha256(model.providerModel());
        Object[] params = probe
                ? new Object[] {
                    team,
                    budget.currency().name(),
                    stored.postedWindow().startsAtMs(),
                    stored.postedWindow().resetsAtMs(),
                    model.providerId(),
                    modelKey
                }
                : new Object[] {model.providerId(), modelKey};
        boolean mayPost;
        long now;
        Pricing pricing;
        try (var s = statement(
                        c,
                        "SELECT " + JdbcLlmQuotaStore.clockMillis(c) + ",p.*" + batch
                                + " FROM (SELECT 1 AS n) tick LEFT JOIN (" + PRICING + ") p ON 1=1",
                        params);
                var r = s.executeQuery()) {
            // The tick row always exists, as in JdbcLlmQuotaStore.now, so the statement always returns one row.
            r.next();
            now = r.getLong(1);
            // Without a price row every p.* column is NULL: the version reads as 0 and the currency as no price.
            pricing = new Pricing(r.getLong(2), readPrice(r, 3));
            mayPost = !probe || r.getObject(9) != null;
        }
        var price = pricing.price();
        if (model.capability() == LlmRegistry.Capability.FUN_ASR && price != null && price.audioPerSecond() == null)
            price = null;
        if (expectedPriceVersion != null && (price == null || pricing.version() != expectedPriceVersion))
            throw new PriceChanged();
        var balances = new JdbcLlmBudgetBalances(c, team);
        TeamCharge charge;
        if (budget.limit() != null) {
            var window = budget.period().window(now, budget.timezone());
            if (price == null || price.currency() != budget.currency()) throw new PriceRequired();
            charge = new TeamCharge(window, stored.postedFor(window));
            if (!balances.reserve(
                    JdbcLlmBudgetBalances.TEAM,
                    team,
                    budget.version(),
                    budget.currency(),
                    window,
                    budget.limit(),
                    price.hold(),
                    () -> charge.read(c, team, budget.currency()),
                    budget.period().isUtcDay(budget.timezone()))) throw exhausted(null, budget.period(), window, now);
        } else {
            charge = null;
        }
        // Check shared limits before any refusal that could advance the route.
        checkLimits(c, team, model, matches, conditionalMatches, price, now, false, balances);
        checkLimits(c, team, model, matches, conditionalMatches, price, now, true, balances);
        if (price == null) return Reservation.UNPRICED;
        if (charge != null) charge.post(c, team, budget, mayPost);
        JdbcLlmUsageStore.recordBudgetTags(c, key, model.budgetTags());
        try (var s = statement(
                c,
                """
                INSERT INTO clever_llm_spend
                  (request_id,attempt_no,team_id,price_version,currency,input_rate,cached_rate,output_rate,hold_amount,
                   audio_rate,admitted_ms,hold_until,quote_state,balance_phase)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'pending',1)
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
                price.audioPerSecond(),
                now,
                Math.addExact(now, leaseMillis))) {
            s.executeUpdate();
        }
        return locked.priced();
    }

    // Keep the migration-50 subtotal usable during rebuilds. The warm balance already includes all
    // terminal amounts and pending holds, so posting only needs to inspect a single terminal batch.
    private static final int POST_BATCH = 64;

    private static final String TEAM_WINDOW = " WHERE team_id=? AND currency=? AND admitted_ms>=? AND admitted_ms<?";
    private static final String UNPOSTED = TEAM_WINDOW + " AND team_posted=FALSE";
    private static final String UNPOSTED_TERMINAL = UNPOSTED + " AND quote_state<>'pending'";
    private static final String MARK_POSTED = "UPDATE clever_llm_spend SET team_posted=TRUE" + UNPOSTED_TERMINAL;
    // The selected rows already satisfy the team, currency and window predicates under the budget lock.
    // Repeating that range can make a generic PostgreSQL plan scan the entire window to mark just 64 keys.
    private static final String MARK_BATCH = "UPDATE clever_llm_spend SET team_posted=TRUE"
            + " WHERE team_posted=FALSE AND quote_state<>'pending' AND ("
            + String.join(" OR ", Collections.nCopies(POST_BATCH, "(request_id=? AND attempt_no=?)")) + ")";
    // A row comparison can walk the already-posted index pages even with no heap fetches.
    // Fix all leading index columns before seeking within the admission window.
    private static final String TERMINAL_RANGE = UNPOSTED_TERMINAL + " AND balance_phase=2"
            + " ORDER BY team_id,currency,balance_phase,team_posted,admitted_ms";

    // A valid team balance must also have a matching posted subtotal for database-mode admission.
    // Rebuild both under the same policy lock, including any pending database reservations.
    static Totals rebuildTeamBalance(Connection c, String team, Budget budget, Window window) throws SQLException {
        var charge = new TeamCharge(window, null);
        var totals = charge.read(c, team, budget.currency());
        charge.post(c, team, budget, false);
        return totals;
    }

    private static final class TeamCharge {
        private final Window window;
        private final BigDecimal posted;
        private BigDecimal terminal;
        private long unposted;

        TeamCharge(Window window, BigDecimal posted) {
            this.window = window;
            this.posted = posted;
        }

        void post(Connection c, String team, Budget budget, boolean mayPost) throws SQLException {
            boolean warm = terminal == null;
            if (posted != null && (warm ? !mayPost : unposted < POST_BATCH)) return;
            BigDecimal subtotal = terminal;
            if (warm && posted == null) throw new SQLException("Missing LLM team subtotal");
            if (warm || posted != null && unposted > POST_BATCH) {
                // Admission counted the entire backlog. Carry only the rows marked by this transaction.
                subtotal = posted.add(postBatch(c, team, budget, warm));
            } else if (unposted > 0) {
                mark(
                        c,
                        MARK_POSTED,
                        unposted,
                        team,
                        budget.currency().name(),
                        window.startsAtMs(),
                        window.resetsAtMs());
            }
            // A batch of refunds may leave the subtotal unchanged. MySQL can return zero for no-op updates.
            if (posted != null && subtotal.compareTo(posted) == 0) return;
            try (var s = statement(
                    c,
                    """
                    UPDATE clever_llm_team_budget
                    SET posted_amount=?,posted_version=version,posted_currency=currency,posted_start_ms=?,posted_end_ms=?
                    WHERE team_id=? AND version=?
                    """,
                    subtotal,
                    window.startsAtMs(),
                    window.resetsAtMs(),
                    team,
                    budget.version())) {
                if (s.executeUpdate() != 1) throw new SQLException("LLM team budget changed during posting");
            }
        }

        private static void mark(Connection c, String sql, long count, Object... args) throws SQLException {
            try (var s = statement(c, sql, args)) {
                if (s.executeLargeUpdate() != count) throw new SQLException("LLM team spend changed during posting");
            }
        }

        // Any 64 terminal quotes suffice. Their amounts are immutable under the team lock.
        private BigDecimal postBatch(Connection c, String team, Budget budget, boolean warm) throws SQLException {
            String currency = budget.currency().name();
            boolean postgres = warm && "PostgreSQL".equals(c.getMetaData().getDatabaseProductName());
            String range = postgres
                    ? TERMINAL_RANGE
                    : UNPOSTED_TERMINAL + (warm ? " AND balance_phase=2" : "") + " ORDER BY admitted_ms";
            var args = new ArrayList<Object>(2 * POST_BATCH);
            int selected = 0;
            BigDecimal amount = ZERO;
            try (var s = statement(
                            c,
                            """
                    SELECT request_id,attempt_no,CASE WHEN quote_state='estimated' THEN estimated_amount
                         WHEN quote_state='uncertain' THEN hold_amount ELSE 0 END
                    FROM clever_llm_spend
                    """
                                    + range + " LIMIT " + POST_BATCH,
                            team,
                            currency,
                            window.startsAtMs(),
                            window.resetsAtMs());
                    var r = s.executeQuery()) {
                // Window functions would run before LIMIT and count the whole backlog, so add the selected rows here.
                while (r.next()) {
                    args.add(r.getString(1));
                    args.add(r.getInt(2));
                    selected++;
                    amount = amount.add(r.getBigDecimal(3));
                }
            }
            if (selected != POST_BATCH) {
                if (warm) return ZERO;
                throw new SQLException("LLM team spend changed during posting");
            }
            mark(c, MARK_BATCH, POST_BATCH, args.toArray());
            return amount;
        }

        Totals read(Connection c, String team, Currency currency) throws SQLException {
            long start = window.startsAtMs(), end = window.resetsAtMs();
            // Only the current revision and exact window own the posted flags. On a miss, include
            // every terminal charge again, even if an overlapping previous window already posted it.
            try (var s = statement(
                            c,
                            """
                        SELECT COALESCE(SUM(CASE WHEN quote_state='estimated' THEN estimated_amount
                                   WHEN quote_state='uncertain' THEN hold_amount ELSE 0 END),0),
                               COALESCE(SUM(CASE WHEN quote_state='pending' THEN hold_amount ELSE 0 END),0),
                               COUNT(CASE WHEN team_posted=FALSE AND quote_state<>'pending' THEN 1 END),
                               COUNT(CASE WHEN quote_state NOT IN ('estimated','uncertain','pending','refunded')
                                     OR (quote_state='estimated' AND estimated_amount IS NULL) THEN 1 END)
                        FROM clever_llm_spend
                        """
                                    + (posted == null ? TEAM_WINDOW : UNPOSTED),
                            team,
                            currency.name(),
                            start,
                            end);
                    var r = s.executeQuery()) {
                r.next();
                if (r.getLong(4) != 0) throw new SQLException("Invalid LLM team spend");
                terminal = r.getBigDecimal(1);
                if (posted != null) terminal = terminal.add(posted);
                unposted = r.getLong(3);
                return new Totals(currency, terminal, r.getBigDecimal(2), ZERO);
            }
        }
    }

    private static void checkLimits(
            Connection c,
            String team,
            LlmRegistry.Model model,
            List<ScopedMatch> matches,
            List<ConditionalBudget> conditionalMatches,
            Price price,
            long now,
            boolean targetOnly,
            JdbcLlmBudgetBalances balances)
            throws SQLException {
        for (var match : matches) {
            var scoped = match.budget();
            if ((match.scope() == Scope.PROVIDER) != targetOnly || scoped.enforcement() != Enforcement.BLOCK) continue;
            var window = scoped.period().window(now, scoped.timezone());
            if (scoped.limit().signum() == 0) throw exhausted(match.scope(), scoped.period(), window, now);
            if (price == null || price.currency() != scoped.currency()) throw new PriceRequired(match.scope());
            if (!balances.reserve(
                    match.scope().name(),
                    match.subject(),
                    scoped.version(),
                    scoped.currency(),
                    window,
                    scoped.limit(),
                    price.hold(),
                    () -> scopedPeriod(
                            c,
                            team,
                            match.scope(),
                            match.subject(),
                            scoped.currency(),
                            JdbcLlmBudgetBalances.BEFORE_HOLDS,
                            window,
                            false))) throw exhausted(match.scope(), scoped.period(), window, now);
        }
        for (var policy : conditionalMatches) {
            if (policy.selectors().targetOnly(model) == targetOnly)
                JdbcLlmConditionalBudgets.checkLimit(c, team, policy, price, now, targetOnly, balances);
        }
    }

    static void recordDeferredQuote(
            Connection c,
            LlmUsageStore.Key key,
            LlmRegistry.Model model,
            long started,
            long leaseMillis,
            LlmSpendStore.Pricing pricing)
            throws SQLException {
        var price = pricing.price();
        JdbcLlmBudgetBalances.invalidate(c, model.teamId());
        try (var s = statement(
                c,
                """
                INSERT INTO clever_llm_spend
                  (request_id,attempt_no,team_id,price_version,currency,input_rate,cached_rate,output_rate,hold_amount,
                   audio_rate,admitted_ms,hold_until,quote_state,balance_phase)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'pending',1)
                """,
                key.requestId(),
                key.attempt(),
                model.teamId(),
                pricing.version(),
                price.currency().name(),
                price.input(),
                price.cachedInput(),
                price.output(),
                price.hold(),
                price.audioPerSecond(),
                started,
                Math.addExact(started, leaseMillis))) {
            s.executeUpdate();
        }
    }

    private static Exceeded exhausted(Scope scope, Period period, Window window, long now) {
        return new Exceeded((window.resetsAtMs() - now + 999) / 1000, scope, period, window.resetsAtMs());
    }

    private static Exceeded zeroLimitExceeded(Connection c, Scope scope, Period period, String timezone)
            throws SQLException {
        long now = JdbcLlmQuotaStore.now(c);
        return exhausted(scope, period, period.window(now, timezone), now);
    }

    static final String UPDATE_QUOTE =
            """
            UPDATE clever_llm_spend SET quote_state=?,estimated_amount=?,
                balance_phase=CASE WHEN balance_phase=0 THEN 0 ELSE 2 END WHERE request_id=? AND attempt_no=?
            """;
    static final String QUOTE_COLUMNS = "s.currency,s.input_rate,s.cached_rate,s.output_rate,s.hold_amount,"
            + "s.audio_rate,s.admitted_ms,u.team_id,u.caller_id,u.provider_id,u.member_id,u.route_kind";

    record Quote(Price price, long admitted, String team, String caller, String provider, String member, String kind) {}

    static Quote quote(ResultSet row) throws SQLException {
        var price = readPrice(row, 1);
        return price == null
                ? null
                : new Quote(
                        price,
                        row.getLong(7),
                        row.getString(8),
                        row.getString(9),
                        row.getString(10),
                        row.getString(11),
                        row.getString(12));
    }

    static void settle(
            Connection c,
            LlmUsageStore.Key key,
            LlmUsageStore.Counts counts,
            Long audioDurationMillis,
            boolean refundable)
            throws SQLException {
        Quote quote;
        try (var s = statement(
                        c,
                        "SELECT " + QUOTE_COLUMNS
                                + """
                 FROM clever_llm_spend s JOIN clever_llm_usage u
                  ON s.request_id=u.request_id AND s.attempt_no=u.attempt_no
                WHERE s.request_id=? AND s.attempt_no=? AND s.quote_state='pending'
                """,
                        key.requestId(),
                        key.attempt());
                var r = s.executeQuery()) {
            if (!r.next()) return;
            quote = quote(r);
        }
        settle(c, key, counts, audioDurationMillis, refundable, quote);
    }

    static void settle(
            Connection c,
            LlmUsageStore.Key key,
            LlmUsageStore.Counts counts,
            Long audioDurationMillis,
            boolean refundable,
            Quote quote)
            throws SQLException {
        if (quote == null) return;
        var price = quote.price();
        var team = quote.team();
        var caller = quote.caller();
        var provider = quote.provider();
        var member = quote.member();
        long admittedMillis = quote.admitted();
        var estimated =
                switch (quote.kind()) {
                    case "FUN_ASR", "TRANSCRIPTION", "TRANSLATION" -> price.estimateAudio(audioDurationMillis);
                    case "IMAGE_GENERATION", "IMAGE_EDITING" -> null;
                    case null, default -> estimateTokens(price, counts);
                };
        // The usage row is already fenced. Serialize changes to holds with the same budgets as admission.
        var locked = lockAccounting(c, team, caller, provider, false);
        String state = estimated != null ? "estimated" : refundable ? "refunded" : "uncertain";
        // Only an active PostgreSQL team budget can rule out both scoped and conditional policies.
        boolean pair = !locked.scoped() && !locked.conditional() && pgjdbc(c);
        if (!pair) {
            try (var s = statement(c, UPDATE_QUOTE, state, estimated, key.requestId(), key.attempt())) {
                s.executeUpdate();
            }
        }
        new JdbcLlmBudgetBalances(c, team)
                .settle(
                        key,
                        caller,
                        provider,
                        member,
                        admittedMillis,
                        price.currency(),
                        price.hold(),
                        estimated != null ? estimated : refundable ? ZERO : price.hold(),
                        locked.conditional(),
                        pair ? new JdbcLlmBudgetBalances.SpendUpdate(state, estimated) : null);
        if (locked.scoped() && !"refunded".equals(state)) {
            // All applicable alerts for this settlement share a database timestamp.
            Long now = null;
            for (var match : matching(c, team, caller, provider, null)) {
                if (match.budget().currency() != price.currency()
                        || match.budget().thresholds().isEmpty()) continue;
                if (now == null) now = JdbcLlmQuotaStore.now(c);
                recordThresholds(c, team, match, admittedMillis, now);
            }
        }
    }

    private static BigDecimal estimateTokens(Price price, LlmUsageStore.Counts counts) {
        return counts != null
                        && counts.input() >= 0
                        && counts.output() >= 0
                        && (counts.cached() == null || counts.cached() >= 0 && counts.cached() <= counts.input())
                ? price.estimate(counts)
                : null;
    }

    private static void recordThresholds(Connection c, String team, ScopedMatch match, long admittedMillis, long now)
            throws SQLException {
        var policy = match.budget();
        if (policy.thresholds().isEmpty()) return;
        var window = policy.period().window(admittedMillis, policy.timezone());
        var committed = scopedPeriod(c, team, match.scope(), match.subject(), policy.currency(), now, window, true)
                .charged();
        JdbcLlmBudgetAlerts.record(c, team, match.scope(), match.subject(), policy, committed, window, now);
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
                        r.getBigDecimal(start + 4),
                        r.getBigDecimal(start + 5));
    }

    private record TeamBudget(Budget terms, Window postedWindow, BigDecimal posted) {
        private static final TeamBudget EMPTY = new TeamBudget(new Budget(0, Currency.USD, null), null, null);

        BigDecimal postedFor(Window window) {
            return window.equals(postedWindow) ? posted : null;
        }
    }

    private static Budget budget(Connection c, String team) throws SQLException {
        return readTeamBudget(c, team).terms();
    }

    private static TeamBudget readTeamBudget(Connection c, String team) throws SQLException {
        if (LlmRegistry.PLATFORM.equals(team)) return TeamBudget.EMPTY;
        try (var s = statement(c, BUDGET, team);
                var r = s.executeQuery()) {
            return r.next() ? readTeamBudget(r) : TeamBudget.EMPTY;
        }
    }

    private static TeamBudget readTeamBudget(ResultSet r) throws SQLException {
        var terms = new Budget(
                r.getLong(1),
                Currency.valueOf(r.getString(2)),
                r.getBigDecimal(3),
                Period.valueOf(r.getString(4)),
                r.getString(5));
        return new TeamBudget(terms, new Window(r.getLong(6), r.getLong(7)), r.getBigDecimal(8));
    }

    private static ScopedBudget scoped(Connection c, String team, Scope scope, String subject) throws SQLException {
        try (var s = statement(
                        c,
                        SCOPED_BUDGET + " AND scope_kind=? AND target_key=?",
                        team,
                        scope.name(),
                        StableKeyHash.sha256(subject));
                var row = s.executeQuery()) {
            return row.next() ? scoped(row) : EMPTY_SCOPED;
        }
    }

    static ScopedBudget scoped(ResultSet row) throws SQLException {
        String encoded = row.getString(6);
        var thresholds = encoded.isEmpty()
                ? List.<Integer>of()
                : Arrays.stream(encoded.split(",")).map(Integer::valueOf).toList();
        return new ScopedBudget(
                row.getLong(2),
                Currency.valueOf(row.getString(3)),
                row.getBigDecimal(4),
                Enforcement.valueOf(row.getString(5)),
                thresholds,
                Period.valueOf(row.getString(7)),
                row.getString(8));
    }

    private record ScopedMatch(Scope scope, String subject, ScopedBudget budget) {}

    private static List<ScopedMatch> matching(Connection c, String team, String caller, String provider, String member)
            throws SQLException {
        if (LlmRegistry.PLATFORM.equals(team)) return List.of();
        String sql = SCOPED_BUDGET + " AND daily_limit IS NOT NULL"
                + " AND ((scope_kind='CALLER' AND target_key=?) OR (scope_kind='PROVIDER' AND target_key=?) OR (scope_kind='MEMBER' AND target_key=?))"
                + " ORDER BY scope_kind";
        try (var s = statement(
                        c,
                        sql,
                        team,
                        StableKeyHash.sha256(caller),
                        StableKeyHash.sha256(provider),
                        member == null ? null : StableKeyHash.sha256(team));
                var rows = s.executeQuery()) {
            var result = new ArrayList<ScopedMatch>(2);
            while (rows.next()) {
                Scope scope = Scope.valueOf(rows.getString(1));
                result.add(new ScopedMatch(
                        scope,
                        switch (scope) {
                            case CALLER -> caller;
                            case PROVIDER -> provider;
                            case MEMBER -> member;
                        },
                        scoped(rows)));
            }
            return result;
        }
    }

    private static ScopedBudgetState scopedState(
            Connection c, String team, Scope scope, String subject, ScopedBudget budget, long now) throws SQLException {
        var window = budget.period().window(now, budget.timezone());
        var usage = scopedPeriod(
                c, team, scope, scope == Scope.MEMBER ? null : subject, budget.currency(), now, window, false);
        return new ScopedBudgetState(budget, window.startsAtMs(), window.resetsAtMs(), usage);
    }

    static String subjectColumn(Scope scope) {
        return switch (scope) {
            case MEMBER -> "u.member_id";
            case CALLER -> "u.caller_id";
            case PROVIDER -> "u.provider_id";
        };
    }

    /**
     * Use the per-charge lookup for PostgreSQL callers in windows of at most 2048 charges. The
     * caller's amount is summed over the whole window either way.
     */
    static boolean useCallerLookup(
            Connection c, String product, Scope scope, String team, Currency currency, Window window)
            throws SQLException {
        if (scope != Scope.CALLER || !"PostgreSQL".equals(product)) return false;
        try (var s = statement(
                        c,
                        "SELECT 1 FROM clever_llm_spend WHERE team_id=? AND currency=? AND admitted_ms>=? AND admitted_ms<? LIMIT 1 OFFSET 2048",
                        team,
                        currency.name(),
                        window.startsAtMs(),
                        window.resetsAtMs());
                var row = s.executeQuery()) {
            return !row.next();
        }
    }

    private static Totals scopedPeriod(
            Connection c,
            String team,
            Scope scope,
            String subject,
            Currency currency,
            long now,
            Window window,
            boolean completedOnly)
            throws SQLException {
        var args = new ArrayList<Object>(
                List.of(now, now, team, currency.name(), window.startsAtMs(), window.resetsAtMs()));
        String prefix = SUMS;
        String exact;
        if (subject == null) {
            exact = "u.member_id IS NOT NULL";
        } else {
            args.add(subject);
            String product = c.getMetaData().getDatabaseProductName();
            if (useCallerLookup(c, product, scope, team, currency, window)) {
                // A plan prepared on a tiny ledger can rescan the spend window once per matching usage row.
                // Drive the sum from spend and look up each charge's unique owner by the complete usage key.
                // This still visits the whole team window and can cost more than a well-planned hash join.
                prefix = TEAM_SUMS;
                exact =
                        "(SELECT u.caller_id FROM clever_llm_usage u WHERE u.request_id=s.request_id AND u.attempt_no=s.attempt_no)=?";
            } else {
                // MySQL's default collation can otherwise attribute a differently cased ID.
                String column = subjectColumn(scope);
                exact = "MySQL".equals(product) ? "CAST(" + column + " AS BINARY)=CAST(? AS BINARY)" : column + "=?";
            }
        }
        String sql = prefix + " AND s.currency=? AND s.admitted_ms>=? AND s.admitted_ms<? AND " + exact
                + (completedOnly ? " AND s.quote_state IN ('estimated','uncertain')" : "")
                + " GROUP BY s.currency";
        try (var s = statement(c, sql, args.toArray());
                var row = s.executeQuery()) {
            return row.next() ? totals(row) : new Totals(currency, ZERO, ZERO, ZERO);
        }
    }

    static Window union(Window first, Window second) {
        return new Window(
                Math.min(first.startsAtMs(), second.startsAtMs()), Math.max(first.resetsAtMs(), second.resetsAtMs()));
    }

    static BudgetState state(Connection c, String team, Budget budget, long now) throws SQLException {
        var window = budget.period().window(now, budget.timezone());
        return new BudgetState(
                budget, window.startsAtMs(), window.resetsAtMs(), period(c, team, budget.currency(), now, window));
    }

    private static Totals period(Connection c, String team, Currency currency, long now, Window window)
            throws SQLException {
        try (var s = statement(
                        c,
                        TEAM_SUMS + " AND s.currency=? AND s.admitted_ms>=? AND s.admitted_ms<? GROUP BY s.currency",
                        now,
                        now,
                        team,
                        currency.name(),
                        window.startsAtMs(),
                        window.resetsAtMs());
                var r = s.executeQuery()) {
            return r.next() ? totals(r) : new Totals(currency, ZERO, ZERO, ZERO);
        }
    }

    static Totals totals(ResultSet r) throws SQLException {
        return new Totals(Currency.valueOf(r.getString(1)), r.getBigDecimal(2), r.getBigDecimal(3), r.getBigDecimal(4));
    }

    static PreparedStatement statement(Connection c, String sql, Object... values) throws SQLException {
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
