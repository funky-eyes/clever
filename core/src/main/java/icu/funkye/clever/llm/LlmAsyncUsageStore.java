package icu.funkye.clever.llm;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

/** Submits complete attempt records for background persistence. */
public final class LlmAsyncUsageStore implements LlmUsageStore, AutoCloseable {
    private record Started(
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route,
            String account,
            LlmSpendStore.Pricing pricing,
            List<LlmQuotaStore.Scope> quotaScopes,
            List<icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.DeferredRate> rates) {}

    private final JdbcLlmUsageStore durable;
    private final boolean databaseAccounting;
    private final LlmUsageWriteQueue queue;
    private final LlmBillingHealth health;
    private final LlmUsageJournal journal;
    private final LlmUsageEventPublisher publisher;
    private final LlmPriceSnapshot prices;
    private final LlmAsyncExplanationLookup callerExplanations;
    private final Semaphore inFlight = new Semaphore(8192);
    private final ConcurrentHashMap<Key, Started> started = new ConcurrentHashMap<>();
    private final LlmLocalRoutingSignals observations = new LlmLocalRoutingSignals();
    private final LlmLocalQuotaAdmission quotas = new LlmLocalQuotaAdmission();
    private final LlmLocalBudgetAdmission budgets;

    private record AccountGroup(String providerId, String accountId) {}

    public LlmAsyncUsageStore(JdbcLlmUsageStore durable, LlmUsageWriteQueue queue, LlmPriceSnapshot prices) {
        this(durable, queue, prices, null);
    }

    /** A supplied publisher may deliver typed events to a different consumer implementation. */
    public LlmAsyncUsageStore(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher publisher) {
        this(durable, queue, prices, publisher, LlmBillingHealth.fromSystem(), null);
    }

    public static LlmAsyncUsageStore fromSystem(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            CleverConfig config,
            PlatformRuntimeMetrics metrics)
            throws IOException {
        if ("database".equals(RuntimeSettings.getenv("CLEVER_LLM_ACCOUNTING_MODE")))
            return database(durable, queue, prices);
        var health = LlmBillingHealth.fromSystem();
        var budgets = new LlmLocalBudgetAdmission(health);
        var jdbc = new LlmJdbcUsageEventConsumer(durable);
        var journal = LlmUsageJournal.open(
                RuntimeSettings.getenv(),
                config.databaseDialect() + "\0" + config.databaseUrl(),
                event -> {
                    budgets.writing(((LlmUsageEvent.AttemptCompleted) event).key());
                    jdbc.accept(event);
                },
                health,
                metrics);
        return new LlmAsyncUsageStore(durable, queue, prices, null, health, journal, budgets, false);
    }

    static LlmAsyncUsageStore database(JdbcLlmUsageStore durable, LlmUsageWriteQueue queue, LlmPriceSnapshot prices) {
        var health = LlmBillingHealth.fromSystem();
        return new LlmAsyncUsageStore(
                durable, queue, prices, null, health, null, new LlmLocalBudgetAdmission(health), true);
    }

    LlmAsyncUsageStore(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher publisher,
            LlmBillingHealth health,
            LlmUsageJournal journal) {
        this(durable, queue, prices, publisher, health, journal, new LlmLocalBudgetAdmission(health), false);
    }

