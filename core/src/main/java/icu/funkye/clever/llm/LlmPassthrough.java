package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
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
    private final LlmChatGuardrails guardrails;

    LlmPassthrough(
            LlmCallerAccess callers,
            OpenAiStreams streams,
            Duration timeout,
            int maxRequestBytes,
            LlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer telemetry,
            LlmChatGuardrails guardrails) {
        this.callers = callers;
        this.streams = streams;
        this.timeout = timeout;
        this.maxRequestBytes = maxRequestBytes;
        this.usage = usage;
        this.metrics = metrics;
        this.telemetry = telemetry;
        this.guardrails = guardrails;
    }

    static boolean validOperation(String value) {
        return LlmPassthroughWire.Operation.parse(value) != null;
    }

    GatewayResponse invoke(GatewayRequest request, LlmUsageStore.Key key) throws Exception {
        var caller = callers.verify(request);
        LlmCallerAccess.team(caller.current());
        var route = callers.candidates(caller, request.pathParam("alias")).getFirst();
        return invoke(request, key, caller, route, null, null, null);
    }

    GatewayResponse invokeMounted(GatewayRequest request, LlmUsageStore.Key key) throws Exception {
        String path = request.rawPath();
        if (!request.path().equals(path) || !LlmPassthroughMatch.acceptsPath(path)) return null;
        LlmCallerAccess.Caller caller;
        LlmCallerStore.PassthroughMount mount;
        String host = LlmPassthroughMatch.requestHost(request.transportHosts());
        try {
            caller = callers.verify(request);
            mount = callers.passthroughMount(caller, host, path);
        } catch (AuthenticationException | LlmCallerAccess.Denied invalid) {
            return null;
        }
        if (mount == null) return null;
        var route = callers.candidates(caller, mount.alias()).getFirst();
        if (!mount.id().equals(route.modelId()) || mount.version() != route.modelVersion())
            throw new LlmRegistry.Conflict();
        return invoke(request, key, caller, route, mount, host, path);
    }

    private GatewayResponse invoke(
            GatewayRequest request,
            LlmUsageStore.Key key,
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmCallerStore.PassthroughMount mount,
            String host,
            String path)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        if (route.priority() != 0
                || route.capability() != LlmRegistry.Capability.PASSTHROUGH
                || !"openai".equals(route.adapter())) throw new LlmCallerAccess.Denied();
        var operation = LlmPassthroughWire.Operation.parse(route.providerModel());
        if (operation == null) throw new LlmCallerAccess.Denied();
        String upstreamPath = mount == null
                ? operation.path()
                : operation.mountedPath(mount.match().remainder(path));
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
        String query = LlmPassthroughWire.query(
                request.query(),
                mount == null ? java.util.List.of() : mount.match().queryParameters());
        var scope = guardrails.passthroughScope(caller, route);
        var contentGuard = new LlmProtocolGuardrails(
                guardrails,
                scope,
                LlmGuardrailBindings.Surface.PASSTHROUGH,
                deadline,
                request.requestAborted(),
                () -> recheck(caller, route, mount, host, path));
        contentGuard.passthroughInput(request.body(), type == null ? null : type.toString());
        var observation = new LlmRoutingSignal.Attempt(
                        LlmRoutingSignal.Kind.PASSTHROUGH,
                        route.providerVersion(),
                        timeout.toMillis() + 1000,
                        null,
                        false,
                        callers.snapshotPricing(caller, route),
                        callers.hasLlmSnapshot(caller))
                .withQuotas(callers.snapshotQuotas(caller))
                .withBudgets(callers.snapshotBudgets(caller))
                .withAttribution(caller.attribution());
        var response = LlmUsageAttempt.withRoute(
                observation,
                telemetry,
                route.adapter(),
                () -> callers.dispatch(caller, route, (credential, model, adapter, base, secret) -> {
                    var metering = usage == null
                            ? null
                            : LlmPassthroughUsage.request(
                                    model.passthroughMatch(), operation.method(), type, request.body());
                    var attempt = usage == null
                            ? null
                            : metering == null
                                    ? LlmUsageAttempt.beginCount(
                                            usage, key, credential, model, true, observation.leaseMillis(), metrics)
                                    : LlmUsageAttempt.begin(
                                            usage, key, credential, model, false, observation.leaseMillis(), metrics);
                    ApacheLlmTransport.Request upstream;
                    try {
                        upstream = callers.dispatch(caller, route, (fresh, current, wire, endpoint, providerSecret) -> {
                            if (!model.equals(current) || !base.equals(endpoint) || !secret.equals(providerSecret))
                                throw new LlmRegistry.Conflict();
                            if (mount != null && !mount.equals(callers.passthroughMount(caller, host, path)))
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
                                    OpenAiChatAdapter.endpoint(endpoint, upstreamPath + query),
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
                    return streams.openPassthrough(upstream, request.requestAborted(), attempt, deadline, metering);
                }));
        return contentGuard.output(response);
    }

    private void recheck(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmCallerStore.PassthroughMount mount,
            String host,
            String path)
            throws Exception {
        callers.recheck(caller, route);
        if (mount != null && !mount.equals(callers.passthroughMount(caller, host, path)))
            throw new LlmRegistry.Conflict();
    }
}
