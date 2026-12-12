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
    private final JdbcLlmUsageStore durable;
    private final LlmUsageWriteQueue queue;
    private final LlmUsageJournal journal;
    private final LlmUsageEventPublisher publisher;
    private final LlmAsyncExplanationLookup callerExplanations;
    private final Semaphore inFlight = new Semaphore(8192);
    private final ConcurrentHashMap<Key, LlmAccountingAttempt> started = new ConcurrentHashMap<>();
    private final LlmLocalRoutingSignals observations = new LlmLocalRoutingSignals();
    private final LlmAccountingStrategy accounting;
    private final boolean bestEffort;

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
        var health = LlmBillingHealth.configured(settings);
        LlmAccountingStrategy accounting =
                switch (LlmAccountingMode.from(settings)) {
                    case LOCAL -> new LlmLocalAccounting(durable, queue, prices, null, health);
                    case DATABASE -> new LlmDatabaseAccounting(durable, metrics, queue);
                };
        var journal = LlmUsageJournal.open(
                settings,
                accounting.journalBinding(backend),
                event -> accounting.replay((LlmUsageEvent.AttemptCompleted) event),
                health,
                metrics);
        return new LlmAsyncUsageStore(
                durable, queue, accounting, journal, queue.publisher(new LlmJdbcUsageEventConsumer(durable)));
    }

    LlmAsyncUsageStore(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher publisher,
            LlmBillingHealth health,
            LlmUsageJournal journal) {
        this(durable, queue, new LlmLocalAccounting(durable, queue, prices, publisher, health), journal);
    }

    private LlmAsyncUsageStore(
            JdbcLlmUsageStore durable, LlmUsageWriteQueue queue, LlmLocalAccounting local, LlmUsageJournal journal) {
        this(durable, queue, local, journal, local.publisher());
    }

    private LlmAsyncUsageStore(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmAccountingStrategy accounting,
            LlmUsageJournal journal,
            LlmUsageEventPublisher publisher) {
        this.durable = durable;
        this.queue = queue;
        this.accounting = accounting;
        this.journal = journal;
        this.bestEffort = journal == null && accounting.permitsUntracked();
        this.publisher = publisher;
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
        var attempt = new LlmAccountingAttempt(
                key, credential, model, streaming, start, leaseMillis, countOnly, route, account);
        if (started.putIfAbsent(key, attempt) != null) return Admission.DUPLICATE;
        return admit(attempt, route);
    }

    private Admission admit(LlmAccountingAttempt attempt, LlmRoutingSignal.Attempt route) {
        boolean tracked = false;
        boolean reserved = false;
        boolean active = false;
        try {
            tracked = inFlight.tryAcquire();
            if (!tracked && !bestEffort) throw new LlmBillingHealth.Unverified();
            if (journal != null) {
                reserved = journal.reserve();
                if (!reserved) throw new LlmBillingHealth.Unverified();
            }
            var admission = accounting.admit(attempt, route);
            if (admission.admitted()) {
                // Refused requests must never evict another attempt. Only best-effort local delivery can reach this.
                if (!tracked) {
                    evictExpired();
                    tracked = inFlight.tryAcquire();
                }
                if (tracked) {
                    attempt.activate();
                    active = true;
                } else {
                    attempt.untracked();
                    accounting.dropped(attempt.countOnly);
                }
            }
            return admission;
        } finally {
            if (!active) {
                if (reserved) journal.cancel();
                if (tracked) inFlight.release();
                started.remove(attempt.key, attempt);
            }
        }
    }

    private void evictExpired() {
        long now = System.currentTimeMillis();
        started.forEach((key, attempt) -> {
            long age = now - attempt.started;
            if (age >= 0 && age >= attempt.leaseMillis && attempt.evict()) {
                started.remove(key, attempt);
                inFlight.release();
                accounting.dropped(attempt.countOnly);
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
                .filter(LlmAccountingAttempt::active)
                .map(LlmAccountingAttempt::observation)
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
        var attempt = started.get(key);
        if (attempt == null || !attempt.claimCompletion()) {
            return bestEffort
                    && (attempt == null || attempt.isUntracked())
                    && accounting.finishUntracked(key, counts, audioMillis, refundable);
        }
        try {
            accounting.releaseRates(attempt, counts);
            observations.completed(attempt.observation(), outcome, duration, first);
            return accounting.settle(
                    attempt, outcome, counts, audioMillis, duration, first, refundable, audio, journal);
        } finally {
            started.remove(key, attempt);
            inFlight.release();
        }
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