    private LlmAsyncUsageStore(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher publisher,
            LlmBillingHealth health,
            LlmUsageJournal journal,
            LlmLocalBudgetAdmission budgets,
            boolean databaseAccounting) {
        this.databaseAccounting = databaseAccounting;
        this.journal = journal;
        this.health = health;
        this.budgets = budgets;
        this.durable = durable;
        this.queue = queue;
        if (publisher == null) {
            var consumer = new LlmJdbcUsageEventConsumer(durable);
            this.publisher = queue.publisher(event -> {
                if (event instanceof LlmUsageEvent.AttemptCompleted attempt && !attempt.countOnly()) {
                    budgets.writing(attempt.key());
                    try {
                        consumer.accept(event);
                        // Only a write that included the spend ledger demonstrates billing recovery.
                        if (attempt.pricing() != null
                                && attempt.pricing().price() != null
                                && (attempt.route() == null
                                        || attempt.route().kind() != LlmRoutingSignal.Kind.PASSTHROUGH)) {
                            health.delivered();
                        }
                    } catch (SQLException | RuntimeException failure) {
                        health.failed();
                        throw failure;
                    }
                } else {
                    consumer.accept(event);
                }
            });
        } else {
            this.publisher = event -> {
                try {
                    if (event instanceof LlmUsageEvent.AttemptCompleted attempt) budgets.writing(attempt.key());
                    if (publisher.publish(event)) return true;
                } catch (RuntimeException unavailable) {
                    // An unavailable publisher must not fail the data-plane request.
                }
                queue.drop();
                return false;
            };
        }
        this.prices = prices;
        this.callerExplanations = new LlmAsyncExplanationLookup(durable);
    }

    @Override
    public boolean begin(Key key, String credential, LlmRegistry.Model model, boolean streaming, long start) {
        return begin(key, credential, model, streaming, start, 61_000);
    }

    @Override
    public boolean begin(
            Key key, String credential, LlmRegistry.Model model, boolean streaming, long start, long leaseMillis) {
        if (databaseAccounting)
            return beginRoutedAdmission(key, credential, model, streaming, start, leaseMillis, false, null, null)
                    .admitted();
        return remember(
                key,
                new Started(
                        credential,
                        model,
                        streaming,
                        start,
                        leaseMillis,
                        false,
                        null,
                        null,
                        prices.get(model),
                        List.of(),
                        List.of()));
    }

    @Override
    public boolean beginCount(Key key, String credential, LlmRegistry.Model model, long start, long leaseMillis) {
        if (databaseAccounting)
            return beginRoutedAdmission(key, credential, model, false, start, leaseMillis, true, null, null)
                    .admitted();
        return remember(
                key,
                new Started(
                        credential, model, false, start, leaseMillis, true, null, null, null, List.of(), List.of()));
    }

    @Override
    public Admission beginRoutedAdmission(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long start,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route,
            String account) {
        Admission admission = route == null || route.quotas() == null
                ? Admission.ADMITTED
                : quotas.begin(
                        route.quotas(),
                        key,
                        credential,
                        model,
                        start,
                        leaseMillis,
                        !databaseAccounting && !countOnly && route.kind() != LlmRoutingSignal.Kind.FUN_ASR);
        if (!admission.admitted()) return admission;
        if (databaseAccounting) {
            var event = new Started(
                    credential,
                    model,
                    streaming,
                    start,
                    leaseMillis,
                    countOnly,
                    route == null ? null : route.withQuotas(null).withBudgets(null),
                    account,
                    null,
                    List.of(),
                    List.of());
            if (!inFlight.tryAcquire() || !putStarted(key, event)) {
                quotas.cancel(key);
                return Admission.DUPLICATE;
            }
            boolean committed = false;
            try {
                committed = durable.beginAccounting(
                                key, credential, model, streaming, start, leaseMillis, countOnly, route, account)
                        .admitted();
                return committed ? admission : Admission.DUPLICATE;
            } catch (SQLException unavailable) {
                // An ambiguous commit must never authorize dispatch. Leave any committed row pending.
                return Admission.DUPLICATE;
            } finally {
                if (!committed) {
                    if (started.remove(key, event)) inFlight.release();
                    quotas.cancel(key);
                }
            }
        }
        var pricing =
                countOnly ? null : route != null && route.priceCaptured() ? route.selectedPrice() : prices.get(model);
        boolean reserveBudget = route != null
                && route.budgets() != null
                && (route.kind() == LlmRoutingSignal.Kind.FUN_ASR
                        || !countOnly && route.kind() != LlmRoutingSignal.Kind.PASSTHROUGH);
        if (reserveBudget) {
            try {
                if (!budgets.begin(
                        route.budgets(), key, credential, model, pricing, route.kind(), start, leaseMillis)) {
                    quotas.cancel(key);
                    return Admission.DUPLICATE;
                }
            } catch (RuntimeException failure) {
                quotas.cancel(key);
                throw failure;
            }
        }
        var scopes = new java.util.ArrayList<LlmQuotaStore.Scope>();
        var rates = new java.util.ArrayList<icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.DeferredRate>();
        if (route != null && route.quotas() != null) {
            for (var scope : LlmQuotaStore.Scope.values()) {
                var target =
                        switch (scope) {
                            case CALLER -> credential;
                            case MODEL -> model.id();
                            case TARGET -> model.providerId();
                        };
                if (route.quotas()
                        .limits()
                        .containsKey(new icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.Key(
                                model.teamId(), scope, target))) scopes.add(scope);
            }
            for (var policy : route.quotas().policies().getOrDefault(model.teamId(), List.of())) {
                var rule = policy.definition();
                if (rule.match().includes(credential, model) && rule.active(java.time.Instant.ofEpochMilli(start)))
                    rates.add(new icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.DeferredRate(
                            policy.id(),
                            policy.version(),
                            rule.group().bucket(model.teamId(), credential),
                            rule.window(),
                            rule.window().slot(start)));
            }
        }
        boolean accepted;
        try {
            accepted = remember(
                    key,
                    new Started(
                            credential,
                            model,
                            streaming,
                            start,
                            leaseMillis,
                            countOnly,
                            route == null ? null : route.withQuotas(null).withBudgets(null),
                            account,
                            pricing,
                            List.copyOf(scopes),
                            List.copyOf(rates)));
        } catch (LlmBillingHealth.Unverified unavailable) {
            budgets.cancel(key);
            quotas.cancel(key);
            throw unavailable;
        }
        if (!accepted) {
            budgets.cancel(key);
            quotas.cancel(key);
            return Admission.DUPLICATE;
        }
        return admission;
    }

