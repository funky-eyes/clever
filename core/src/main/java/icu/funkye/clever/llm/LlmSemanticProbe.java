package icu.funkye.clever.llm;

import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** Bounds the share of the Chat request deadline used by one optional, governed embedding attempt. */
final class LlmSemanticProbe {
    private static final long LOOKUP_NANOS = Duration.ofSeconds(1).toNanos();
    private static final long CHAT_RESERVE_NANOS = Duration.ofMillis(100).toNanos();

    record Result(LlmSemanticChatCache.Query query, LlmSemanticChatCache.Vector vector) {}

    /** An offered probe reserves request attempt ordinal one even if it fails before admission. */
    record Attempt(Result result, LlmJdbcChatCache.Match sharedMatch, long remainingNanos, long requestDeadline) {}

    private record Lookup(Result result, LlmJdbcChatCache.Match sharedMatch, boolean embeddingOffered) {}

    /** A non-null wrapper reserves ordinal one, even if the work was denied or timed out. */
    record BatchAttempt<T>(T result, LlmRegistry.Route source) {}

    private final Semaphore inFlight = new Semaphore(16);
    private final LlmCallerAccess callers;
    private final OpenAiChatAdapter adapter;
    private final TelemetryTracer telemetry;

    LlmSemanticProbe(LlmCallerAccess callers, OpenAiChatAdapter adapter, TelemetryTracer telemetry) {
        this.callers = callers;
        this.adapter = adapter;
        this.telemetry = telemetry;
    }

    Attempt lookup(
            LlmCallerAccess.Caller caller,
            List<LlmRegistry.Route> chatRoutes,
            LlmRegistry.ChatPolicy policy,
            ObjectNode body,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision,
            LlmJdbcChatCache shared,
            boolean cacheRead)
            throws InterruptedException {
        if (policy.semanticCache() == null
                || LlmSemanticChatCache.eligibleText(body, policy.semanticCache()) == null
                || abort.isAborted()) return null;
        long now = System.nanoTime();
        long budget = Math.min(LOOKUP_NANOS, deadline - now - CHAT_RESERVE_NANOS);
        if (budget <= 0) return null;
        long probeDeadline = now + budget;
        var task = start(
                () -> {
                    if (probeDeadline - System.nanoTime() <= 0 || abort.isAborted())
                        return new Lookup(null, null, false);
                    var result =
                            embed(caller, chatRoutes, policy, body, requestId, abort, probeDeadline, guardRevision);
                    var match = shared != null && cacheRead && result != null && !abort.isAborted()
                            ? shared.find(
                                    result.query(),
                                    result.vector(),
                                    policy.semanticCache().threshold())
                            : null;
                    return new Lookup(result, match, true);
                },
                abort);
        if (task == null) return null;
        var result = await(task, probeDeadline);
        if (result == null) return new Attempt(null, null, 0, deadline);
        return result.embeddingOffered()
                ? new Attempt(
                        result.result(), result.sharedMatch(), Math.max(0, probeDeadline - System.nanoTime()), deadline)
                : null;
    }

    <T> BatchAttempt<T> lookupBatch(
            LlmCallerAccess.Caller caller,
            String team,
            String embeddingModelId,
            List<String> inputs,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision,
            Function<GatewayResponse, T> decode)
            throws InterruptedException {
        return inspectBatch(
                caller,
                team,
                embeddingModelId,
                inputs,
                requestId,
                abort,
                deadline - CHAT_RESERVE_NANOS,
                LOOKUP_NANOS,
                guardRevision,
                decode);
    }

    <T> BatchAttempt<T> inspectBatch(
            LlmCallerAccess.Caller caller,
            String team,
            String embeddingModelId,
            List<String> inputs,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            long timeoutNanos,
            LlmCallerStore.Recheck guardRevision,
            Function<GatewayResponse, T> decode)
            throws InterruptedException {
        long now = System.nanoTime();
        long budget = Math.min(timeoutNanos, deadline - now);
        if (budget <= 0 || abort.isAborted()) return null;
        long probeDeadline = now + budget;
        var task = start(
                () -> {
                    var route = callers.semanticEmbeddingRoute(caller, team, embeddingModelId);
                    if (route == null) return null;
                    var payload = OpenAiChatJson.JSON.createObjectNode().put("model", route.alias());
                    var text = payload.putArray("input");
                    inputs.forEach(text::add);
                    var response =
                            sendEmbedding(caller, route, payload, requestId, abort, probeDeadline, guardRevision);
                    if (response == null) return null;
                    var result = decode.apply(response);
                    adapter.remaining(probeDeadline);
                    callers.recheck(caller, route);
                    var current = callers.semanticEmbeddingRoute(caller, team, embeddingModelId);
                    adapter.remaining(probeDeadline);
                    return sameRevision(route, current) ? new BatchAttempt<>(result, route) : null;
                },
                abort);
        return offered(task, probeDeadline);
    }

