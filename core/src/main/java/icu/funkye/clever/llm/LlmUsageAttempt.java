package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import tools.jackson.databind.JsonNode;

import java.sql.SQLException;
import java.util.concurrent.Executor;

/** Only the gateway key and numeric measurements survive transport completion. */
final class LlmUsageAttempt {
    private static final System.Logger LOG = System.getLogger(LlmUsageAttempt.class.getName());
    private static final ScopedValue<LlmRoutingSignal.Attempt> ROUTE = ScopedValue.newInstance();
    private final LlmUsageStore store;
    private final LlmUsageStore.Key key;
    private final PlatformRuntimeMetrics metrics;
    private final long started = System.nanoTime();
    private volatile Long firstContent;
    private volatile boolean dispatched;
    private LlmUsageEstimator estimator;

    private LlmUsageAttempt(LlmUsageStore store, LlmUsageStore.Key key, PlatformRuntimeMetrics metrics) {
        this.store = store;
        this.key = key;
        this.metrics = metrics;
    }

    static <T> T withRoute(LlmRoutingSignal.Attempt attempt, ScopedValue.CallableOp<T, Exception> dispatch)
            throws Exception {
        return ScopedValue.where(ROUTE, attempt).call(dispatch);
    }

    static LlmUsageAttempt begin(
            LlmUsageStore store,
            LlmUsageStore.Key key,
            String credential,
            LlmRegistry.Model model,
            boolean stream,
            long leaseMillis,
            PlatformRuntimeMetrics metrics) {
        return begin(store, key, credential, model, stream, leaseMillis, metrics, false);
    }

    static LlmUsageAttempt beginCount(
            LlmUsageStore store,
            LlmUsageStore.Key key,
            String credential,
            LlmRegistry.Model model,
            long leaseMillis,
            PlatformRuntimeMetrics metrics) {
        return begin(store, key, credential, model, false, leaseMillis, metrics, true);
    }

    private static LlmUsageAttempt begin(
            LlmUsageStore store,
            LlmUsageStore.Key key,
            String credential,
            LlmRegistry.Model model,
            boolean stream,
            long leaseMillis,
            PlatformRuntimeMetrics metrics,
            boolean countOnly) {
        try {
            long started = System.currentTimeMillis();
            boolean admitted = ROUTE.isBound()
                    ? store.beginRouted(key, credential, model, stream, started, leaseMillis, countOnly, ROUTE.get())
                    : countOnly
                            ? store.beginCount(key, credential, model, started, leaseMillis)
                            : store.begin(key, credential, model, stream, started, leaseMillis);
            if (!admitted) throw unavailable();
        } catch (SQLException e) {
            throw unavailable();
        }
        metrics.llmAttemptStarted(key.attempt());
        return new LlmUsageAttempt(store, key, metrics);
    }

    private static OpenAiApi.Failure unavailable() {
        return new OpenAiApi.Failure(
                503, "server_error", "usage_unavailable", null, "Usage accounting is temporarily unavailable.");
    }

    void dispatched() {
        dispatched = true;
    }

    void content() {
        if (firstContent == null) firstContent = System.nanoTime() - started;
    }

    synchronized void expectChat(JsonNode body, String model, boolean azure) {
        estimator = LlmUsageEstimator.chat(body, model, azure);
    }

    synchronized void observedChat(JsonNode message) {
        if (estimator != null) estimator.observe(message);
    }

    private synchronized LlmUsageStore.Counts finalCounts(LlmUsageStore.Counts reported) {
        return reported != null || !dispatched || estimator == null ? reported : estimator.counts();
    }

    void finish(LlmStreamOutcome outcome, LlmUsageStore.Counts counts, Executor executor) {
        long duration = System.nanoTime() - started;
        Long first = firstContent;
        boolean refundable = !dispatched;
        var measured = finalCounts(counts);
        if (executor == null) persist(outcome, measured, duration, first, refundable);
        else executor.execute(() -> persist(outcome, measured, duration, first, refundable));
    }

    void finishBeforeRetry(LlmStreamOutcome outcome, boolean refundable) {
        if (!persist(outcome, null, System.nanoTime() - started, firstContent, refundable || !dispatched))
            throw unavailable();
    }

    private boolean persist(
            LlmStreamOutcome outcome, LlmUsageStore.Counts counts, long duration, Long first, boolean refundable) {
        try {
            if (store.finish(key, outcome, counts, duration, first, refundable)) {
                metrics.llmAttemptFinished(outcome, duration, first);
                if (counts != null && !counts.estimated())
                    metrics.llmKnownTokens(counts.input(), counts.output(), counts.cached(), counts.total());
                return true;
            }
            return false;
        } catch (SQLException e) {
            metrics.llmUsageWriteFailed();
            LOG.log(System.Logger.Level.ERROR, "LLM usage finalization failed; attempt remains pending");
            return false;
        }
    }
}
