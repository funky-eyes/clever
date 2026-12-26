package icu.funkye.clever.llm;

import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Bounded Headroom compression and relay over the shared Apache transport. */
public final class LlmHeadroom {
    private static final int MAX_TIMEOUT_MS = 60_000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final Pattern HASH = Pattern.compile("[a-zA-Z0-9_-]{1,128}");
    private static final Set<String> CONFIG_FIELDS = Set.of(
            "api_base",
            "timeout_ms",
            "fail_open",
            "ccr_retrieval",
            "aggregate_usage",
            "bridge_retrieval",
            "affinity_header",
            "turn_id_utf8",
            "estimate_missing_usage",
            "cache_retrieval");

    public record Config(
            String apiBase,
            int timeoutMs,
            boolean failOpen,
            boolean ccrRetrieval,
            boolean aggregateUsage,
            boolean bridgeRetrieval,
            boolean affinityHeader,
            boolean turnIdUtf8,
            boolean estimateMissingUsage,
            boolean cacheRetrieval) {
        public Config(
                String apiBase,
                int timeoutMs,
                boolean failOpen,
                boolean ccrRetrieval,
                boolean aggregateUsage,
                boolean bridgeRetrieval,
                boolean affinityHeader) {
            this(
                    apiBase,
                    timeoutMs,
                    failOpen,
                    ccrRetrieval,
                    aggregateUsage,
                    bridgeRetrieval,
                    affinityHeader,
                    false,
                    false,
                    false);
        }

        public Config(String apiBase, int timeoutMs, boolean failOpen) {
            this(apiBase, timeoutMs, failOpen, false);
        }

        public Config(String apiBase, int timeoutMs, boolean failOpen, boolean ccrRetrieval) {
            this(apiBase, timeoutMs, failOpen, ccrRetrieval, false, false, false);
        }

        public Config {
            if ((estimateMissingUsage || cacheRetrieval) && (!ccrRetrieval || !aggregateUsage)) throw invalidConfig();
            if (apiBase == null || apiBase.length() > 2048 || timeoutMs < 1 || timeoutMs > MAX_TIMEOUT_MS)
                throw invalidConfig();
            URI base;
            try {
                base = URI.create(apiBase);
            } catch (IllegalArgumentException invalid) {
                throw invalidConfig();
            }
            if (!("http".equalsIgnoreCase(base.getScheme()) || "https".equalsIgnoreCase(base.getScheme()))
                    || base.getHost() == null
                    || base.getRawUserInfo() != null
                    || base.getRawQuery() != null
                    || base.getRawFragment() != null
                    || base.getPort() == 0
                    || base.getPort() > 65535
                    || !base.normalize().equals(base)) throw invalidConfig();
        }

        String endpoint() {
            return (apiBase.endsWith("/") ? apiBase.substring(0, apiBase.length() - 1) : apiBase) + "/v1/compress";
        }

        public static Config parse(JsonNode value) {
            if (!value.isObject()
                    || !CONFIG_FIELDS.containsAll(value.propertyNames())
                    || !value.path("api_base").isTextual()) throw invalidConfig();
            var timeout = value.path("timeout_ms");
            if (!timeout.isMissingNode() && (!timeout.isIntegralNumber() || !timeout.canConvertToInt()))
                throw invalidConfig();
            return new Config(
                    value.path("api_base").stringValue(null),
                    timeout.asInt(MAX_TIMEOUT_MS),
                    flag(value, "fail_open"),
                    flag(value, "ccr_retrieval"),
                    flag(value, "aggregate_usage"),
                    flag(value, "bridge_retrieval"),
                    flag(value, "affinity_header"),
                    flag(value, "turn_id_utf8"),
                    flag(value, "estimate_missing_usage"),
                    flag(value, "cache_retrieval"));
        }

        private static boolean flag(JsonNode value, String key) {
            var flag = value.path(key);
            if (!flag.isMissingNode() && !flag.isBoolean()) throw invalidConfig();
            return flag.asBoolean(false);
        }

        public ObjectNode toJson() {
            var value = JSON.createObjectNode()
                    .put("api_base", apiBase)
                    .put("timeout_ms", timeoutMs)
                    .put("fail_open", failOpen)
                    .put("ccr_retrieval", ccrRetrieval);
            if (aggregateUsage) value.put("aggregate_usage", true);
            if (bridgeRetrieval) value.put("bridge_retrieval", true);
            if (affinityHeader) value.put("affinity_header", true);
            if (turnIdUtf8) value.put("turn_id_utf8", true);
            if (estimateMissingUsage) value.put("estimate_missing_usage", true);
            if (cacheRetrieval) value.put("cache_retrieval", true);
            return value;
        }

        boolean permitsResponsesBridge(String adapter, boolean clientTools) {
            return ccrRetrieval
                    && bridgeRetrieval
                    && !clientTools
                    && ("openai".equals(adapter) || "anthropic".equals(adapter));
        }

        String newAffinity(boolean reversible) {
            return reversible && affinityHeader ? UUID.randomUUID().toString() : null;
        }
    }

