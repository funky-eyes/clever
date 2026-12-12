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

/** Gateway-local routing and rate tracking. Usage delivery is asynchronous unless database mode is selected. */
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
    private final LlmUsageWriteQueue queue;
    private final LlmBillingHealth health;
    private final LlmUsageJournal journal;
    private final LlmUsageEventPublisher publisher;
    private final LlmPriceSnapshot prices;
    private final LlmAsyncExplanationLookup callerExplanations;
    private final Semaphore inFlight = new Semaphore(8192);
    private final ConcurrentHashMap<Key, Started> started = new ConcurrentHashMap<>();
    private final LlmLocalRoutingSignals observations = new LlmLocalRoutingSignals();
    private final LlmLocalQuotaAdmission quotas;
    private final LlmDatabaseAccounting database;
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
        return configured(
                durable,
                queue,
                prices,
                RuntimeSettings.getenv(),
                config.databaseDialect() + "\0" + config.databaseUrl(),
                metrics);
    }

    static LlmAsyncUsageStore configured(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            Map<String, String> settings,
            String backend,
            PlatformRuntimeMetrics metrics)
            throws IOException {
        var mode = LlmAccountingMode.from(settings);
        var database = mode == LlmAccountingMode.DATABASE ? new LlmDatabaseAccounting(durable, metrics) : null;
        var health = LlmBillingHealth.configured(settings);
        var budgets = new LlmLocalBudgetAdmission(health);
        var jdbc = new LlmJdbcUsageEventConsumer(durable);
        var journal = LlmUsageJournal.open(
                settings,
                database == null ? backend : backend + "\0database",
                database != null
                        ? event -> database.recover((LlmUsageEvent.AttemptCompleted) event)
                        : event -> {
                            budgets.writing(((LlmUsageEvent.AttemptCompleted) event).key());
                            jdbc.accept(event);
                        },
                health,
                metrics);
        return new LlmAsyncUsageStore(durable, queue, prices, null, health, journal, budgets, database);
    }

    LlmAsyncUsageStore(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher publisher,
            LlmBillingHealth health,
            LlmUsageJournal journal) {
        this(durable, queue, prices, publisher, health, journal, new LlmLocalBudgetAdmission(health), null);
    }

    private LlmAsyncUsageStore(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher publisher,
            LlmBillingHealth health,
            LlmUsageJournal journal,
            LlmLocalBudgetAdmission budgets,
            LlmDatabaseAccounting database) {
        this.database = database;
        this.quotas = new LlmLocalQuotaAdmission(database != null);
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
        return beginRoutedAdmission(key, credential, model, streaming, start, leaseMillis, false, null, null)
                .admitted();
    }

    @Override
    public boolean beginCount(Key key, String credential, LlmRegistry.Model model, long start, long leaseMillis) {
        return beginRoutedAdmission(key, credential, model, false, start, leaseMillis, true, null, null)
                .admitted();
    }

    @Override
    public boolean beginRouted(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long start,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route) {
        return beginRouted(key, credential, model, streaming, start, leaseMillis, countOnly, route, null);
    }

    @Override
    public boolean beginRouted(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long start,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route,
            String account) {
        return beginRoutedAdmission(key, credential, model, streaming, start, leaseMillis, countOnly, route, account)
                .admitted();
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
                        database == null && !countOnly && route.kind() != LlmRoutingSignal.Kind.FUN_ASR);
        if (!admission.admitted()) return admission;
        if (database != null) {
            return reserveDatabase(
                    key, credential, model, streaming, start, leaseMillis, countOnly, route, account, admission);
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

    private Admission reserveDatabase(
            Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long start,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route,
            String account,
            Admission admission) {
        var pending = new Started(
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
        boolean registered = false;
        boolean committed = false;
        try {
            registered = remember(key, pending);
            if (!registered) return Admission.DUPLICATE;
            committed = durable.beginWithLocalRates(
                            key, credential, model, streaming, start, leaseMillis, countOnly, route, account)
                    .admitted();
            return committed ? admission : Admission.DUPLICATE;
        } catch (SQLException unavailable) {
            throw new LlmBillingHealth.Unverified();
        } finally {
            if (!committed) {
                if (registered && started.remove(key, pending)) {
                    inFlight.release();
                    if (journal != null) journal.cancel();
                }
                quotas.cancel(key);
            }
        }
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
            // A live stream can outlast its routing lease. Never forget a committed reservation.
            if (database != null) throw new LlmBillingHealth.Unverified();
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
        if (database == null) budgets.finish(key, counts, audioMillis, refundable, event != null && !event.countOnly());
        if (event == null) return database == null && journal == null;
        inFlight.release();
        observations.completed(
                new LlmLocalRoutingSignals.Pending(event.model(), event.route(), event.streaming(), event.started()),
                outcome,
                duration,
                first);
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
        if (database != null) return database.complete(completed, journal, queue);
        if (journal != null) return journal.publish(completed);
        if (!publisher.publish(completed) && !completed.countOnly()) {
            budgets.writing(key);
            health.failed();
        }
        return true;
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