    BatchAttempt<LlmSemanticRouting.Rank> lookupClassifier(
            LlmCallerAccess.Caller caller,
            String team,
            LlmNativeClassifier.Settings settings,
            LlmNativeClassifier.Input input,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision)
            throws InterruptedException {
        long now = System.nanoTime();
        long budget =
                Math.min(TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs()), deadline - now - CHAT_RESERVE_NANOS);
        if (budget <= 0 || abort.isAborted()) return null;
        long probeDeadline = now + budget;
        var task = start(
                () -> {
                    var route = callers.semanticClassifierRoute(caller, team, settings);
                    if (route == null) return null;
                    var response = sendAuxiliary(
                            caller,
                            route,
                            abort,
                            probeDeadline,
                            LlmRoutingSignal.Kind.DECISIONS,
                            (credential, model, wire, base, secret) -> {
                                if (!settings.backend().adapter.equals(wire)
                                        || model.capability() != LlmRegistry.Capability.SEMANTIC_CLASSIFIER)
                                    throw new LlmCallerAccess.Denied();
                                guardRevision.run();
                                if (!sameRevision(route, callers.semanticClassifierRoute(caller, team, settings)))
                                    throw new LlmCallerAccess.Denied();
                                if (abort.isAborted() || Thread.currentThread().isInterrupted())
                                    throw new IOException("Probe aborted");
                                return adapter.classify(
                                        input,
                                        model,
                                        base,
                                        secret,
                                        abort,
                                        new LlmUsageStore.Key(requestId, 1),
                                        credential,
                                        probeDeadline);
                            });
                    if (response == null) return null;
                    var result = OpenAiChatJson.requestObject(response.body());
                    if (result == null) return null;
                    adapter.remaining(probeDeadline);
                    callers.recheck(caller, route);
                    var current = callers.semanticClassifierRoute(caller, team, settings);
                    adapter.remaining(probeDeadline);
                    if (!sameRevision(route, current)) return null;
                    return new BatchAttempt<>(LlmNativeClassifier.rank(input, result, settings.minConfidence()), route);
                },
                abort);
        return offered(task, probeDeadline);
    }

    private static <T> BatchAttempt<T> offered(FutureTask<BatchAttempt<T>> task, long deadline)
            throws InterruptedException {
        if (task == null) return null;
        var attempt = await(task, deadline);
        return attempt == null ? new BatchAttempt<>(null, null) : attempt;
    }

    static long sessionDeadline(LlmSemanticRouting.Settings settings, long deadline) {
        // A stale session must share one optional lookup budget with any fresh decision.
        long limit = settings.classifier() == null
                ? LOOKUP_NANOS
                : TimeUnit.MILLISECONDS.toNanos(settings.classifier().timeoutMs());
        long now = System.nanoTime();
        return now + Math.min(deadline - now, limit + CHAT_RESERVE_NANOS);
    }

    boolean currentSession(
            LlmCallerAccess.Caller caller,
            String team,
            LlmSemanticRouting.Settings settings,
            LlmSemanticSessions.Revision expected,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision)
            throws InterruptedException {
        long end = deadline - CHAT_RESERVE_NANOS;
        if (end - System.nanoTime() <= 0 || abort.isAborted()) return false;
        var task = start(
                () -> {
                    guardRevision.run();
                    var current = settings.classifier() == null
                            ? callers.semanticEmbeddingRoute(caller, team, settings.embeddingModelId())
                            : callers.semanticClassifierRoute(caller, team, settings.classifier());
                    if (current == null) return false;
                    callers.recheck(caller, current);
                    return expected.equals(LlmSemanticSessions.Revision.of(current));
                },
                abort);
        return task != null && Boolean.TRUE.equals(await(task, end));
    }

    private static boolean sameRevision(LlmRegistry.Route route, LlmRegistry.Route current) {
        return current != null
                && route.modelId().equals(current.modelId())
                && route.modelVersion() == current.modelVersion()
                && route.providerId().equals(current.providerId())
                && route.providerVersion() == current.providerVersion()
                && route.baseUrl().equals(current.baseUrl())
                && java.util.Objects.equals(route.providerModel(), current.providerModel());
    }

    boolean current(
            LlmCallerAccess.Caller caller,
            List<LlmRegistry.Route> chatRoutes,
            LlmRegistry.ChatPolicy policy,
            ObjectNode body,
            Attempt attempt,
            RequestAbortSignal abort)
            throws InterruptedException {
        // The selected response passes output guardrails before this final embedding-state check.
        // Give the check only the optional work budget left by the probe, within the Chat deadline.
        long now = System.nanoTime();
        long budget = Math.min(attempt.remainingNanos(), attempt.requestDeadline() - now - CHAT_RESERVE_NANOS);
        if (budget <= 0 || abort.isAborted()) return false;
        var task = start(() -> current(caller, chatRoutes, policy, body, attempt.result()), abort);
        return task != null && Boolean.TRUE.equals(await(task, now + budget));
    }

    private <T> FutureTask<T> start(Callable<T> operation, RequestAbortSignal abort) {
        if (!inFlight.tryAcquire()) return null;
        var task = new FutureTask<>(operation);
        // The permit follows the worker, including a resolver that takes longer to honor cancellation.
        Thread.startVirtualThread(() -> {
            try {
                task.run();
            } finally {
                inFlight.release();
            }
        });
        if (abort != RequestAbortSignal.NONE) abort.whenAborted().thenRun(() -> task.cancel(true));
        return task;
    }

    private static <T> T await(FutureTask<T> task, long deadline) throws InterruptedException {
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | CancellationException | ExecutionException unavailable) {
            return null;
        } finally {
            task.cancel(true);
        }
    }

    private Result embed(
            LlmCallerAccess.Caller caller,
            List<LlmRegistry.Route> chatRoutes,
            LlmRegistry.ChatPolicy policy,
            ObjectNode body,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision)
            throws Exception {
        String embeddingId = policy.semanticCache().embeddingModelId();
        var route = callers.semanticEmbeddingRoute(caller, chatRoutes.getFirst().teamId(), embeddingId);
        if (route == null) return null;
        var query = LlmSemanticChatCache.query(body, caller.cacheIdentity(), chatRoutes, policy, route);
        if (query == null) return null;
        var payload = OpenAiChatJson.JSON
                .createObjectNode()
                .put("model", route.alias())
                .put("input", query.text());
        var response = sendEmbedding(caller, route, payload, requestId, abort, deadline, guardRevision);
        var vector = LlmSemanticChatCache.vector(response);
        return vector == null ? null : new Result(query, vector);
    }

    private GatewayResponse sendEmbedding(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            ObjectNode payload,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision)
            throws Exception {
        var input = OpenAiEmbeddings.request(OpenAiChatJson.JSON.writeValueAsBytes(payload));
        var key = new LlmUsageStore.Key(requestId, 1);
        return sendAuxiliary(
                caller,
                route,
                abort,
                deadline,
                LlmRoutingSignal.Kind.EMBEDDINGS,
                (credential, model, wire, base, secret) -> {
                    if (!"openai".equals(wire) || model.capability() != LlmRegistry.Capability.EMBEDDINGS)
                        throw new LlmCallerAccess.Denied();
                    guardRevision.run();
                    if (abort.isAborted() || Thread.currentThread().isInterrupted())
                        throw new IOException("Probe aborted");
                    return adapter.embed(input, model, base, secret, abort, key, credential, deadline);
                });
    }

    private GatewayResponse sendAuxiliary(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            RequestAbortSignal abort,
            long deadline,
            LlmRoutingSignal.Kind kind,
            LlmCallerAccess.Dispatch<GatewayResponse> send)
            throws Exception {
        var lease = adapter.remaining(deadline).toMillis() + 1_000;
        var observation = new LlmRoutingSignal.Attempt(
                        kind,
                        route.providerVersion(),
                        lease,
                        null,
                        false,
                        callers.snapshotPricing(caller, route),
                        callers.hasLlmSnapshot(caller))
                .withQuotas(callers.snapshotQuotas(caller))
                .withBudgets(callers.snapshotBudgets(caller))
                .withAttribution(caller.attribution());
        LlmHealthAttempt health = null;
        if (route.health() != null) {
            var healthStore = callers.healthStore();
            var permit = healthStore.acquire(route.health().target(), lease);
            if (permit == null) return null;
            health = new LlmHealthAttempt(healthStore, permit, abort);
        }
        var healthAttempt = health;
        return LlmUsageAttempt.withRoute(
                observation,
                telemetry,
                route.adapter(),
                () -> healthAttempt == null
                        ? callers.dispatch(caller, route, send)
                        : healthAttempt.execute(() -> callers.dispatch(caller, route, send)));
    }

    private boolean current(
            LlmCallerAccess.Caller caller,
            List<LlmRegistry.Route> chatRoutes,
            LlmRegistry.ChatPolicy policy,
            ObjectNode body,
            Result result)
            throws InterruptedException {
        try {
            var currentRoute = callers.semanticEmbeddingRoute(
                    caller,
                    chatRoutes.getFirst().teamId(),
                    policy.semanticCache().embeddingModelId());
            var currentQuery =
                    LlmSemanticChatCache.query(body, caller.cacheIdentity(), chatRoutes, policy, currentRoute);
            return currentQuery != null && result.query().namespace().equals(currentQuery.namespace());
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unavailable) {
            // The optional embedding route can fail independently of the authorized Chat route.
            return false;
        }
    }
}