    public record Policy(Config config, String credential) {
        public Policy {
            Objects.requireNonNull(config);
            LlmExternalChatInspector.validateCredential(credential);
        }

        @Override
        public String toString() {
            return "HeadroomPolicy[configured]";
        }
    }

    private final ApacheLlmTransport http;
    private final UpstreamTargetPolicy targets;
    private final Semaphore inFlight = new Semaphore(32);

    LlmHeadroom(ApacheLlmTransport http, UpstreamTargetPolicy targets) {
        this.http = Objects.requireNonNull(http);
        this.targets = Objects.requireNonNull(targets);
    }

    record Prepared(ObjectNode body, LlmHeadroomTurn turn) {}

    Prepared prepare(
            ObjectNode original,
            String model,
            Wire wire,
            Policy policy,
            boolean canRedrive,
            boolean preserveToolResults,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch authorize)
            throws Exception {
        var unchanged = new Prepared(original, null);
        if (policy == null) return unchanged;
        var transcript = LlmHeadroomTranscript.of(original, wire, preserveToolResults);
        if (transcript.slots().isEmpty()) return unchanged;
        boolean reversible = policy.config().ccrRetrieval() && canRedrive && LlmHeadroomTurn.eligible(original, wire);
        var payload = transcript.payload(model, reversible);
        // Each reversible turn owns a fresh key. Never reuse caller headers or a provider session identifier.
        var affinity = policy.config().newAffinity(reversible);
        try {
            return compressReply(
                    transcript,
                    reversible,
                    affinity,
                    policy.config().turnIdUtf8(),
                    call(policy, "", affinity, payload, deadline, abort, authorize));
        } catch (Unavailable failure) {
            if (policy.config().failOpen()) return unchanged;
            throw error();
        }
    }

    ObjectNode relay(
            LlmHeadroomTurn turn,
            ObjectNode response,
            int round,
            long elapsedMillis,
            Policy policy,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch authorize)
            throws Exception {
        var payload = JSON.createObjectNode()
                .put("turn_id", turn.id())
                .put("round", round)
                .put("status", 200)
                .put("latency_ms", elapsedMillis);
        payload.set("usage", response.get("usage"));
        payload.set("response", turn.responseForSidecar(response));
        try {
            return call(policy, "/response", turn.affinity(), payload, deadline, abort, authorize);
        } catch (Unavailable failure) {
            throw error();
        }
    }