    private boolean remember(Key key, Started value) {
        if (started.containsKey(key)) return false;
        if (journal != null) {
            // A slow stream must keep its reservation even past the routing lease.
            if (!inFlight.tryAcquire()) throw new LlmBillingHealth.Unverified();
            if (!journal.reserve()) {
                inFlight.release();
                throw new LlmBillingHealth.Unverified();
            }
            if (putStarted(key, value)) return true;
            journal.cancel();
            return false;
        }
        if (!inFlight.tryAcquire()) {
            evictExpired();
            if (inFlight.tryAcquire()) return putStarted(key, value);
            if (!value.countOnly()) health.failed();
            queue.drop();
            return true;
        }
        return putStarted(key, value);
    }

    private boolean putStarted(Key key, Started value) {
        if (started.putIfAbsent(key, value) != null) {
            inFlight.release();
            return false;
        }
        return true;
    }

    private void evictExpired() {
        long now = System.currentTimeMillis();
        started.forEach((key, event) -> {
            long age = now - event.started();
            if (age >= 0 && age >= event.leaseMillis() && started.remove(key, event)) {
                inFlight.release();
                if (!event.countOnly()) health.failed();
                queue.drop();
            }
        });
    }

    /** Reads this replica's live attempts without borrowing a database connection. */
    public Map<String, LlmRoutingSignal> routingSignals(
            List<LlmRegistry.Route> routes,
            LlmRoutingSignal.Kind kind,
            boolean streaming,
            Function<LlmRegistry.Route, LlmSpendStore.Pricing> prices) {
        var pending = started.values().stream()
                .map(event -> new LlmLocalRoutingSignals.Pending(
                        event.model(), event.route(), event.streaming(), event.started()))
                .toList();
        return observations.read(routes, kind, streaming, pending, prices, System.currentTimeMillis());
    }

    void submitAccountLimit(String providerId, String accountId, LlmUsageWriteQueue.Write write) {
        queue.submitLocal(new AccountGroup(providerId, accountId), write);
    }

    @Override
    public boolean finish(Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long first) {
        return finish(key, outcome, counts, duration, first, false);
    }

    @Override
    public boolean finish(
            Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long first, boolean refundable) {
        return complete(key, outcome, counts, null, duration, first, refundable, false);
    }

