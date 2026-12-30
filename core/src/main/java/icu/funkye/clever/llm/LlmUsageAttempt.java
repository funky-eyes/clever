package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.RequestBinding;
import tools.jackson.databind.JsonNode;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** Only the gateway key and numeric measurements survive transport completion. */
final class LlmUsageAttempt {
    private final ReentrantLock lock = new ReentrantLock();

    private static final System.Logger LOG = System.getLogger(LlmUsageAttempt.class.getName());
    private static final RequestBinding<RoutedAttempt> ROUTE = new RequestBinding<>();
    private static final Pattern TRACE_MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,254}");

    private record RoutedAttempt(
            LlmRoutingSignal.Attempt observation,
            TelemetryTracer telemetry,
            String adapter,
            String accountId,
            LlmHeadroomEstimates headroom,
            LlmRequestQuota.Ticket ticket,
            boolean ensemble) {
        LlmUsageStore.Admission admit(
                LlmUsageStore store,
                LlmUsageStore.Key key,
                String credential,
                LlmRegistry.Model model,
                boolean stream,
                long started,
                long leaseMillis,
                boolean countOnly)
                throws SQLException {
            if (ticket != null && store instanceof LlmAsyncUsageStore async)
                return async.beginRoutedAdmission(
                        key,
                        credential,
                        model,
                        stream,
                        started,
                        leaseMillis,
                        countOnly,
                        observation,
                        accountId,
                        ticket);
            // Only the asynchronous store performs the per-gateway admission handshake.
            if (ticket != null) ticket.discard();
            return store.beginRoutedAdmission(
                    key, credential, model, stream, started, leaseMillis, countOnly, observation, accountId);
        }
    }

    private final LlmUsageStore store;
    private final LlmUsageStore.Key key;
    private final PlatformRuntimeMetrics metrics;
    private final long started = System.nanoTime();
    private volatile Long firstContent;
    private volatile boolean dispatched;
    private LlmUsageEstimator estimator;
    private TelemetryTracer.SpanScope span;
    private LlmSseSummary sse;

    private LlmUsageAttempt(
            LlmUsageStore store,
            LlmUsageStore.Key key,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer.SpanScope span) {
        this.store = store;
        this.key = key;
        this.metrics = metrics;
        this.span = span;
    }

    static <T> T withRoute(
            LlmRoutingSignal.Attempt attempt,
            TelemetryTracer telemetry,
            String adapter,
            java.util.concurrent.Callable<T> dispatch)
            throws Exception {
        return withRoute(attempt, telemetry, adapter, null, dispatch);
    }

    static <T> T withRoute(
            LlmRoutingSignal.Attempt attempt,
            TelemetryTracer telemetry,
            String adapter,
            String accountId,
            java.util.concurrent.Callable<T> dispatch)
            throws Exception {
        return withRoute(attempt, telemetry, adapter, accountId, null, dispatch);
    }

    static <T> T withRoute(
            LlmRoutingSignal.Attempt attempt,
            TelemetryTracer telemetry,
            String adapter,
            String accountId,
            LlmHeadroomEstimates headroom,
            java.util.concurrent.Callable<T> dispatch)
            throws Exception {
        return withRoute(attempt, telemetry, adapter, accountId, headroom, null, dispatch);
    }

    static <T> T withRoute(
            LlmRoutingSignal.Attempt attempt,
            TelemetryTracer telemetry,
            String adapter,
            String accountId,
            LlmHeadroomEstimates headroom,
            LlmRequestQuota.Ticket ticket,
            java.util.concurrent.Callable<T> dispatch)
            throws Exception {
        try {
            if (headroom != null) headroom.beginAttempt();
            return ROUTE.call(
                    new RoutedAttempt(attempt, telemetry, adapter, accountId, headroom, ticket, false), dispatch);
        } finally {
            // Dispatch may have stopped before it had a chance to begin accounting.
            if (ticket != null) ticket.discard();
        }
    }

    static <T> T withEnsembleRoute(
            LlmRoutingSignal.Attempt attempt,
            TelemetryTracer telemetry,
            String adapter,
            java.util.concurrent.Callable<T> dispatch)
            throws Exception {
        return ROUTE.call(new RoutedAttempt(attempt, telemetry, adapter, null, null, null, true), dispatch);
    }

    static boolean ensemble() {
        var route = ROUTE.current();
        return route != null && route.ensemble();
    }

    // Even an ordinary nested dispatch owns its own route. Do not inherit a parent turn's estimate.
    static LlmHeadroomEstimates headroomEstimates() {
        var route = ROUTE.current();
        return route == null ? null : route.headroom();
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
        return beginCount(store, key, credential, model, false, leaseMillis, metrics);
    }

    static LlmUsageAttempt beginCount(
            LlmUsageStore store,
            LlmUsageStore.Key key,
            String credential,
            LlmRegistry.Model model,
            boolean stream,
            long leaseMillis,
            PlatformRuntimeMetrics metrics) {
        return begin(store, key, credential, model, stream, leaseMillis, metrics, true);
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
        var route = ROUTE.current();
        try {
            long started = System.currentTimeMillis();
            boolean admitted;
            if (route != null) {
                var result = route.admit(store, key, credential, model, stream, started, leaseMillis, countOnly);
                admitted = result.admitted();
                if (admitted) LlmRateLimitHeaders.admitted(result.requests());
            } else {
                admitted = countOnly
                        ? store.beginCount(key, credential, model, started, leaseMillis)
                        : store.begin(key, credential, model, stream, started, leaseMillis);
            }
            if (!admitted) throw unavailable();
        } catch (SQLException e) {
            throw unavailable();
        }
        metrics.llmAttemptStarted(key.attempt());
        return new LlmUsageAttempt(store, key, metrics, startSpan(route, key, model, stream));
    }

    private static TelemetryTracer.SpanScope startSpan(
            RoutedAttempt route, LlmUsageStore.Key key, LlmRegistry.Model model, boolean stream) {
        if (route == null || !route.telemetry().enabled()) return null;
        var observation = route.observation();
        String operation =
                switch (observation.kind()) {
                    case CHAT, MESSAGES -> "chat";
                    case COMPLETIONS -> "text_completion";
                    default -> observation.kind().name().toLowerCase(Locale.ROOT);
                };
        String provider =
                switch (route.adapter()) {
                    case "anthropic" -> "anthropic";
                    case "azure-openai" -> "azure.ai.openai";
                    case "bedrock" -> "aws.bedrock";
                    case "vertex" -> "gcp.vertex_ai";
                    case GoogleGemini.ADAPTER -> "google";
                    case LlmNativeClassifier.TYPESAFE, SystemOne.OPEN_ROUTER -> route.adapter();
                    case OpenAiVideoWire.ADAPTER,
                            RunwayVideoWire.ADAPTER,
                            WanVideoWire.ADAPTER,
                            LlmFunAsrWire.CHINA_ADAPTER,
                            SeedanceVideoWire.ADAPTER,
                            OpenAiRerank.COHERE,
                            OpenAiRerank.JINA,
                            AzureCohere.ADAPTER -> route.adapter();
                    case null, default -> "openai";
                };
        Map<String, Object> dimensions = new LinkedHashMap<>();
        dimensions.put("gen_ai.operation.name", operation);
        dimensions.put("gen_ai.provider.name", provider);
        dimensions.put("clever.llm.request.id", key.requestId());
        dimensions.put("clever.llm.attempt", key.attempt());
        dimensions.put("gen_ai.request.stream", stream);
        if (observation.fallback() != null) dimensions.put("clever.llm.fallback", observation.fallback());
        if (traceModel(model.name())) dimensions.put("clever.llm.model.alias", model.name());
        if (traceModel(model.providerModel())) dimensions.put("gen_ai.request.model", model.providerModel());
        return route.telemetry().startDetachedClientSpan(operation, dimensions);
    }

    static boolean traceModel(String value) {
        return value != null
                && !value.contains("://")
                && TRACE_MODEL.matcher(value).matches();
    }

    private static OpenAiApi.Failure unavailable() {
        return new OpenAiApi.Failure(
                503, "server_error", "usage_unavailable", null, "Usage accounting is temporarily unavailable.");
    }

    LlmSseSummary beginSse() {
        lock.lock();
        try {
            if (span == null) return null;
            sse = new LlmSseSummary();
            return sse;
        } finally {
            lock.unlock();
        }
    }

    void dispatched() {
        dispatched = true;
    }

    void content() {
        if (firstContent == null) firstContent = System.nanoTime() - started;
    }

    void expectChat(JsonNode body, String model, boolean azure) {
        lock.lock();
        try {
            estimator = LlmUsageEstimator.chat(body, model, azure);
        } finally {
            lock.unlock();
        }
    }

    void observedChat(JsonNode message) {
        lock.lock();
        try {
            if (estimator != null) estimator.observe(message);
        } finally {
            lock.unlock();
        }
    }

    private LlmUsageStore.Counts finalCounts(LlmUsageStore.Counts reported) {
        lock.lock();
        try {
            return reported != null || !dispatched || estimator == null ? reported : estimator.counts();
        } finally {
            lock.unlock();
        }
    }

    void finish(LlmStreamOutcome outcome, LlmUsageStore.Counts counts, Executor executor) {
        long duration = System.nanoTime() - started;
        Long first = firstContent;
        boolean refundable = !dispatched;
        var measured = finalCounts(counts);
        finishSpan(outcome, measured, first);
        if (executor == null) persist(outcome, measured, duration, first, refundable);
        else executor.execute(() -> persist(outcome, measured, duration, first, refundable));
    }

    void finishAudio(LlmStreamOutcome outcome, Long audioDurationMillis) {
        finishAudio(outcome, audioDurationMillis, null);
    }

    void finishAudio(LlmStreamOutcome outcome, Long audioDurationMillis, Executor executor) {
        long duration = System.nanoTime() - started;
        Long first = firstContent;
        boolean refundable = !dispatched;
        finishSpan(outcome, null, first);
        if (executor == null) persistAudio(outcome, audioDurationMillis, duration, first, refundable);
        else executor.execute(() -> persistAudio(outcome, audioDurationMillis, duration, first, refundable));
    }

    private void persistAudio(
            LlmStreamOutcome outcome, Long audioDurationMillis, long duration, Long first, boolean refundable) {
        try {
            if (store.finishAudio(key, outcome, audioDurationMillis, duration, first, refundable))
                metrics.llmAttemptFinished(outcome, duration, first);
        } catch (SQLException e) {
            metrics.llmUsageWriteFailed();
            LOG.log(System.Logger.Level.ERROR, "LLM audio usage finalization failed; attempt remains pending");
        }
    }

    void finishBeforeRetry(LlmStreamOutcome outcome, boolean refundable) {
        Long first = firstContent;
        finishSpan(outcome, null, first);
        if (!persist(outcome, null, System.nanoTime() - started, first, refundable || !dispatched)) throw unavailable();
    }

    private void finishSpan(LlmStreamOutcome outcome, LlmUsageStore.Counts counts, Long first) {
        TelemetryTracer.SpanScope active;
        lock.lock();
        try {
            active = span;
            span = null;
        } finally {
            lock.unlock();
        }
        if (active == null) return;
        try (active) {
            if (sse != null) sse.record(active);
            active.setAttribute("clever.llm.outcome", outcome.name().toLowerCase(Locale.ROOT));
            if (first != null) active.setAttribute("clever.llm.first_content_ns", first);
            if (outcome != LlmStreamOutcome.SUCCESS) {
                active.markError();
                active.setAttribute("error.type", outcome.name().toLowerCase(Locale.ROOT));
            }
            if (counts != null) {
                active.setAttribute("clever.llm.usage.estimated", counts.estimated());
                if (!counts.estimated()) {
                    active.setAttribute("gen_ai.usage.input_tokens", counts.input());
                    active.setAttribute("gen_ai.usage.output_tokens", counts.output());
                }
            }
        }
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
