package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmEstimatedQuota;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRoutingSignal;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageEvent;
import icu.funkye.clever.llm.LlmUsageObjectEvents;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.StableKeyHash;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static icu.funkye.clever.llm.LlmQuotaStore.Scope.*;

public final class JdbcLlmUsageStore implements LlmUsageStore {
    private final DataSource db;
    private final LlmSpendStore spend;
    private final PostgresLlmBudgetGuard guard = new PostgresLlmBudgetGuard();
    private volatile Consumer<Key> settledUsageObserver;
    private final CopyOnWriteArrayList<Consumer<Key>> exporters = new CopyOnWriteArrayList<>();

    private final LlmUsageObjectEvents objectEvents = new LlmUsageObjectEvents();

    public LlmUsageObjectEvents objectEvents() {
        return objectEvents;
    }

    public JdbcLlmUsageStore(DataSource db) {
        this.db = db;
        this.spend = new JdbcLlmSpendStore(db);
    }

    public record PriceKey(String provider, String modelKey) {}

    boolean usesDataSource(DataSource candidate) {
        return db == candidate;
    }

    public Map<PriceKey, LlmSpendStore.Pricing> loadPrices() throws SQLException {
        try (var c = db.getConnection()) {
            return loadPrices(c);
        }
    }

    static Map<PriceKey, LlmSpendStore.Pricing> loadPrices(Connection c) throws SQLException {
        var prices = new java.util.HashMap<PriceKey, LlmSpendStore.Pricing>();
        try (var statement = c.prepareStatement(
                        """
                        SELECT provider_id,model_key,version,currency,input_rate,cached_rate,output_rate,hold_amount,audio_rate
                        FROM clever_llm_price WHERE currency IS NOT NULL
                        """);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                var price = new LlmSpendStore.Price(
                        LlmSpendStore.Currency.valueOf(rows.getString(4)),
                        rows.getBigDecimal(5),
                        rows.getBigDecimal(6),
                        rows.getBigDecimal(7),
                        rows.getBigDecimal(8),
                        rows.getBigDecimal(9));
                prices.put(
                        new PriceKey(rows.getString(1), rows.getString(2)),
                        new LlmSpendStore.Pricing(rows.getLong(3), price));
            }
        }
        return Map.copyOf(prices);
    }

    @Override
    public LlmSpendStore spend() {
        return spend;
    }

    public void observeSettledUsage(Consumer<Key> observer) {
        settledUsageObserver = Objects.requireNonNull(observer);
    }

    /** Subscribe without replacing the existing observer. Exporters detach before their queues drain. */
    public Runnable subscribeSettledUsage(Consumer<Key> exporter) {
        exporters.add(Objects.requireNonNull(exporter));
        return () -> exporters.remove(exporter);
    }

    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_EXPLANATIONS_PER_PURGE = 1_000;
    private static final long DIAGNOSTICS_WINDOW_MILLIS = Duration.ofHours(24).toMillis();
    // The primary and two fallback targets can each run one attempt and two same-target retries.
    private static final int MAX_DIAGNOSTIC_ATTEMPTS = 9;
    // A semantic lookup can occupy slot one before the bounded inference attempts.
    private static final int MAX_EXPLANATION_ATTEMPTS = MAX_DIAGNOSTIC_ATTEMPTS + 1;

    static final String USAGE_COLUMNS =
            """
            INSERT INTO clever_llm_usage (request_id,attempt_no,team_id,caller_id,model_id,alias_name,
            provider_id,provider_model,streaming,started_ms,usage_state,outcome,caller_lease_ms,model_lease_ms,provider_lease_ms,
            route_kind,route_provider_version,route_model_key,route_started_ms,route_expires_at_ms,route_fallback,account_id,member_id,
            attribution_user_key,attribution_issuer_key,attribution_mapping_key
            """;
    private static final String INSERT = USAGE_COLUMNS + ") ";
    private static final String NO_QUOTAS =
            """
            WHERE NOT EXISTS (
              SELECT 1 FROM clever_llm_quota WHERE team_id=? AND enabled=TRUE
               AND ((scope_kind='CALLER' AND target_id=?) OR (scope_kind='MODEL' AND target_id=?) OR (scope_kind='TARGET' AND target_id=?)))
            """;
    private static final String NO_POLICIES =
            "AND NOT EXISTS (SELECT 1 FROM clever_llm_rate_policy WHERE team_id=? AND enabled=TRUE) ";
    private static final String UNMETERED = INSERT
            + "SELECT ?,?,?,?,?,?,?,?,?,?,'pending','pending',NULL,NULL,NULL,?,?,?,%s,%s+?,?,?,?,?,?,? "
            + NO_QUOTAS + NO_POLICIES
            + """
            AND (?=0 OR (
              NOT EXISTS (SELECT 1 FROM clever_llm_team_budget WHERE team_id=? AND daily_limit IS NOT NULL)
              AND NOT EXISTS (SELECT 1 FROM clever_llm_scoped_budget
                  WHERE team_id=? AND daily_limit IS NOT NULL AND enforcement='BLOCK'
                    AND ((scope_kind='CALLER' AND target_key=?) OR (scope_kind='PROVIDER' AND target_key=?) OR scope_kind='MEMBER'))
              AND NOT EXISTS (SELECT 1 FROM clever_llm_conditional_budget
                  WHERE team_id=? AND spend_limit IS NOT NULL AND provider_tags IS NULL AND account_tags IS NULL
                    AND (caller_id IS NULL OR caller_id=?) AND (model_id IS NULL OR model_id=?)
                    AND (provider_id IS NULL OR provider_id=?) AND (account_id IS NULL OR account_id=?)
                    AND (member_id IS NULL OR member_id=?))
              AND NOT EXISTS (SELECT 1 FROM clever_llm_price WHERE provider_id=? AND model_key=? AND currency IS NOT NULL)))
            """;
    private static final String METERED =
            INSERT + " VALUES (?,?,?,?,?,?,?,?,?,?,'pending','pending',?,?,?,?,?,?,%s,%s+?,?,?,?,?,?,?)";
    private static final String PENDING = " WHERE request_id=? AND attempt_no=? AND outcome='pending'";
    private static final String FINISH =
            """
            UPDATE clever_llm_usage SET outcome=?, usage_state=?, duration_ns=?, first_content_ns=?,
            input_tokens=?, output_tokens=?, cached_tokens=?, total_tokens=?, cache_creation_tokens=?,
            audio_duration_ms=?
            """
                    + PENDING;
    private static final String FINISH_UNMETERED = FINISH
            + " AND caller_lease_ms IS NULL AND model_lease_ms IS NULL AND provider_lease_ms IS NULL"
            + " AND NOT EXISTS (SELECT 1 FROM clever_llm_spend s WHERE s.request_id=clever_llm_usage.request_id"
            + " AND s.attempt_no=clever_llm_usage.attempt_no)";

    @Override
    public boolean begin(Key key, String credential, LlmRegistry.Model model, boolean streaming, long started)
            throws SQLException {
        return begin(key, credential, model, streaming, started, 61_000);
    }

    @Override
    public boolean begin(
            Key key, String credential, LlmRegistry.Model model, boolean streaming, long started, long leaseMillis)
            throws SQLException {
        return begin(key, credential, model, streaming, started, leaseMillis, true, false, null, null, false)
                .admitted();
    }

    @Override
    public boolean beginCount(Key key, String credential, LlmRegistry.Model model, long started, long leaseMillis)
            throws SQLException {
        return begin(key, credential, model, false, started, leaseMillis, false, false, null, null, false)
                .admitted();
    }

    @Override
    public boolean beginRouted(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt)
            throws SQLException {
        return beginRouted(key, credential, model, streaming, started, leaseMillis, countOnly, attempt, null);
    }

    @Override
    public boolean beginRouted(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId)
            throws SQLException {
        return beginRoutedAdmission(
                        key, credential, model, streaming, started, leaseMillis, countOnly, attempt, accountId)
                .admitted();
    }

    @Override
    public Admission beginRoutedAdmission(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId)
            throws SQLException {
        boolean meteredTokens = !countOnly && (attempt == null || attempt.kind() != LlmRoutingSignal.Kind.FUN_ASR);
        return begin(
                key,
                credential,
                model,
                streaming,
                started,
                leaseMillis,
                meteredTokens,
                false,
                attempt,
                accountId,
                false);
    }

    /** The gateway already reserved replica-local rates and concurrency. Only charge shared balances here. */
    public Admission beginAccounting(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId)
            throws SQLException {
        boolean metered = !countOnly && (attempt == null || attempt.kind() != LlmRoutingSignal.Kind.FUN_ASR);
        return begin(key, credential, model, streaming, started, leaseMillis, metered, false, attempt, accountId, true);
    }

    private Admission begin(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean meteredTokens,
            boolean retriedScope,
            LlmRoutingSignal.Attempt attempt,
            String accountId,
            boolean localRates)
            throws SQLException {
        // The legacy routed API can supply the selected account separately. Match the same identity
        // that insert() will persist, including in the unmetered shortcut and conditional policies.
        if (accountId != null && model.selectedAccountId() == null) {
            model = new LlmRegistry.Model(
                    model.id(),
                    model.teamId(),
                    model.name(),
                    model.providerId(),
                    model.providerModel(),
                    model.enabled(),
                    model.version(),
                    model.capability(),
                    model.catalogModelId(),
                    model.anthropicPromptCache(),
                    model.selectedProviderTags(),
                    accountId,
                    model.selectedAccountTags(),
                    model.selectedMemberId(),
                    model.networks(),
                    model.passthroughMatch(),
                    model.requestParameters(),
                    model.budgetTags());
        }
        Long expectedPriceVersion = attempt == null ? null : attempt.priceVersion();
        // Passthrough token counts have no trusted priceable model identity.
        boolean reserveSpend = attempt == null
                ? meteredTokens
                : attempt.kind() == LlmRoutingSignal.Kind.FUN_ASR
                        || meteredTokens && attempt.kind() != LlmRoutingSignal.Kind.PASSTHROUGH;
        try (var slot = reserveSpend ? guard.admission(model.teamId()) : null;
                var c = db.getConnection()) {
            // Replace a likely zero-row INSERT with a point read. A peer can remove the price
            // between requests: the unmetered path must still preserve the submitted start time.
            // The full transaction independently checks the current rate, quotas and budgets.
            if (expectedPriceVersion == null
                    && model.selectedProviderTags().isEmpty()
                    && model.selectedAccountTags().isEmpty()
                    && !(reserveSpend && knownPrice(c, model))
                    && insert(
                            c,
                            key,
                            credential,
                            model,
                            streaming,
                            started,
                            null,
                            null,
                            null,
                            true,
                            reserveSpend,
                            attempt,
                            accountId)) return Admission.ADMITTED;
            JdbcLlmQuotaStore.transaction(c);
            try {
                String team = model.teamId();
                var first = guard.postgres(c)
                        ? lockCaller(c, credential, model, localRates)
                        : new CallerLock(JdbcLlmQuotaStore.lock(c, team, CALLER, credential), null);
                var caller = first.caller();
                JdbcLlmQuotaStore.Window alias = null, target = null;
                List<LlmQuotaPolicy> policies = List.of();
                long now;
                if (first.idleClock() != null) {
                    now = first.idleClock();
                } else {
                    alias = JdbcLlmQuotaStore.lock(c, team, MODEL, model.id());
                    target = JdbcLlmQuotaStore.lock(c, team, TARGET, model.providerId());
                    if (!localRates) policies = JdbcLlmQuotaPolicies.lockEnabled(c, team);
                    now = JdbcLlmQuotaStore.now(c);
                }
                var conditional = JdbcLlmQuotaPolicies.evaluate(c, policies, credential, model, now);
                var callerRefusal =
                        JdbcLlmQuotaStore.refusal(c, team, CALLER, credential, caller, now, meteredTokens, localRates);
                var aliasRefusal =
                        JdbcLlmQuotaStore.refusal(c, team, MODEL, model.id(), alias, now, meteredTokens, localRates);
                var targetRefusal = JdbcLlmQuotaStore.refusal(
                        c, team, TARGET, model.providerId(), target, now, meteredTokens, localRates);
                var requestRefusal = wait(callerRefusal) >= wait(aliasRefusal) ? callerRefusal : aliasRefusal;
                long wait = Math.max(wait(requestRefusal), conditional.callerWait());
                long targetWait = Math.max(wait(targetRefusal), conditional.targetWait());
                if (wait >= 0 || targetWait >= 0) {
                    if (exists(c, key)) {
                        c.rollback();
                        return Admission.DUPLICATE;
                    }
                    boolean targetOnly = wait < 0;
                    var refusal = targetOnly ? targetRefusal : requestRefusal;
                    long delay = targetOnly ? targetWait : wait;
                    throw new LlmQuotaStore.Exceeded(delay, targetOnly, wait(refusal) == delay ? refusal : null);
                }
                JdbcLlmQuotaStore.reserve(c, team, CALLER, credential, caller, now, meteredTokens, localRates);
                JdbcLlmQuotaStore.reserve(c, team, MODEL, model.id(), alias, now, meteredTokens, localRates);
                JdbcLlmQuotaStore.reserve(c, team, TARGET, model.providerId(), target, now, meteredTokens, localRates);
                conditional.reserve(c);
                long expires = Math.addExact(now, leaseMillis);
                insert(
                        c,
                        key,
                        credential,
                        model,
                        streaming,
                        now,
                        caller == null ? null : expires,
                        alias == null ? null : expires,
                        target == null ? null : expires,
                        false,
                        reserveSpend,
                        attempt,
                        accountId);
                recordTags(c, key, "clever_llm_usage_provider_tag", model.selectedProviderTags());
                recordTags(c, key, "clever_llm_usage_account_tag", model.selectedAccountTags());
                var reservation = reserveSpend
                        ? JdbcLlmSpendStore.reserve(c, key, credential, model, leaseMillis, expectedPriceVersion)
                        : null;
                boolean remember = reserveSpend && guard.postgres(c);
                var requests = localRates ? null : JdbcLlmQuotaStore.requestWindow(caller, now);
                c.commit();
                if (remember) guard.remember(model, key, reservation);
                return requests == null ? Admission.ADMITTED : new Admission(true, requests);
            } catch (JdbcLlmQuotaStore.ClockRegression e) {
                // A replayed attempt stays a duplicate even when its quota window is ahead of the clock.
                try {
                    if (exists(c, key)) return Admission.DUPLICATE;
                    throw e;
                } finally {
                    c.rollback();
                }
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            if (JdbcLlmQuotaStore.duplicate(e)) return Admission.DUPLICATE;
            if (!retriedScope
                    && !LlmRegistry.PLATFORM.equals(model.teamId())
                    && ("23503".equals(e.getSQLState())
                            || "23506".equals(e.getSQLState())
                            || e.getErrorCode() == 1452)) {
                try (var c = db.getConnection()) {
                    JdbcLlmQuotaStore.transaction(c);
                    try {
                        JdbcLlmRegistry.ensureTeamScope(c, model.teamId());
                        c.commit();
                    } catch (SQLException | RuntimeException failure) {
                        c.rollback();
                        e.addSuppressed(failure);
                        throw e;
                    }
                }
                return begin(
                        key,
                        credential,
                        model,
                        streaming,
                        started,
                        leaseMillis,
                        meteredTokens,
                        true,
                        attempt,
                        accountId,
                        localRates);
            }
            throw e;
        }
    }

    private record CallerLock(JdbcLlmQuotaStore.Window caller, Long idleClock) {}

    // The first lock doubles as an absence check. Include CALLER in the statement-snapshot
    // predicate even when FOR UPDATE returns no row: a concurrent disable may have made us wait.
    // Any hit requires fresh statements for the remaining locks and a clock after the last wait.
    private static CallerLock lockCaller(Connection c, String credential, LlmRegistry.Model model, boolean localRates)
            throws SQLException {
        String sql = "SELECT q.*, (SELECT " + JdbcLlmQuotaStore.clockMillis(c) + " " + NO_QUOTAS
                + (localRates ? "" : NO_POLICIES) + ") AS idle_clock FROM (SELECT 1) tick LEFT JOIN ("
                + JdbcLlmQuotaStore.LOCK_ENABLED + ") q ON TRUE";
        try (var s = c.prepareStatement(sql)) {
            s.setString(1, model.teamId());
            s.setString(2, credential);
            s.setString(3, model.id());
            s.setString(4, model.providerId());
            int index = 5;
            if (!localRates) s.setString(index++, model.teamId());
            s.setString(index++, model.teamId());
            s.setString(index++, CALLER.name());
            s.setString(index, credential);
            try (var r = s.executeQuery()) {
                r.next();
                var caller = r.getObject(1) == null ? null : JdbcLlmQuotaStore.window(r);
                long clock = r.getLong("idle_clock");
                return new CallerLock(caller, r.wasNull() ? null : clock);
            }
        }
    }

    private boolean knownPrice(Connection c, LlmRegistry.Model model) throws SQLException {
        return guard.priced(model.teamId(), model.providerId(), model.providerModel())
                && JdbcLlmSpendStore.pricing(c, model.providerId(), StableKeyHash.sha256(model.providerModel()), false)
                                .price()
                        != null;
    }

    /**
     * Records a previously dispatched attempt without running admission against current quotas.
     * Retries are idempotent even when the prior commit result was lost.
     */
    public void recordDeferred(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId,
            LlmSpendStore.Pricing pricing)
            throws SQLException {
        recordDeferred(
                key,
                credential,
                model,
                streaming,
                started,
                leaseMillis,
                countOnly,
                attempt,
                accountId,
                pricing,
                java.util.List.of());
    }

    public void recordDeferred(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId,
            LlmSpendStore.Pricing pricing,
            java.util.List<LlmQuotaStore.Scope> quotaScopes)
            throws SQLException {
        recordDeferred(
                key,
                credential,
                model,
                streaming,
                started,
                leaseMillis,
                countOnly,
                attempt,
                accountId,
                pricing,
                quotaScopes,
                java.util.List.of());
    }

    /** A completed local event can already tell us that no durable token reservation is required.
     * The request and its price still belong in the ledger. A retry must apply the same decision
     * even when the gateway was ahead of the database clock and the window has advanced.
     */
    public void recordCompleted(LlmUsageEvent.AttemptCompleted event, LlmEstimatedQuota estimates) throws SQLException {
        Objects.requireNonNull(estimates);
        boolean excluded = estimates.excludes(event.counts());
        recordDeferred(
                event.key(),
                event.credentialId(),
                event.model(),
                event.streaming(),
                event.startedMillis(),
                event.leaseMillis(),
                event.countOnly(),
                event.route(),
                event.accountId(),
                event.pricing(),
                event.quotaScopes(),
                event.rates(),
                excluded);
        if (event.audio()) {
            finishAudio(
                    event.key(),
                    event.outcome(),
                    event.audioMillis(),
                    event.duration(),
                    event.first(),
                    event.refundable());
        } else {
            finish(
                    event.key(),
                    event.outcome(),
                    event.counts(),
                    null,
                    event.duration(),
                    event.first(),
                    event.refundable(),
                    excluded ? 0 : estimates.delta(event.counts()));
        }
    }

    public void recordDeferred(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId,
            LlmSpendStore.Pricing pricing,
            java.util.List<LlmQuotaStore.Scope> quotaScopes,
            java.util.List<JdbcLlmQuotaSnapshot.DeferredRate> rates)
            throws SQLException {
        recordDeferred(
                key,
                credential,
                model,
                streaming,
                started,
                leaseMillis,
                countOnly,
                attempt,
                accountId,
                pricing,
                quotaScopes,
                rates,
                false);
    }

    private void recordDeferred(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId,
            LlmSpendStore.Pricing pricing,
            java.util.List<LlmQuotaStore.Scope> quotaScopes,
            java.util.List<JdbcLlmQuotaSnapshot.DeferredRate> rates,
            boolean excluded)
            throws SQLException {
        try (var c = db.getConnection()) {
            if (!LlmRegistry.PLATFORM.equals(model.teamId())) ensureDeferredScope(c, model.teamId());
            c.setAutoCommit(false);
            try {
                if (exists(c, key)) {
                    c.commit();
                    return;
                }
                long now = quotaScopes.isEmpty() && rates.isEmpty() ? 0 : JdbcLlmQuotaStore.now(c);
                boolean metered =
                        !excluded && !countOnly && (attempt == null || attempt.kind() != LlmRoutingSignal.Kind.FUN_ASR);
                Long callerLease = null, modelLease = null, targetLease = null;
                for (var scope : LlmQuotaStore.Scope.values()) {
                    if (!quotaScopes.contains(scope)) continue;
                    String id =
                            switch (scope) {
                                case CALLER -> credential;
                                case MODEL -> model.id();
                                case TARGET -> model.providerId();
                            };
                    if (!JdbcLlmQuotaStore.reserveDeferred(c, model.teamId(), scope, id, started, now, metered))
                        continue;
                    long expires = Math.addExact(started, leaseMillis);
                    switch (scope) {
                        case CALLER -> callerLease = expires;
                        case MODEL -> modelLease = expires;
                        case TARGET -> targetLease = expires;
                    }
                }
                insert(
                        c,
                        key,
                        credential,
                        model,
                        streaming,
                        started,
                        callerLease,
                        modelLease,
                        targetLease,
                        false,
                        false,
                        attempt,
                        accountId);
                // The usage foreign key takes the scope lock first, matching policy edits and deletes.
                for (var rate : rates) JdbcLlmQuotaPolicies.reserveDeferred(c, rate, now);
                recordTags(c, key, "clever_llm_usage_provider_tag", model.selectedProviderTags());
                recordTags(c, key, "clever_llm_usage_account_tag", model.selectedAccountTags());
                if (!countOnly
                        && pricing != null
                        && pricing.price() != null
                        && (attempt == null || attempt.kind() != LlmRoutingSignal.Kind.PASSTHROUGH)) {
                    recordBudgetTags(c, key, model.budgetTags());
                    JdbcLlmSpendStore.recordDeferredQuote(c, key, model, started, leaseMillis, pricing);
                }
                c.commit();
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        } catch (SQLException failure) {
            if (!JdbcLlmQuotaStore.duplicate(failure)) throw failure;
        }
    }

    /** Initialize a missing scope before taking quota locks, without holding the team lock during accounting. */
    private static void ensureDeferredScope(Connection c, String team) throws SQLException {
        try (var s = c.prepareStatement("SELECT 1 FROM clever_llm_scope WHERE id=?")) {
            s.setString(1, team);
            try (var r = s.executeQuery()) {
                if (r.next()) return;
            }
        }
        c.setAutoCommit(false);
        try {
            JdbcLlmRegistry.ensureTeamScope(c, team);
            c.commit();
        } catch (SQLException | RuntimeException failure) {
            c.rollback();
            throw failure;
        }
    }

    private static long wait(LlmQuotaStore.Refusal refusal) {
        return refusal == null ? -1 : refusal.waitSeconds();
    }

    private static boolean exists(Connection c, Key key) throws SQLException {
        try (var s = c.prepareStatement("SELECT 1 FROM clever_llm_usage WHERE request_id=? AND attempt_no=?")) {
            s.setString(1, key.requestId());
            s.setInt(2, key.attempt());
            try (var r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    private static boolean insert(
            Connection c,
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            Long callerLease,
            Long modelLease,
            Long targetLease,
            boolean unmetered,
            boolean reserveSpend,
            LlmRoutingSignal.Attempt attempt,
            String accountId)
            throws SQLException {
        String clock = JdbcLlmQuotaStore.clockMillis(c);
        String modelKey = StableKeyHash.sha256(model.providerModel());
        try (var s = c.prepareStatement((unmetered ? UNMETERED : METERED).formatted(clock, clock))) {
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
            int index = 11;
            if (!unmetered) {
                s.setObject(index++, callerLease, Types.BIGINT);
                s.setObject(index++, modelLease, Types.BIGINT);
                s.setObject(index++, targetLease, Types.BIGINT);
            }
            s.setString(index++, attempt == null ? null : attempt.kind().name());
            s.setObject(index++, attempt == null ? null : attempt.providerVersion(), Types.BIGINT);
            s.setString(index++, attempt == null ? null : modelKey);
            s.setLong(index++, attempt == null ? 0 : attempt.leaseMillis());
            s.setObject(index++, attempt == null ? null : attempt.fallback(), Types.BOOLEAN);
            s.setString(index++, model.selectedAccountId() == null ? accountId : model.selectedAccountId());
            s.setString(index++, model.selectedMemberId());
            // Keep the verified dispatch identity across asynchronous settlement and retries.
            var attribution = attempt == null ? null : attempt.attribution();
            s.setString(index++, attribution == null ? null : attribution.userKey());
            s.setString(index++, attribution == null ? null : attribution.issuerKey());
            s.setString(index++, attribution == null ? null : attribution.mappingKey());
            if (unmetered) {
                s.setString(index++, model.teamId());
                s.setString(index++, credential);
                s.setString(index++, model.id());
                s.setString(index++, model.providerId());
                s.setString(index++, model.teamId());
                s.setInt(index++, reserveSpend ? 1 : 0);
                s.setString(index++, model.teamId());
                s.setString(index++, model.teamId());
                s.setString(index++, StableKeyHash.sha256(credential));
                s.setString(index++, StableKeyHash.sha256(model.providerId()));
                s.setString(index++, model.teamId());
                s.setString(index++, credential);
                s.setString(index++, model.id());
                s.setString(index++, model.providerId());
                s.setString(index++, model.selectedAccountId());
                s.setString(index++, model.selectedMemberId());
                s.setString(index++, model.providerId());
                s.setString(index, modelKey);
            }
            return s.executeUpdate() == 1;
        }
    }

    static void recordBudgetTags(Connection c, Key key, LlmBudgetTags tags) throws SQLException {
        recordTags(c, key, "clever_llm_usage_caller_tag", tags.caller());
        recordTags(c, key, "clever_llm_usage_model_tag", tags.model());
        recordTags(c, key, "clever_llm_usage_target_tag", tags.target());
    }

    private static void recordTags(Connection c, Key key, String table, Map<String, String> tags) throws SQLException {
        if (tags.isEmpty()) return;
        try (var statement = c.prepareStatement(
                "INSERT INTO " + table + " (request_id,attempt_no,tag_key,tag_value) VALUES (?,?,?,?)")) {
            statement.setString(1, key.requestId());
            statement.setInt(2, key.attempt());
            for (var tag : tags.entrySet()) {
                statement.setString(3, tag.getKey());
                statement.setString(4, tag.getValue());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    @Override
    public boolean finish(Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long first)
            throws SQLException {
        return finish(key, outcome, counts, duration, first, false);
    }

    @Override
    public boolean finish(
            Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long first, boolean refundable)
            throws SQLException {
        return finish(key, outcome, counts, duration, first, refundable, LlmEstimatedQuota.CHARGE);
    }

    /** Reconcile the original reservation under the decision captured for this attempt. */
    public boolean finish(
            Key key,
            LlmStreamOutcome outcome,
            Counts counts,
            long duration,
            Long first,
            boolean refundable,
            LlmEstimatedQuota estimates)
            throws SQLException {
        return finish(key, outcome, counts, null, duration, first, refundable, estimates.delta(counts));
    }

    @Override
    public boolean finishAudio(
            Key key, LlmStreamOutcome outcome, Long audioDurationMillis, long duration, Long first, boolean refundable)
            throws SQLException {
        return finish(key, outcome, null, audioDurationMillis, duration, first, refundable, 0);
    }

    private boolean finish(
            Key key,
            LlmStreamOutcome outcome,
            Counts counts,
            Long audioDurationMillis,
            long duration,
            Long first,
            boolean refundable,
            long tokenDelta)
            throws SQLException {
        boolean updated = settle(key, outcome, counts, audioDurationMillis, duration, first, refundable, tokenDelta);
        if (updated) publishSettlement(key);
        return updated;
    }

    public static boolean batchable(LlmUsageEvent event) {
        return PostgresLlmUsageBatch.supports(event);
    }

    private static final int BATCH_ROWS = 128;

    /** Up to one batch of independent receipts and their explanations. False leaves no writes committed. */
    public boolean recordBatch(List<LlmUsageEvent> events) throws SQLException {
        if (events.isEmpty() || events.size() > 2 * BATCH_ROWS) return false;
        int attempts = 0;
        for (var event : events) {
            if (!batchable(event)) return false;
            if (event instanceof LlmUsageEvent.AttemptCompleted) attempts++;
        }
        if (attempts > BATCH_ROWS || events.size() - attempts > BATCH_ROWS) return false;
        try (var c = db.getConnection()) {
            if (!PostgresLlmUsageBatch.write(c, events)) return false;
        }
        for (var event : events) {
            if (event instanceof LlmUsageEvent.AttemptCompleted attempt) publishSettlement(attempt.key());
        }
        return true;
    }

    private void publishSettlement(Key key) {
        var observer = settledUsageObserver;
        if (observer != null) notifySettled(observer, key);
        for (var exporter : exporters) notifySettled(exporter, key);
    }

    private static void notifySettled(Consumer<Key> observer, Key key) {
        try {
            observer.accept(key);
        } catch (RuntimeException ignored) {
            // A telemetry consumer cannot change committed accounting or skip the other consumers.
        }
    }

    private boolean settle(
            Key key,
            LlmStreamOutcome outcome,
            Counts counts,
            Long audioDurationMillis,
            long duration,
            Long first,
            boolean refundable,
            long tokenDelta)
            throws SQLException {
        try (var slot = guard.settlement(key);
                var c = db.getConnection()) {
            // Replayed receipts can bypass the wire parser. Fun-ASR retains even a partial duration,
            // so consult the persisted operation before discarding an interrupted or invalid report.
            boolean checkUpload =
                    audioDurationMillis != null && !LlmUsageStore.chargeableUpload(outcome, audioDurationMillis);
            // A local hold cannot finish through the unmetered UPDATE. Peers and replay after
            // eviction still use the database predicate, including the pending-receipt fence.
            if (!checkUpload
                    && !guard.priced(key)
                    && complete(c, FINISH_UNMETERED, key, outcome, counts, audioDurationMillis, duration, first))
                return true;
            JdbcLlmQuotaStore.transaction(c);
            try {
                boolean joinQuote = guard.postgres(c);
                var pending = settlePending(c, key, tokenDelta, checkUpload, joinQuote);
                if (pending == null) {
                    c.rollback();
                    return false;
                }
                if (pending.discardDuration()) audioDurationMillis = null;
                // An approximation can reconcile token quotas. Financial holds require provider usage.
                var reported = estimated(counts) ? null : counts;
                if (joinQuote)
                    JdbcLlmSpendStore.settle(c, key, reported, audioDurationMillis, refundable, pending.quote());
                else JdbcLlmSpendStore.settle(c, key, reported, audioDurationMillis, refundable);
                boolean updated = complete(c, FINISH, key, outcome, counts, audioDurationMillis, duration, first);
                c.commit();
                return updated;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } finally {
            guard.forget(key);
        }
    }

    /** The bounded metadata projection used by the asynchronous export worker. */
    public record SettledUsage(
            String operation,
            String adapter,
            String upstreamModel,
            boolean streaming,
            Boolean fallback,
            long startedMillis,
            String outcome,
            String usageState,
            long durationNanos,
            Long firstContentNanos,
            Long inputTokens,
            Long outputTokens,
            Long cachedTokens,
            Long cacheCreationTokens,
            Long audioDurationMillis,
            Long totalTokens) {
        /** Compatibility for producers without a separately recorded total. */
        public SettledUsage(
                String operation,
                String adapter,
                String upstreamModel,
                boolean streaming,
                Boolean fallback,
                long startedMillis,
                String outcome,
                String usageState,
                long durationNanos,
                Long firstContentNanos,
                Long inputTokens,
                Long outputTokens,
                Long cachedTokens,
                Long cacheCreationTokens,
                Long audioDurationMillis) {
            this(
                    operation,
                    adapter,
                    upstreamModel,
                    streaming,
                    fallback,
                    startedMillis,
                    outcome,
                    usageState,
                    durationNanos,
                    firstContentNanos,
                    inputTokens,
                    outputTokens,
                    cachedTokens,
                    cacheCreationTokens,
                    audioDurationMillis,
                    null);
        }
    }

    public List<SettledUsage> settledUsage(List<Key> keys) throws SQLException {
        if (keys.isEmpty()) return List.of();
        if (keys.size() > 64) throw new IllegalArgumentException("Too many usage events");
        String matching = String.join(" OR ", Collections.nCopies(keys.size(), "(u.request_id=? AND u.attempt_no=?)"));
        String sql =
                """
                SELECT u.route_kind,p.adapter,
                       CASE WHEN m.name=u.alias_name AND m.name NOT LIKE '%*%'
                                 AND (m.catalog_model_id IS NULL OR s.name NOT LIKE '%*%') THEN
                           CASE WHEN COALESCE(s.provider_id,m.provider_id)=u.provider_id
                                     AND COALESCE(s.provider_model,m.provider_model)=u.provider_model
                                THEN COALESCE(s.provider_model,m.provider_model)
                                ELSE (SELECT MIN(f.provider_model) FROM clever_llm_fallback f
                                      WHERE f.team_id=COALESCE(s.team_id,m.team_id)
                                        AND f.model_id=COALESCE(s.id,m.id)
                                        AND f.provider_id=u.provider_id
                                        AND f.provider_model=u.provider_model) END
                       END,
                       u.streaming,u.route_fallback,COALESCE(u.route_started_ms,u.started_ms),u.outcome,
                       u.usage_state,u.duration_ns,u.first_content_ns,u.input_tokens,u.output_tokens,
                       u.cached_tokens,u.cache_creation_tokens,u.audio_duration_ms,u.total_tokens
                FROM clever_llm_usage u LEFT JOIN clever_llm_provider p ON p.id=u.provider_id
                LEFT JOIN clever_llm_model m ON m.id=u.model_id
                LEFT JOIN clever_llm_model s ON s.id=m.catalog_model_id
                WHERE u.outcome<>'pending' AND (
                """
                        + matching + ")";
        try (var connection = db.getConnection();
                var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(1);
            int index = 1;
            for (var key : keys) {
                statement.setString(index++, key.requestId());
                statement.setInt(index++, key.attempt());
            }
            try (var rows = statement.executeQuery()) {
                var events = new ArrayList<SettledUsage>(keys.size());
                while (rows.next()) {
                    events.add(new SettledUsage(
                            rows.getString(1),
                            rows.getString(2),
                            rows.getString(3),
                            rows.getBoolean(4),
                            rows.getObject(5, Boolean.class),
                            rows.getLong(6),
                            rows.getString(7),
                            rows.getString(8),
                            rows.getLong(9),
                            rows.getObject(10, Long.class),
                            rows.getObject(11, Long.class),
                            rows.getObject(12, Long.class),
                            rows.getObject(13, Long.class),
                            rows.getObject(14, Long.class),
                            rows.getObject(15, Long.class),
                            rows.getObject(16, Long.class)));
                }
                return events;
            }
        }
    }

    private record Pending(boolean discardDuration, JdbcLlmSpendStore.Quote quote) {}

    // Usage and its optional quote are inserted together. The quote terms are immutable and
    // settlement must win the pending usage row. Do not lock spend ahead of quota and budget rows.
    private static final String PENDING_WITH_QUOTE = "SELECT " + JdbcLlmSpendStore.QUOTE_COLUMNS
            + """
            ,u.model_id,u.started_ms,u.caller_lease_ms,u.model_lease_ms,u.provider_lease_ms
            FROM clever_llm_usage u LEFT JOIN clever_llm_spend s
              ON s.request_id=u.request_id AND s.attempt_no=u.attempt_no AND s.quote_state='pending'
            WHERE u.request_id=? AND u.attempt_no=? AND u.outcome='pending' FOR UPDATE OF u
            """;
    private static final String PENDING_ONLY =
            "SELECT team_id,caller_id,model_id,started_ms,caller_lease_ms,model_lease_ms,provider_id,provider_lease_ms,"
                    + "route_kind FROM clever_llm_usage" + PENDING + " FOR UPDATE";

    private static Pending settlePending(Connection c, Key key, long delta, boolean checkUpload, boolean joinQuote)
            throws SQLException {
        try (var s = c.prepareStatement(joinQuote ? PENDING_WITH_QUOTE : PENDING_ONLY)) {
            s.setString(1, key.requestId());
            s.setInt(2, key.attempt());
            try (var r = s.executeQuery()) {
                if (!r.next()) return null;
                String kind = r.getString("route_kind");
                var pending = new Pending(
                        checkUpload && ("TRANSCRIPTION".equals(kind) || "TRANSLATION".equals(kind)),
                        joinQuote ? JdbcLlmSpendStore.quote(r) : null);
                if (delta == 0) return pending;
                String team = r.getString("team_id");
                long started = r.getLong("started_ms");
                if (r.getObject("caller_lease_ms") != null)
                    JdbcLlmQuotaStore.reconcile(c, team, CALLER, r.getString("caller_id"), started, delta);
                if (r.getObject("model_lease_ms") != null)
                    JdbcLlmQuotaStore.reconcile(c, team, MODEL, r.getString("model_id"), started, delta);
                if (r.getObject("provider_lease_ms") != null)
                    JdbcLlmQuotaStore.reconcile(c, team, TARGET, r.getString("provider_id"), started, delta);
                return pending;
            }
        }
    }

    private static boolean complete(
            Connection c,
            String sql,
            Key key,
            LlmStreamOutcome outcome,
            Counts counts,
            Long audioDurationMillis,
            long duration,
            Long first)
            throws SQLException {
        boolean success = outcome == LlmStreamOutcome.SUCCESS;
        String state = estimated(counts)
                ? success ? "estimated" : "estimated_incomplete"
                : success
                        ? counts == null && audioDurationMillis == null ? "unavailable" : "provider_reported"
                        : "incomplete";
        try (var s = c.prepareStatement(sql)) {
            s.setString(1, outcome.name());
            s.setString(2, state);
            s.setLong(3, duration);
            s.setObject(4, first, Types.BIGINT);
            s.setObject(5, counts == null ? null : counts.input(), Types.BIGINT);
            s.setObject(6, counts == null ? null : counts.output(), Types.BIGINT);
            s.setObject(7, counts == null ? null : counts.cached(), Types.BIGINT);
            s.setObject(8, counts == null ? null : counts.total(), Types.BIGINT);
            s.setObject(9, counts == null ? null : counts.cacheCreation(), Types.BIGINT);
            s.setObject(10, audioDurationMillis, Types.BIGINT);
            s.setString(11, key.requestId());
            s.setInt(12, key.attempt());
            return s.executeUpdate() == 1;
        }
    }

    private static boolean estimated(Counts counts) {
        return counts != null && counts.estimated();
    }

    static String encodeExplanation(RouteExplanation explanation) {
        var metadata = JSON.createObjectNode();
        var skips = metadata.putArray("skips");
        for (var skip : explanation.skips()) {
            skips.addObject().put("provider_id", skip.providerId()).put("reason", skip.reason());
        }
        var failures = metadata.putArray("attempt_failures");
        for (var failure : explanation.attemptFailures()) {
            failures.addObject().put("attempt", failure.ordinal()).put("reason", failure.reason());
        }
        return metadata.toString();
    }

    @Override
    public void saveExplanation(String requestId, ExplanationOwner owner, RouteExplanation explanation)
            throws SQLException {
        String encoded = encodeExplanation(explanation);
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try (var s = c.prepareStatement(
                    """
                        INSERT INTO clever_llm_route_explanation (request_id,team_id,caller_id,identity_key,
                          local_token,recorded_ms,alias_name,route_strategy,response_status,response_reason,decisions_json)
                        SELECT ?,?,?,?,?,%s,?,?,?,?,? FROM clever_llm_scope WHERE id=?
                        """
                            .formatted(JdbcLlmQuotaStore.clockMillis(c)))) {
                s.setString(1, requestId);
                s.setString(2, owner.scope());
                s.setString(3, owner.callerId());
                s.setString(4, owner.identityKey());
                s.setBoolean(5, owner.localToken());
                s.setString(6, explanation.alias());
                s.setString(7, explanation.strategy());
                s.setInt(8, explanation.status());
                s.setString(9, explanation.reason());
                s.setString(10, encoded);
                s.setString(11, owner.scope());
                s.executeUpdate();
                c.commit();
            } catch (SQLException failure) {
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    rollback.addSuppressed(failure);
                    throw rollback;
                }
                if (!JdbcLlmQuotaStore.duplicate(failure)) throw failure;
                // A commit response may have been lost. Only accept a duplicate
                // after locking and comparing the original owner and content.
                if (!sameExplanation(c, requestId, owner, explanation, encoded)) {
                    c.rollback();
                    throw failure;
                }
                c.commit();
            }
        }
    }

    private static boolean sameExplanation(
            Connection c, String requestId, ExplanationOwner owner, RouteExplanation explanation, String encoded)
            throws SQLException {
        try (var s = c.prepareStatement(
                """
                SELECT team_id,caller_id,identity_key,local_token,alias_name,route_strategy,
                       response_status,response_reason,decisions_json
                FROM clever_llm_route_explanation WHERE request_id=? FOR UPDATE
                """)) {
            s.setString(1, requestId);
            try (var r = s.executeQuery()) {
                return r.next()
                        && Objects.equals(r.getString(1), owner.scope())
                        && Objects.equals(r.getString(2), owner.callerId())
                        && Objects.equals(r.getString(3), owner.identityKey())
                        && r.getBoolean(4) == owner.localToken()
                        && Objects.equals(r.getString(5), explanation.alias())
                        && Objects.equals(r.getString(6), explanation.strategy())
                        && r.getInt(7) == explanation.status()
                        && Objects.equals(r.getString(8), explanation.reason())
                        && Objects.equals(r.getString(9), encoded);
            }
        }
    }

    @Override
    public void finishGuardedStreamExplanation(ExplanationOwner owner, String requestId, GuardedStreamOutcome outcome)
            throws SQLException {
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                boolean matches;
                try (var s = c.prepareStatement(
                        "SELECT team_id,caller_id,identity_key,local_token FROM clever_llm_route_explanation "
                                + "WHERE request_id=? FOR UPDATE")) {
                    s.setString(1, requestId);
                    try (var r = s.executeQuery()) {
                        matches = r.next()
                                && Objects.equals(r.getString(1), owner.scope())
                                && Objects.equals(r.getString(2), owner.callerId())
                                && Objects.equals(r.getString(3), owner.identityKey())
                                && r.getBoolean(4) == owner.localToken();
                    }
                }
                if (matches) {
                    try (var s = c.prepareStatement("UPDATE clever_llm_route_explanation SET response_reason=? "
                            + "WHERE request_id=? AND response_reason=?")) {
                        s.setString(1, outcome.reason());
                        s.setString(2, requestId);
                        s.setString(3, GUARDED_STREAM_PENDING);
                        s.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException failure) {
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    rollback.addSuppressed(failure);
                    throw rollback;
                }
                throw failure;
            }
        }
    }

    @Override
    public void finishGuardedStreamExplanation(String scope, String requestId, GuardedStreamOutcome outcome)
            throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                        UPDATE clever_llm_route_explanation SET response_reason=?
                        WHERE team_id=? AND request_id=? AND response_reason=?
                        """)) {
            s.setString(1, outcome.reason());
            s.setString(2, scope);
            s.setString(3, requestId);
            s.setString(4, GUARDED_STREAM_PENDING);
            s.executeUpdate();
        }
    }

    @Override
    public RouteExplanation explanation(String scope, String requestId, String identityKey, String sessionSubject)
            throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                        SELECT e.alias_name,e.route_strategy,e.response_status,e.response_reason,e.decisions_json,
                          e.identity_key,t.subject
                        FROM clever_llm_route_explanation e LEFT JOIN clever_api_token t
                          ON e.local_token=TRUE AND e.caller_id=t.jti
                        WHERE e.request_id=? AND e.team_id=? AND e.recorded_ms >= (%s)-%d
                        """
                                .formatted(JdbcLlmQuotaStore.clockMillis(c), DIAGNOSTICS_WINDOW_MILLIS))) {
            s.setString(1, requestId);
            s.setString(2, scope);
            try (var r = s.executeQuery()) {
                if (!r.next()
                        || identityKey != null && !identityKey.equals(r.getString(6))
                        || sessionSubject != null && !sessionSubject.equals(r.getString(7))) return null;
                return readExplanation(r);
            }
        }
    }

    /** Background-only lookup with the database's remaining retention duration. */
    public record OwnedExplanation(RouteExplanation value, long remainingMillis) {}

    public OwnedExplanation ownedExplanation(String scope, String requestId, String identityKey) throws SQLException {
        if (identityKey == null) return null;
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                        SELECT e.alias_name,e.route_strategy,e.response_status,e.response_reason,e.decisions_json,
                          e.identity_key,e.recorded_ms,%s
                        FROM clever_llm_route_explanation e
                        WHERE e.request_id=? AND e.team_id=? AND e.recorded_ms >= (%s)-%d
                        """
                                .formatted(
                                        JdbcLlmQuotaStore.clockMillis(c),
                                        JdbcLlmQuotaStore.clockMillis(c),
                                        DIAGNOSTICS_WINDOW_MILLIS))) {
            s.setString(1, requestId);
            s.setString(2, scope);
            try (var r = s.executeQuery()) {
                if (!r.next() || !identityKey.equals(r.getString(6))) return null;
                long remaining = Math.clamp(
                        DIAGNOSTICS_WINDOW_MILLIS - (r.getLong(8) - r.getLong(7)), 0, DIAGNOSTICS_WINDOW_MILLIS);
                return new OwnedExplanation(readExplanation(r), remaining);
            }
        }
    }

    private static RouteExplanation readExplanation(java.sql.ResultSet r) throws SQLException {
        var metadata = JSON.readTree(r.getString(5));
        var skips = new ArrayList<RouteSkip>();
        for (var skip : metadata.path("skips")) {
            skips.add(new RouteSkip(
                    skip.path("provider_id").textValue(), skip.path("reason").textValue()));
        }
        var failures = new ArrayList<RouteAttemptFailure>();
        for (var failure : metadata.path("attempt_failures")) {
            failures.add(new RouteAttemptFailure(
                    failure.path("attempt").intValue(), failure.path("reason").textValue()));
        }
        return new RouteExplanation(r.getString(1), r.getString(2), r.getInt(3), r.getString(4), skips, failures);
    }

    @Override
    public int purgeExpiredExplanations() throws SQLException {
        try (var c = db.getConnection()) {
            // Evaluate PostgreSQL's volatile clock once per statement so the time index can bound the scan.
            var clock = JdbcLlmQuotaStore.clockMillis(c);
            if ("PostgreSQL".equals(c.getMetaData().getDatabaseProductName()))
                clock = "SELECT CAST(" + clock + " AS BIGINT)";
            var expired = "recorded_ms < (" + clock + ")-" + DIAGNOSTICS_WINDOW_MILLIS;
            var ids = new ArrayList<String>();
            try (var select = c.prepareStatement("SELECT request_id FROM clever_llm_route_explanation WHERE " + expired
                            + " ORDER BY recorded_ms LIMIT " + MAX_EXPLANATIONS_PER_PURGE);
                    var rows = select.executeQuery()) {
                while (rows.next()) ids.add(rows.getString(1));
            }
            if (ids.isEmpty()) return 0;
            try (var delete = c.prepareStatement("DELETE FROM clever_llm_route_explanation WHERE " + expired
                    + " AND request_id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")")) {
                for (int i = 0; i < ids.size(); i++) delete.setString(i + 1, ids.get(i));
                return delete.executeUpdate();
            }
        }
    }

    @Override
    public List<Attempt> diagnostics(String scope, String requestId) throws SQLException {
        return diagnostics(scope, requestId, MAX_DIAGNOSTIC_ATTEMPTS);
    }

    @Override
    public List<Attempt> explanationAttempts(String scope, String requestId) throws SQLException {
        return diagnostics(scope, requestId, MAX_EXPLANATION_ATTEMPTS);
    }

    private List<Attempt> diagnostics(String scope, String requestId, int limit) throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                        SELECT attempt_no,route_kind,alias_name,provider_id,provider_model,route_fallback,streaming,
                        COALESCE(route_started_ms,started_ms),outcome,usage_state,duration_ns,first_content_ns,
                        input_tokens,output_tokens,total_tokens,account_id,audio_duration_ms
                        FROM clever_llm_usage
                        WHERE request_id=? AND team_id=?
                          AND COALESCE(route_started_ms,started_ms) >= (%s)-%d
                        ORDER BY attempt_no LIMIT %d
                        """
                                .formatted(JdbcLlmQuotaStore.clockMillis(c), DIAGNOSTICS_WINDOW_MILLIS, limit))) {
            s.setString(1, requestId);
            s.setString(2, scope);
            try (var r = s.executeQuery()) {
                var items = new ArrayList<Attempt>();
                while (r.next()) {
                    items.add(new Attempt(
                            r.getInt(1),
                            r.getString(2),
                            r.getString(3),
                            r.getString(4),
                            r.getString(5),
                            r.getObject(6, Boolean.class),
                            r.getBoolean(7),
                            r.getLong(8),
                            r.getString(9),
                            r.getString(10),
                            r.getObject(11, Long.class),
                            r.getObject(12, Long.class),
                            r.getObject(13, Long.class),
                            r.getObject(14, Long.class),
                            r.getObject(15, Long.class),
                            r.getString(16),
                            r.getObject(17, Long.class)));
                }
                return List.copyOf(items);
            }
        }
    }

    private static final java.util.regex.Pattern UUID_FILTER =
            java.util.regex.Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    @Override
    public List<IdentityUsage> identityUsage(
            String team, long fromMs, long toMs, String requestId, AttributionGroup group, int limit)
            throws SQLException {
        if (team == null || !UUID_FILTER.matcher(team).matches() || limit < 1 || limit > 1001)
            throw new IllegalArgumentException("Invalid usage attribution scope");
        if (requestId == null) {
            if (fromMs < 0 || toMs <= fromMs || toMs > 253402300799999L || toMs - fromMs > 86_400_000L)
                throw new IllegalArgumentException("Invalid usage attribution window");
        } else if (fromMs != 0 || toMs != 0 || !UUID_FILTER.matcher(requestId).matches()) {
            throw new IllegalArgumentException("Invalid usage attribution request");
        }
        // Project omitted dimensions to NULL before grouping. A stream may end after reporting usage.
        String dimensions =
                switch (group) {
                    case IDENTITY ->
                        "attribution_user_key AS user_key, attribution_issuer_key AS issuer_key, attribution_mapping_key AS mapping_key";
                    case USER -> "attribution_user_key AS user_key, NULL AS issuer_key, NULL AS mapping_key";
                    case ISSUER -> "NULL AS user_key, attribution_issuer_key AS issuer_key, NULL AS mapping_key";
                    case MAPPING ->
                        "NULL AS user_key, attribution_issuer_key AS issuer_key, attribution_mapping_key AS mapping_key";
                };
        String filter = requestId == null ? "started_ms >= ? AND started_ms < ?" : "request_id = ?";
        String sql =
                """
                SELECT user_key, issuer_key, mapping_key,
                       COUNT(DISTINCT request_id), COUNT(*),
                       COUNT(CASE WHEN usage_state='provider_reported' THEN 1 END),
                       COUNT(CASE WHEN usage_state IN ('estimated','estimated_incomplete') THEN 1 END),
                       COALESCE(SUM(CASE WHEN usage_state='provider_reported' THEN CAST(input_tokens AS DECIMAL(38,0)) END),0),
                       COALESCE(SUM(CASE WHEN usage_state='provider_reported' THEN CAST(output_tokens AS DECIMAL(38,0)) END),0),
                       COALESCE(SUM(CASE WHEN usage_state='provider_reported' THEN CAST(total_tokens AS DECIMAL(38,0)) END),0),
                       COALESCE(SUM(CASE WHEN usage_state IN ('estimated','estimated_incomplete') THEN CAST(total_tokens AS DECIMAL(38,0)) END),0)
                FROM (SELECT %s, request_id,
                             CASE WHEN usage_state='incomplete' AND total_tokens IS NOT NULL
                                  THEN 'provider_reported' ELSE usage_state END AS usage_state,
                             input_tokens, output_tokens, total_tokens
                      FROM clever_llm_usage WHERE team_id=? AND %s) AS scoped
                GROUP BY user_key, issuer_key, mapping_key
                ORDER BY CASE WHEN user_key IS NULL THEN 0 ELSE 1 END, user_key,
                         CASE WHEN issuer_key IS NULL THEN 0 ELSE 1 END, issuer_key,
                         CASE WHEN mapping_key IS NULL THEN 0 ELSE 1 END, mapping_key
                LIMIT ?
                """
                        .formatted(dimensions, filter);
        try (var connection = db.getConnection();
                var query = connection.prepareStatement(sql)) {
            query.setString(1, team);
            if (requestId == null) {
                query.setLong(2, fromMs);
                query.setLong(3, toMs);
                query.setInt(4, limit);
            } else {
                query.setString(2, requestId);
                query.setInt(3, limit);
            }
            var results = new ArrayList<IdentityUsage>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    results.add(new IdentityUsage(
                            rows.getString(1),
                            rows.getString(2),
                            rows.getString(3),
                            rows.getLong(4),
                            rows.getLong(5),
                            rows.getLong(6),
                            rows.getLong(7),
                            rows.getBigDecimal(8),
                            rows.getBigDecimal(9),
                            rows.getBigDecimal(10),
                            rows.getBigDecimal(11)));
                }
            }
            return List.copyOf(results);
        }
    }

    @Override
    public Aggregate aggregate(String team, String caller, String model, String provider) throws SQLException {
        StringBuilder sql = new StringBuilder(
                """
                SELECT COUNT(DISTINCT request_id), COUNT(*),
                 COUNT(CASE WHEN usage_state='pending' THEN 1 END),
                 COUNT(CASE WHEN usage_state='provider_reported' THEN 1 END),
                 COUNT(CASE WHEN usage_state='unavailable' THEN 1 END),
                 COUNT(CASE WHEN usage_state IN ('incomplete','estimated_incomplete') THEN 1 END),
                 COUNT(CASE WHEN outcome='SUCCESS' THEN 1 END),
                 COUNT(CASE WHEN outcome='CLIENT_CLOSED' THEN 1 END),
                 COUNT(CASE WHEN outcome='TIMEOUT' THEN 1 END),
                 COUNT(CASE WHEN outcome='UPSTREAM_ERROR' THEN 1 END),
                 COUNT(CASE WHEN outcome='SHUTDOWN' THEN 1 END), COUNT(first_content_ns),
                 SUM(CAST(input_tokens AS DECIMAL(38,0))), SUM(CAST(output_tokens AS DECIMAL(38,0))),
                 SUM(CAST(cached_tokens AS DECIMAL(38,0))), SUM(CAST(total_tokens AS DECIMAL(38,0))),
                 SUM(CAST(cache_creation_tokens AS DECIMAL(38,0))),
                 COUNT(CASE WHEN usage_state='estimated' THEN 1 END),
                 COUNT(CASE WHEN usage_state IN ('estimated','estimated_incomplete') THEN 1 END),
                 SUM(CASE WHEN usage_state IN ('estimated','estimated_incomplete') THEN CAST(input_tokens AS DECIMAL(38,0)) END),
                 SUM(CASE WHEN usage_state IN ('estimated','estimated_incomplete') THEN CAST(output_tokens AS DECIMAL(38,0)) END),
                 SUM(CASE WHEN usage_state IN ('estimated','estimated_incomplete') THEN CAST(total_tokens AS DECIMAL(38,0)) END),
                 SUM(CAST(audio_duration_ms AS DECIMAL(38,0)))
                FROM clever_llm_usage u WHERE u.team_id=?
                """);
        var args = new ArrayList<Object>();
        args.add(team);
        try (var c = db.getConnection()) {
            JdbcLlmSpendStore.appendReportFilters(c, sql, args, caller, model, provider);
            try (var s = JdbcLlmSpendStore.statement(c, sql.toString(), args.toArray());
                    var r = s.executeQuery()) {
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
                        r.getBigDecimal(16),
                        r.getBigDecimal(17),
                        new Estimates(
                                r.getLong(18),
                                r.getLong(19),
                                r.getBigDecimal(20),
                                r.getBigDecimal(21),
                                r.getBigDecimal(22)),
                        r.getBigDecimal(23));
            }
        }
    }
}