    @Override
    public boolean finishAudio(
            Key key, LlmStreamOutcome outcome, Long audioMillis, long duration, Long first, boolean refundable) {
        return complete(key, outcome, null, audioMillis, duration, first, refundable, true);
    }

    private boolean complete(
            Key key,
            LlmStreamOutcome outcome,
            Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio) {
        var event = started.remove(key);
        quotas.finish(key, counts);
        if (event != null) {
            inFlight.release();
            observations.completed(
                    new LlmLocalRoutingSignals.Pending(
                            event.model(), event.route(), event.streaming(), event.started()),
                    outcome,
                    duration,
                    first);
        }
        if (databaseAccounting) {
            try {
                return settle(key, outcome, counts, audioMillis, duration, first, refundable, audio);
            } catch (SQLException unavailable) {
                // Repeat only the idempotent settlement. A lost commit acknowledgement is safe to replay.
                queue.submitLocal(
                        key.requestId(),
                        () -> settle(key, outcome, counts, audioMillis, duration, first, refundable, audio));
                return false;
            }
        }
        budgets.finish(key, counts, audioMillis, refundable, event != null && !event.countOnly());
        if (event == null) return journal == null;
        var completed = new LlmUsageEvent.AttemptCompleted(
                key,
                event.credential(),
                event.model(),
                event.streaming(),
                event.started(),
                event.leaseMillis(),
                event.countOnly(),
                event.route(),
                event.account(),
                event.pricing(),
                event.quotaScopes(),
                event.rates(),
                outcome,
                counts,
                audioMillis,
                duration,
                first,
                refundable,
                audio);
        if (journal != null) return journal.publish(completed);
        if (!publisher.publish(completed) && !completed.countOnly()) {
            budgets.writing(key);
            health.failed();
        }
        return true;
    }

    private boolean settle(
            Key key,
            LlmStreamOutcome outcome,
            Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio)
            throws SQLException {
        return audio
                ? durable.finishAudio(key, outcome, audioMillis, duration, first, refundable)
                : durable.finish(key, outcome, counts, duration, first, refundable);
    }

    @Override
    public void saveExplanation(String requestId, ExplanationOwner owner, RouteExplanation explanation) {
        callerExplanations.remember(requestId, owner, explanation);
        publisher.publish(new LlmUsageEvent.ExplanationCreated(requestId, owner, explanation));
    }

    @Override
    public void finishGuardedStreamExplanation(ExplanationOwner owner, String requestId, GuardedStreamOutcome outcome) {
        callerExplanations.finish(owner, requestId, outcome);
        publisher.publish(new LlmUsageEvent.ExplanationFinished(owner, requestId, outcome));
    }

    /** The trusted legacy scope-only API retains its historical durable update semantics. */
    @Override
    public void finishGuardedStreamExplanation(String scope, String requestId, GuardedStreamOutcome outcome) {
        var owner = callerExplanations.owner(scope, requestId);
        if (owner != null) callerExplanations.finish(owner, requestId, outcome);
        publisher.publish(new LlmUsageEvent.LegacyExplanationFinished(scope, requestId, outcome));
    }

    LlmAsyncExplanationLookup.View callerExplanation(String scope, String requestId, String identityKey) {
        return callerExplanations.lookup(scope, requestId, identityKey);
    }

    @Override
    public void close() {
        try {
            callerExplanations.close();
        } finally {
            if (journal != null) journal.close();
        }
    }

    @Override
    public RouteExplanation explanation(String scope, String requestId, String identityKey, String subject)
            throws SQLException {
        return durable.explanation(scope, requestId, identityKey, subject);
    }

    @Override
    public Aggregate aggregate(String team, String caller, String model, String provider) throws SQLException {
        return durable.aggregate(team, caller, model, provider);
    }

    @Override
    public int purgeExpiredExplanations() throws SQLException {
        return durable.purgeExpiredExplanations();
    }

    @Override
    public LlmSpendStore spend() {
        return durable.spend();
    }
}
