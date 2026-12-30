package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/** One owner per attempt key. Never retain admission snapshots for the lifetime of a stream. */
final class LlmAccountingAttempt {
    private final ReentrantLock lock = new ReentrantLock();

    final LlmUsageStore.Key key;
    final String credential;
    final LlmRegistry.Model model;
    final boolean streaming;
    final long leaseMillis;
    final boolean countOnly;
    final LlmRoutingSignal.Attempt route;
    final String account;

    // Written by the reserving thread only, published by activate().
    long started;
    LlmSpendStore.Pricing pricing;
    List<LlmQuotaStore.Scope> quotaScopes = List.of();
    List<JdbcLlmQuotaSnapshot.DeferredRate> rates = List.of();
    boolean quotaTracked;
    boolean budgetChecked;

    private enum Phase {
        RESERVING,
        ACTIVE,
        FINISHING,
        UNTRACKED
    }

    private volatile Phase phase = Phase.RESERVING;

    LlmAccountingAttempt(
            LlmUsageStore.Key key,
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route,
            String account) {
        this.key = key;
        this.credential = credential;
        this.model = route == null || route.budgets() == null
                ? model
                : LlmBudgetTags.resolve(route.budgets().tags(), credential, model);
        this.streaming = streaming;
        this.started = started;
        this.leaseMillis = leaseMillis;
        this.countOnly = countOnly;
        this.route = route == null || (route.quotas() == null && route.budgets() == null)
                ? route
                : new LlmRoutingSignal.Attempt(
                        route.kind(),
                        route.providerVersion(),
                        route.leaseMillis(),
                        route.priceVersion(),
                        route.fallback(),
                        route.selectedPrice(),
                        route.priceCaptured(),
                        null,
                        null,
                        route.attribution());
        this.account = account;
    }

    void activate() {
        phase = Phase.ACTIVE;
    }

    void untracked() {
        phase = Phase.UNTRACKED;
    }

    boolean isUntracked() {
        return phase == Phase.UNTRACKED;
    }

    boolean evict() {
        lock.lock();
        try {
            if (!active()) return false;
            untracked();
            return true;
        } finally {
            lock.unlock();
        }
    }

    boolean active() {
        return phase == Phase.ACTIVE;
    }

    // Synchronize only the claim, never database, journal or publisher calls.
    boolean claimCompletion() {
        lock.lock();
        try {
            if (!active()) return false;
            phase = Phase.FINISHING;
            return true;
        } finally {
            lock.unlock();
        }
    }

    LlmLocalRoutingSignals.Pending observation() {
        return new LlmLocalRoutingSignals.Pending(model, route, streaming, started);
    }

    LlmUsageEvent.AttemptCompleted event(
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio) {
        return new LlmUsageEvent.AttemptCompleted(
                key,
                credential,
                LlmBudgetTags.settled(model),
                streaming,
                started,
                leaseMillis,
                countOnly,
                route,
                account,
                pricing,
                quotaScopes,
                rates,
                outcome,
                counts,
                audioMillis,
                duration,
                first,
                refundable,
                audio);
    }
}
