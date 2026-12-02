package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.upstream.ApacheLlmTransport;

import java.time.Duration;
import java.util.Map;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;

final class LlmPassthrough {
    private final LlmCallerAccess callers;
    private final OpenAiStreams streams;
    private final Duration timeout;
    private final int maxRequestBytes;
    private final LlmUsageStore usage;
    private final PlatformRuntimeMetrics metrics;
    private final TelemetryTracer telemetry;

    LlmPassthrough(
            LlmCallerAccess callers,
            OpenAiStreams streams,
            Duration timeout,
            int maxRequestBytes,
            LlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer telemetry) {
        this.callers = callers;
        this.streams = streams;
        this.timeout = timeout;
        this.maxRequestBytes = maxRequestBytes;
        this.usage = usage;
        this.metrics = metrics;
        this.telemetry = telemetry;
    }

    static boolean validOperation(String value) {
        return LlmPassthroughWire.Operation.parse(value) != null;
    }

    GatewayResponse invoke(GatewayRequest request, LlmUsageStore.Key key) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        var caller = callers.verify(request);
        LlmCallerAccess.team(caller.current());
        var route = callers.candidates(caller, request.pathParam("alias")).getFirst();
        if (route.priority() != 0
                || route.capability() != LlmRegistry.Capability.PASSTHROUGH
                || !"openai".equals(route.adapter())) throw new LlmCallerAccess.Denied();
        var operation = LlmPassthroughWire.Operation.parse(route.providerModel());
        if (operation == null) throw new LlmCallerAccess.Denied();
        if (!operation.method().equals(request.method())) {
            return GatewayResponse.problem(
                            405,
                            "method_not_allowed",
                            "Method Not Allowed",
                            "Use the HTTP method registered for this operation.")
                    .withHeaders(Map.of(
                            "allow", operation.method(), "content-type", "application/problem+json; charset=utf-8"))
                    .withNoStore();
        }
        var type = LlmPassthroughWire.requestType(request, maxRequestBytes);
        var observation = new LlmRoutingSignal.Attempt(
                LlmRoutingSignal.Kind.PASSTHROUGH, route.providerVersion(), timeout.toMillis() + 1000, null, false);
        return LlmUsageAttempt.withRoute(
                observation,
                telemetry,
                route.adapter(),
                () -> callers.dispatch(caller, route, (credential, model, adapter, base, secret) -> {
                    var attempt = usage == null
                            ? null
                            : LlmUsageAttempt.beginCount(
                                    usage, key, credential, model, true, observation.leaseMillis(), metrics);
                    ApacheLlmTransport.Request upstream;
                    try {
                        upstream = callers.dispatch(caller, route, (fresh, current, wire, endpoint, providerSecret) -> {
                            if (!model.equals(current) || !base.equals(endpoint) || !secret.equals(providerSecret))
                                throw new LlmRegistry.Conflict();
                            if (providerSecret.isEmpty()
                                    || !providerSecret.chars().allMatch(c -> c >= 33 && c <= 126))
                                throw Failure.provider();
                            var headers = new java.util.LinkedHashMap<String, String>();
                            headers.put("Authorization", "Bearer " + providerSecret);
                            headers.put("Accept", LlmPassthroughWire.ACCEPT);
                            headers.put("Accept-Encoding", "identity");
                            if (type != null) headers.put("Content-Type", type.toString());
                            return new ApacheLlmTransport.Request(
                                    OpenAiChatAdapter.endpoint(endpoint, operation.path()),
                                    headers,
                                    request.body(),
                                    type,
                                    operation.method());
                        });
                    } catch (Exception failure) {
                        if (attempt != null)
                            attempt.finish(
                                    request.requestAborted().isAborted() ? CLIENT_CLOSED : UPSTREAM_ERROR, null, null);
                        throw failure;
                    }
                    return streams.openPassthrough(upstream, request.requestAborted(), attempt, deadline);
                }));
    }
}
