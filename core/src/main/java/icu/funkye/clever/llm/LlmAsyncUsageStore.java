package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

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
    private final LlmUsageWriteQueue queue;
    private final LlmPriceSnapshot prices;
    private final LlmAsyncExplanationLookup callerExplanations;
    private final Semaphore inFlight = new Semaphore(8192);
    private final ConcurrentHashMap<Key, Started> started = new ConcurrentHashMap<>();
    private final LlmLocalRoutingSignals observations = new LlmLocalRoutingSignals();
    private final LlmLocalQuotaAdmission quotas = new LlmLocalQuotaAdmission();
    private final LlmLocalBudgetAdmission budgets = new LlmLocalBudgetAdmission();

    public LlmAsyncUsageStore(JdbcLlmUsageStore durable, LlmUsageWriteQueue queue, LlmPriceSnapshot prices) {
        this.durable = durable;
        this.queue = queue;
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
                        !countOnly && route.kind() != LlmRoutingSignal.Kind.FUN_ASR);
        if (!admission.admitted()) return admission;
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
        boolean accepted = remember(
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
        if (!accepted) {
            budgets.cancel(key);
            quotas.cancel(key);
            return Admission.DUPLICATE;
        }
        return admission;
    }

    private boolean remember(Key key, Started value) {
        if (started.containsKey(key)) return false;
        if (!inFlight.tryAcquire()) {
            evictExpired();
            if (inFlight.tryAcquire()) return putStarted(key, value);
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

    void submitAccountLimit(LlmUsageWriteQueue.Write write) {
        queue.submit(write);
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
        budgets.finish(key, counts, audioMillis, refundable);
        if (event == null) return true;
        inFlight.release();
        observations.completed(
                new LlmLocalRoutingSignals.Pending(event.model(), event.route(), event.streaming(), event.started()),
                outcome,
                duration,
                first);
        queue.submit(() -> {
            durable.recordDeferred(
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
                    event.rates());
            if (audio) durable.finishAudio(key, outcome, audioMillis, duration, first, refundable);
            else durable.finish(key, outcome, counts, duration, first, refundable);
        });
        return true;
    }

    @Override
    public void saveExplanation(String requestId, ExplanationOwner owner, RouteExplanation explanation) {
        callerExplanations.remember(requestId, owner, explanation);
        queue.submit(() -> durable.saveExplanation(requestId, owner, explanation));
    }

    @Override
    public void finishGuardedStreamExplanation(String scope, String requestId, GuardedStreamOutcome outcome) {
        callerExplanations.finish(scope, requestId, outcome);
        queue.submit(() -> durable.finishGuardedStreamExplanation(scope, requestId, outcome));
    }

    LlmAsyncExplanationLookup.View callerExplanation(String scope, String requestId, String identityKey) {
        return callerExplanations.lookup(scope, requestId, identityKey);
    }

    @Override
    public void close() {
        callerExplanations.close();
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
