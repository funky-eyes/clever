package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;

/** Owns public video handles and looks up private provider results under their original grant. */
final class OpenAiVideoJobs {
    private static final byte[] EMPTY = new byte[0];
    private final LlmCallerAccess callers;
    private final LlmJobStore jobs;
    private final ApacheLlmTransport http;
    private final OpenAiStreams streams;
    private final Duration timeout;
    private final int maxUploadBytes;
    private final int maxResponseBytes;
    private final LlmUsageStore usage;
    private final PlatformRuntimeMetrics metrics;
    private final UpstreamTargetPolicy targets;
    private final TelemetryTracer telemetry;
    private final Set<OpenAiVideoWire.Origin> assetOrigins;
    private final Set<OpenAiVideoWire.Origin> runwayAssetOrigins;
    private final Set<OpenAiVideoWire.Origin> wanAssetOrigins;
    private final Set<OpenAiVideoWire.Origin> seedanceAssetOrigins;
    private final Set<OpenAiVideoWire.Origin> redirectOrigins;
    private final int handleTtl;
    private final int assetByteLimit;

    OpenAiVideoJobs(
            LlmCallerAccess callers,
            LlmJobStore jobs,
            ApacheLlmTransport http,
            OpenAiStreams streams,
            Duration timeout,
            int maxUploadBytes,
            int maxResponseBytes,
            LlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            UpstreamTargetPolicy targets,
            TelemetryTracer telemetry) {
        this(
                callers,
                jobs,
                http,
                streams,
                timeout,
                maxUploadBytes,
                maxResponseBytes,
                usage,
                metrics,
                targets,
                telemetry,
                RuntimeSettings.getenv());
    }

    OpenAiVideoJobs(
            LlmCallerAccess callers,
            LlmJobStore jobs,
            ApacheLlmTransport http,
            OpenAiStreams streams,
            Duration timeout,
            int maxUploadBytes,
            int maxResponseBytes,
            LlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            UpstreamTargetPolicy targets,
            TelemetryTracer telemetry,
            Map<String, String> settings) {
        this.callers = callers;
        this.jobs = jobs;
        this.http = http;
        this.streams = streams;
        this.timeout = timeout;
        this.maxUploadBytes = maxUploadBytes;
        this.maxResponseBytes = maxResponseBytes;
        this.usage = usage;
        this.metrics = metrics;
        this.targets = targets;
        this.telemetry = telemetry;
        String configuredAssetOrigins = settings.get("CLEVER_LLM_VIDEO_ASSET_ORIGINS");
        assetOrigins = OpenAiVideoWire.assetOrigins(configuredAssetOrigins);
        runwayAssetOrigins =
                OpenAiVideoWire.assetOriginsWithDefaults(configuredAssetOrigins, RunwayVideoWire.ASSET_HOST);
        wanAssetOrigins = WanVideoWire.origins(configuredAssetOrigins);
        seedanceAssetOrigins = OpenAiVideoWire.assetOriginsWithDefaults(configuredAssetOrigins);
        redirectOrigins = OpenAiVideoWire.redirectOrigins(settings.get("CLEVER_LLM_VIDEO_REDIRECT_ORIGINS"));
        handleTtl = setting("CLEVER_LLM_VIDEO_JOB_TTL_SECONDS", 86_400, 86_400);
        assetByteLimit = setting("CLEVER_LLM_VIDEO_MAX_DOWNLOAD_BYTES", 32 * 1024 * 1024, 256 * 1024 * 1024);
    }

