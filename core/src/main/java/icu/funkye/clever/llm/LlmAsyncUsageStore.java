package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/** Submits complete attempt records for background persistence. */
public final class LlmAsyncUsageStore implements LlmUsageStore {
    private record Started(
            String credential,
            LlmRegistry.Model model,
            boolean streaming,
            long started,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route,
            String account,
            LlmSpendStore.Pricing pricing) {}

    private final JdbcLlmUsageStore durable;
    private final LlmUsageWriteQueue queue;
    private final LlmPriceSnapshot prices;
    private final Semaphore inFlight = new Semaphore(8192);
    private final ConcurrentHashMap<Key, Started> started = new ConcurrentHashMap<>();

    public LlmAsyncUsageStore(JdbcLlmUsageStore durable, LlmUsageWriteQueue queue, LlmPriceSnapshot prices) {
        this.durable = durable;
        this.queue = queue;
        this.prices = prices;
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
                new Started(credential, model, streaming, start, leaseMillis, false, null, null, prices.get(model)));
    }

    @Override
    public boolean beginCount(Key key, String credential, LlmRegistry.Model model, long start, long leaseMillis) {
        return remember(key, new Started(credential, model, false, start, leaseMillis, true, null, null, null));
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
        remember(
                key,
                new Started(
                        credential,
                        model,
                        streaming,
                        start,
                        leaseMillis,
                        countOnly,
                        route,
                        account,
                        countOnly ? null : prices.get(model)));
        return Admission.ADMITTED;
    }

    private boolean remember(Key key, Started value) {
        if (!inFlight.tryAcquire()) {
            queue.drop();
            return true;
        }
        if (started.putIfAbsent(key, value) != null) inFlight.release();
        return true;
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
        if (event == null) return true;
        inFlight.release();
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
                    event.pricing());
            if (audio) durable.finishAudio(key, outcome, audioMillis, duration, first, refundable);
            else durable.finish(key, outcome, counts, duration, first, refundable);
        });
        return true;
    }

    @Override
    public void saveExplanation(String requestId, ExplanationOwner owner, RouteExplanation explanation) {
        queue.submit(() -> durable.saveExplanation(requestId, owner, explanation));
    }

    @Override
    public void finishGuardedStreamExplanation(String scope, String requestId, GuardedStreamOutcome outcome) {
        queue.submit(() -> durable.finishGuardedStreamExplanation(scope, requestId, outcome));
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