    private ObjectNode call(
            Policy policy,
            String suffix,
            String affinity,
            ObjectNode payload,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch authorize)
            throws Exception {
        if (abort.isAborted()) throw new IOException("Request aborted");
        long now = System.nanoTime();
        long budget = Math.min(
                deadline - now, TimeUnit.MILLISECONDS.toNanos(policy.config().timeoutMs()));
        if (budget <= 0 || !inFlight.tryAcquire()) throw invalid();
        var phase = new Phase(now + budget, abort, new CompletableFuture<>());
        var task = new FutureTask<>(() -> {
            URI target;
            try {
                target = targets.validate(policy.config().endpoint() + suffix);
            } catch (RuntimeException invalid) {
                throw invalid();
            }
            var headers = new HashMap<String, String>();
            headers.put("Accept", "application/json");
            if (policy.credential() != null) headers.put("Authorization", "Bearer " + policy.credential());
            if (affinity != null) headers.put("X-Clever-Headroom-Affinity", affinity);
            phase.remaining();
            authorize.run();
            try {
                var request = new ApacheLlmTransport.Request(target, headers, JSON.writeValueAsBytes(payload));
                var response = http.send(request, phase.remaining(), MAX_RESPONSE_BYTES, phase);
                phase.remaining();
                var types = response.headers().allValues("content-type");
                if (response.statusCode() != 200 || types.size() != 1 || !JsonContentType.matches(types.getFirst()))
                    throw invalid();
                var reply = OpenAiChatJson.requestObject(response.body());
                if (reply == null) throw invalid();
                return reply;
            } catch (IOException | IllegalArgumentException failure) {
                throw invalid();
            }
        });
        try {
            Thread.startVirtualThread(() -> {
                try {
                    task.run();
                } finally {
                    inFlight.release();
                }
            });
        } catch (RuntimeException failure) {
            inFlight.release();
            throw invalid();
        } catch (Error failure) {
            inFlight.release();
            throw failure;
        }

        Runnable cancel = () -> {
            phase.cancelled().complete(null);
            task.cancel(true);
        };
        try {
            if (abort != RequestAbortSignal.NONE) abort.whenAborted().thenRun(cancel);
            return task.get(phase.remaining().toNanos(), TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.CancellationException cancelled) {
            if (abort.isAborted()) throw new IOException("Request aborted");
            throw invalid();
        } catch (TimeoutException | Unavailable failure) {
            if (abort.isAborted()) throw new IOException("Request aborted");
            throw invalid();
        } catch (ExecutionException wrapped) {
            if (abort.isAborted()) throw new IOException("Request aborted");
            if (wrapped.getCause() instanceof Unavailable) throw invalid();
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            if (wrapped.getCause() instanceof Error failure) throw failure;
            throw invalid();
        } finally {
            cancel.run();
        }
    }

    private static Prepared compressReply(
            LlmHeadroomTranscript transcript,
            boolean canRedrive,
            String affinity,
            boolean turnIdUtf8,
            ObjectNode reply) {
        boolean chatView = canRedrive && transcript.wire() == Wire.RESPONSES;
        var turn = reply.path("turn_id");
        var obligations = reply.path("obligations");
        boolean hasRedrive = obligations.isArray()
                && obligations.size() == 1
                && "redrive".equals(obligations.path(0).stringValue(null));
        if (!(chatView ? Wire.CHAT.shape : transcript.wire().shape)
                        .equals(reply.path("wire_shape").stringValue(null))
                || !validTurn(turn, turnIdUtf8)
                || !tokenCount(reply.path("tokens_before"))
                || !tokenCount(reply.path("tokens_after"))
                || (reply.hasNonNull("tokens_saved") && !tokenCount(reply.path("tokens_saved")))
                || !obligations.isArray()
                || !(obligations.isEmpty() || canRedrive && hasRedrive)
                || (reply.has("compression_skipped")
                        && (!reply.path("compression_skipped").isBoolean()
                                || reply.path("compression_skipped").booleanValue()))) throw invalid();
        var hashes = new HashSet<String>();
        var values = reply.path("ccr_hashes");
        if (!values.isMissingNode() && (!values.isArray() || values.size() > 128)) throw invalid();
        for (var hash : values) {
            if (!hash.isTextual()
                    || !HASH.matcher(hash.stringValue(null)).matches()
                    || !hashes.add(hash.stringValue(null))) throw invalid();
        }
        if (hasRedrive == hashes.isEmpty()) throw invalid();
        var offered = reply.path("body");
        var projected =
                transcript.project(offered.path(chatView ? "messages" : transcript.wire().history), chatView, hashes);
        if (!hasRedrive) return new Prepared(projected, null);
        if (projected == transcript.source()) throw invalid();
        var active = new LlmHeadroomTurn(turn.stringValue(null), transcript.wire(), Set.copyOf(hashes), affinity);
        active.installTool(projected, offered.path("tools"));
        return new Prepared(projected, active);
    }

    private static boolean tokenCount(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0;
    }

    private static boolean validTurn(JsonNode value, boolean utf8) {
        String id = value.stringValue(null);
        return id != null
                && id.length() <= 128
                && !id.isBlank()
                && OpenAiChatJson.wellFormedUnicode(id)
                && (!utf8 || id.getBytes(StandardCharsets.UTF_8).length <= 128);
    }

    static OpenAiApi.Failure error() {
        return new OpenAiApi.Failure(
                502, "server_error", "headroom_error", null, "Context compression is unavailable.");
    }

    static Unavailable invalid() {
        return new Unavailable();
    }

    private static IllegalArgumentException invalidConfig() {
        return new IllegalArgumentException("Invalid Headroom configuration.");
    }

    private record Phase(long deadline, RequestAbortSignal abort, CompletableFuture<Void> cancelled)
            implements RequestAbortSignal {
        @Override
        public boolean isAborted() {
            return cancelled.isDone() || abort.isAborted() || deadline - System.nanoTime() <= 0;
        }

        @Override
        public CompletionStage<Void> whenAborted() {
            return cancelled.minimalCompletionStage();
        }

        Duration remaining() {
            long nanos = deadline - System.nanoTime();
            if (nanos <= 0 || isAborted()) throw new Unavailable();
            return Duration.ofNanos(nanos);
        }
    }

    static final class Unavailable extends RuntimeException {
        Unavailable() {
            super(null, null, false, false);
        }
    }
}