    GatewayResponse create(GatewayRequest request, LlmUsageStore.Key key, LlmChatGuardrails guardrails)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        var caller = callers.verify(request);
        String team = LlmCallerAccess.team(caller.current());
        OpenAiVideoWire.validateQuery(request, false);
        var input = OpenAiVideoWire.submit(request, maxUploadBytes);
        var route = primary(caller, input.alias());
        if (route == null) throw Failure.invalid("model", "Expected a Video model alias.");
        var submit =
                switch (route.adapter()) {
                    case RunwayVideoWire.ADAPTER -> RunwayVideoWire.normalize(input, route.providerModel());
                    case WanVideoWire.ADAPTER -> WanVideoWire.normalize(input, route.providerModel());
                    case SeedanceVideoWire.ADAPTER -> SeedanceVideoWire.normalize(input, route.providerModel());
                    default -> OpenAiVideoWire.zhipu(input);
                };
        // The provider-bound prompt is already decoded for both JSON and multipart submissions.
        var surface = LlmGuardrailBindings.Surface.VIDEO;
        new LlmProtocolGuardrails(
                        guardrails,
                        guardrails.modelScope(surface, caller, route, null),
                        surface,
                        deadline,
                        request.requestAborted(),
                        () -> callers.recheck(caller, route))
                .videoInput(submit.prompt());
        var observation = new LlmRoutingSignal.Attempt(
                        LlmRoutingSignal.Kind.VIDEO,
                        route.providerVersion(),
                        timeout.toMillis() + 1000L,
                        null,
                        false,
                        callers.snapshotPricing(caller, route),
                        callers.hasLlmSnapshot(caller))
                .withQuotas(callers.snapshotQuotas(caller))
                .withBudgets(callers.snapshotBudgets(caller))
                .withAttribution(caller.attribution());
        String id = "video_" + UUID.randomUUID().toString().replace("-", "");
        long now = Instant.now().getEpochSecond();
        var prior = OpenAiVideoWire.initial(submit, id, now, now + handleTtl);
        try (var reservation = reserve(true)) {
            return LlmUsageAttempt.withRoute(
                    observation,
                    telemetry,
                    route.adapter(),
                    () -> callers.dispatch(caller, route, (credential, model, adapter, base, secret) -> {
                        // Video admission reserves requests and active submissions without token-based billing.
                        var attempt = usage == null
                                ? null
                                : LlmUsageAttempt.beginCount(
                                        usage, key, credential, model, observation.leaseMillis(), metrics);
                        try {
                            var remote = callers.dispatch(
                                    caller, route, (fresh, current, wire, endpoint, providerSecret) -> {
                                        if (!route.adapter().equals(wire)
                                                || !model.equals(current)
                                                || !base.equals(endpoint)
                                                || !secret.equals(providerSecret)) throw new LlmRegistry.Conflict();
                                        var outgoing =
                                                switch (wire) {
                                                    case RunwayVideoWire.ADAPTER ->
                                                        RunwayVideoWire.submit(
                                                                endpoint,
                                                                providerSecret,
                                                                current.providerModel(),
                                                                submit);
                                                    case WanVideoWire.ADAPTER ->
                                                        WanVideoWire.submit(
                                                                endpoint,
                                                                providerSecret,
                                                                current.providerModel(),
                                                                submit);
                                                    case SeedanceVideoWire.ADAPTER ->
                                                        SeedanceVideoWire.submit(
                                                                endpoint,
                                                                providerSecret,
                                                                current.providerModel(),
                                                                submit);
                                                    default ->
                                                        OpenAiFiles.outgoing(
                                                                endpoint,
                                                                "videos/generations",
                                                                providerSecret,
                                                                "POST",
                                                                JSON.writeValueAsBytes(submit.upstream(
                                                                        current.providerModel(),
                                                                        OpenAiVideoWire.requestId(id))),
                                                                ContentType.APPLICATION_JSON,
                                                                "application/json");
                                                };
                                        var budget = remaining(request, deadline);
                                        if (attempt != null) attempt.dispatched();
                                        return json(
                                                http.send(outgoing, budget, maxResponseBytes, request.requestAborted()),
                                                false);
                                    });
                            String nativeId = WanVideoWire.ADAPTER.equals(route.adapter())
                                    ? WanVideoWire.taskId(remote)
                                    : OpenAiFilesWire.upstreamId(
                                            remote.path("id").stringValue(null));
                            var projected =
                                    project(route.adapter(), remote, prior, model.providerModel(), nativeId, true);
                            var snapshot = snapshot(projected);
                            var binding = new LlmJobStore.Entry(
                                    id,
                                    OpenAiVideoWire.KIND,
                                    team,
                                    credential,
                                    model.name(),
                                    model.id(),
                                    route.providerId(),
                                    route.providerVersion(),
                                    model.providerModel(),
                                    nativeId,
                                    Map.of(),
                                    now,
                                    0,
                                    snapshot);
                            if (jobs instanceof LlmLocalVideoStore local) local.insert(binding, reservation);
                            else jobs.insert(binding);
                            if (attempt != null) {
                                attempt.content();
                                attempt.finish(SUCCESS, null, null);
                            }
                            return result(projected);
                        } catch (Exception e) {
                            if (attempt != null) {
                                var outcome = request.requestAborted().isAborted()
                                        ? CLIENT_CLOSED
                                        : e instanceof HttpTimeoutException ? TIMEOUT : UPSTREAM_ERROR;
                                attempt.finishBeforeRetry(outcome, OpenAiApi.refundableRejection(e));
                            }
                            throw e;
                        }
                    }));
        }
    }

    GatewayResponse get(GatewayRequest request) throws Exception {
        return existing(request, false);
    }

    GatewayResponse content(GatewayRequest request) throws Exception {
        return existing(request, true);
    }

    private record Poll(ObjectNode body, String credentialHash) {
        @Override
        public String toString() {
            return "Video poll";
        }
    }

    private GatewayResponse existing(GatewayRequest request, boolean content) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        var caller = callers.verify(request);
        String team = LlmCallerAccess.team(caller.current());
        OpenAiVideoWire.validateQuery(request, content);
        if (request.body().length > 0) throw Failure.invalid(null, "Expected an empty video request body.");
        String id = request.pathParam("id");
        if (!OpenAiVideoWire.publicId(id)) throw notFound();
        var bound = jobs.findBound(team, OpenAiVideoWire.KIND, id).orElseThrow(OpenAiVideoJobs::notFound);
        requireUnexpired(read(bound));
        var route = primary(caller, bound.alias());
        if (route == null
                || !route.modelId().equals(bound.modelId())
                || !route.providerId().equals(bound.providerId())
                || route.providerVersion() != bound.providerVersion()
                || !bound.providerModel().equals(route.providerModel())) throw changed();
        var entry = authorized(team, caller.credentialId(), id);
        if (jobs instanceof LlmLocalVideoStore local
                && !"zhipuai".equals(route.adapter())
                && !local.bindingConfirmed(entry))
            throw new Failure(
                    503,
                    "server_error",
                    "resource_storage_unavailable",
                    null,
                    "Video binding is awaiting storage confirmation.");
        var prior = read(entry);
        if (!content && entry.snapshot().terminal()) return result(prior);
        if (content && "failed".equals(entry.snapshot().status())) throw OpenAiVideoWire.assetNotFound();
        try (var reservation = reserve(!entry.snapshot().terminal())) {
            var poll = callers.dispatch(caller, route, (credential, model, wire, base, secret) -> {
                if (!route.adapter().equals(wire)) throw changed();
                authorized(team, credential, id);
                String nativeId = entry.upstreamId();
                var outgoing =
                        switch (wire) {
                            case RunwayVideoWire.ADAPTER -> RunwayVideoWire.poll(base, secret, nativeId);
                            case WanVideoWire.ADAPTER -> WanVideoWire.poll(base, secret, nativeId);
                            case SeedanceVideoWire.ADAPTER -> SeedanceVideoWire.poll(base, secret, nativeId);
                            default ->
                                OpenAiFiles.outgoing(
                                        base,
                                        "async-result/" + OpenAiFilesWire.upstreamId(nativeId),
                                        secret,
                                        "GET",
                                        EMPTY,
                                        null,
                                        "application/json");
                        };
                var body = json(
                        http.send(outgoing, remaining(request, deadline), maxResponseBytes, request.requestAborted()),
                        true);
                return new Poll(body, content ? StableKeyHash.sha256(secret) : null);
            });
            var remote = poll.body();
            var projected = project(route.adapter(), remote, prior, entry.providerModel(), entry.upstreamId(), false);
            var winner = entry.snapshot().terminal()
                    ? entry
                    : jobs instanceof LlmLocalVideoStore local
                            ? local.update(entry, snapshot(projected), reservation)
                            : jobs.update(entry, snapshot(projected));
            var state = read(winner);
            requireUnexpired(state);
            if (!content) return result(state);
            if ("failed".equals(winner.snapshot().status())) throw OpenAiVideoWire.assetNotFound();
            if (!"completed".equals(winner.snapshot().status())
                    || !"completed".equals(projected.path("status").stringValue(null)))
                throw new Failure(409, "invalid_request_error", "video_not_ready", null, "The video is not ready.");
            URI asset =
                    switch (route.adapter()) {
                        case RunwayVideoWire.ADAPTER -> RunwayVideoWire.asset(remote, runwayAssetOrigins);
                        case WanVideoWire.ADAPTER ->
                            OpenAiVideoWire.assetUri(WanVideoWire.assetUrl(remote), wanAssetOrigins);
                        case SeedanceVideoWire.ADAPTER ->
                            OpenAiVideoWire.assetUri(SeedanceVideoWire.assetUrl(remote), seedanceAssetOrigins);
                        default -> OpenAiVideoWire.asset(remote, assetOrigins);
                    };
            try {
                targets.validate(asset.toASCIIString());
            } catch (IllegalArgumentException invalidTarget) {
                throw Failure.provider();
            }
            // Recheck after resolving the asset host, including when releasing a signed URL.
            return callers.dispatch(caller, route, (credential, model, wire, base, secret) -> {
                if (!route.adapter().equals(wire) || !poll.credentialHash().equals(StableKeyHash.sha256(secret)))
                    throw changed();
                authorized(team, credential, id);
                remaining(request, deadline);
                String location = OpenAiVideoWire.redirectLocation(asset, redirectOrigins, secret);
                if (location != null)
                    return new GatewayResponse(
                                    302, Map.of("location", location, "referrer-policy", "no-referrer"), EMPTY)
                            .withNoStore();
                var outgoing = new ApacheLlmTransport.Request(asset, Map.of("Accept", "video/mp4"), EMPTY, null, "GET");
                return streams.openVideo(outgoing, request.requestAborted(), deadline, assetByteLimit);
            });
        }
    }

    private LlmResourceWriteQueue.Reservation reserve(boolean required) {
        if (!required || !(jobs instanceof LlmLocalVideoStore local)) return null;
        var reservation = local.reserve();
        if (reservation == null)
            throw new Failure(
                    503,
                    "server_error",
                    "resource_storage_unavailable",
                    null,
                    "Video storage is temporarily unavailable.");
        return reservation;
    }

    private static ObjectNode project(
            String adapter,
            ObjectNode remote,
            ObjectNode prior,
            String providerModel,
            String nativeId,
            boolean create) {
        return switch (adapter) {
            case RunwayVideoWire.ADAPTER -> RunwayVideoWire.project(remote, prior, nativeId, create);
            case WanVideoWire.ADAPTER -> WanVideoWire.project(remote, prior, nativeId);
            case SeedanceVideoWire.ADAPTER -> SeedanceVideoWire.project(remote, prior, nativeId, create);
            default -> OpenAiVideoWire.project(remote, prior, providerModel, nativeId);
        };
    }

    private LlmRegistry.Route primary(LlmCallerAccess.Caller caller, String alias) throws Exception {
        return callers.candidates(caller, alias).stream()
                .filter(route -> route.priority() == 0
                        && route.capability() == LlmRegistry.Capability.VIDEO
                        && LlmRegistry.supportsModel(route.adapter(), route.capability(), route.providerModel()))
                .findFirst()
                .orElse(null);
    }

    private LlmJobStore.Entry authorized(String team, String credential, String id) throws Exception {
        var entry = jobs.find(team, credential, OpenAiVideoWire.KIND, id).orElseThrow(OpenAiVideoJobs::notFound);
        requireUnexpired(read(entry));
        return entry;
    }

    private static void requireUnexpired(ObjectNode state) {
        var expiry = state.path("expires_at");
        if (!OpenAiChatJson.whole(expiry) || expiry.longValue() <= Instant.now().getEpochSecond()) throw notFound();
    }

    private static ObjectNode read(LlmJobStore.Entry entry) {
        if (!(JSON.readTree(entry.snapshot().json()) instanceof ObjectNode object)) throw Failure.provider();
        return object;
    }

    private static LlmJobStore.Snapshot snapshot(ObjectNode node) {
        String status = node.path("status").stringValue(null);
        return new LlmJobStore.Snapshot(
                node.toString(), status, OpenAiVideoWire.terminal(status), null, null, null, null);
    }

    private static GatewayResponse result(ObjectNode state) {
        return OpenAiApi.json(200, state);
    }

    private static ObjectNode json(ApacheLlmTransport.Response response, boolean existing) throws IOException {
        int code = response.statusCode();
        if (existing && (code == 404 || code == 410)) throw notFound();
        if (existing || code != 201) OpenAiChatAdapter.checkStatus(code, response.headers());
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        var result = OpenAiChatJson.object(response.body());
        if (result == null) throw Failure.provider();
        return result;
    }

    private static Duration remaining(GatewayRequest request, long deadline) throws IOException {
        if (request.requestAborted().isAborted() || Thread.currentThread().isInterrupted())
            throw new IOException("Video request aborted");
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new HttpTimeoutException("Video request timed out");
        return Duration.ofNanos(left);
    }

    private static int setting(String name, int fallback, int limit) {
        String supplied = RuntimeSettings.getenv(name);
        if (supplied == null || supplied.isBlank()) return fallback;
        try {
            int value = Integer.parseInt(supplied.trim());
            if (value >= 1 && value <= limit) return value;
        } catch (NumberFormatException ignored) {
            // Report the setting name without the configured value.
        }
        throw new IllegalArgumentException(name + " must be between 1 and " + limit);
    }

    private static Failure changed() {
        return new Failure(
                409, "invalid_request_error", "video_provider_changed", null, "The original video route has changed.");
    }

    private static Failure notFound() {
        return new Failure(404, "invalid_request_error", "video_not_found", null, "Video not found.");
    }
}
