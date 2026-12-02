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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Marker-free Headroom preflight for the OpenAI Chat wire protocol. */
public final class LlmHeadroom {
    private static final int MAX_TIMEOUT_MS = 60_000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final String MARKER = "<<ccr:";
    private static final List<String> IDENTITY_FIELDS =
            List.of("role", "type", "id", "call_id", "tool_call_id", "name");
    private static final Set<String> CONFIG_FIELDS = Set.of("api_base", "timeout_ms", "fail_open");

    public record Config(String apiBase, int timeoutMs, boolean failOpen) {
        public Config {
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
            var fail = value.path("fail_open");
            if ((!timeout.isMissingNode() && (!timeout.isIntegralNumber() || !timeout.canConvertToInt()))
                    || (!fail.isMissingNode() && !fail.isBoolean())) throw invalidConfig();
            return new Config(value.path("api_base").textValue(), timeout.asInt(MAX_TIMEOUT_MS), fail.asBoolean(false));
        }

        public ObjectNode toJson() {
            return JSON.createObjectNode()
                    .put("api_base", apiBase)
                    .put("timeout_ms", timeoutMs)
                    .put("fail_open", failOpen);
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

    ObjectNode compress(
            ObjectNode original,
            String model,
            Policy policy,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch authorize)
            throws Exception {
        var slots = slots(original.path("messages"));
        if (slots.isEmpty()) return original;
        if (abort.isAborted()) throw new IOException("Request aborted");
        long now = System.nanoTime();
        long budget = Math.min(
                deadline - now, TimeUnit.MILLISECONDS.toNanos(policy.config().timeoutMs()));
        if (budget <= 0 || !inFlight.tryAcquire()) return unavailable(policy, original);
        var phase = new Phase(now + budget, abort, new CompletableFuture<>());
        var task = new FutureTask<>(() -> {
            URI target;
            try {
                target = targets.validate(policy.config().endpoint());
            } catch (RuntimeException invalid) {
                throw new Unavailable();
            }
            var payload = JSON.createObjectNode().put("model", model);
            payload.putObject("config").put("frozen_message_count", 0);
            payload.putObject("gateway")
                    .put("can_redrive", false)
                    .put("can_relay_response", false)
                    .put("session_affinity", true);
            payload.set("messages", original.get("messages"));
            if (original.has("stream")) payload.set("stream", original.get("stream"));
            var headers = policy.credential() == null
                    ? Map.of("Accept", "application/json")
                    : Map.of("Accept", "application/json", "Authorization", "Bearer " + policy.credential());
            phase.remaining();
            authorize.run();
            try {
                var request = new ApacheLlmTransport.Request(target, headers, JSON.writeValueAsBytes(payload));
                var response = http.send(request, phase.remaining(), MAX_RESPONSE_BYTES, phase);
                phase.remaining();
                return projection(original, slots, response);
            } catch (IOException | IllegalArgumentException failure) {
                throw new Unavailable();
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
            return unavailable(policy, original);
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
            return unavailable(policy, original);
        } catch (TimeoutException | Unavailable failure) {
            if (abort.isAborted()) throw new IOException("Request aborted");
            return unavailable(policy, original);
        } catch (ExecutionException wrapped) {
            if (abort.isAborted()) throw new IOException("Request aborted");
            if (wrapped.getCause() instanceof Unavailable) return unavailable(policy, original);
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            if (wrapped.getCause() instanceof Error failure) throw failure;
            return unavailable(policy, original);
        } finally {
            cancel.run();
        }
    }

    private static List<Slot> slots(JsonNode messages) {
        int lastUser = -1;
        int lastAssistant = -1;
        for (int index = 0; index < messages.size(); index++) {
            var message = messages.get(index);
            if (message.hasNonNull("cache_control")) return List.of();
            for (var part : message.path("content")) if (part.hasNonNull("cache_control")) return List.of();
            switch (message.path("role").asText()) {
                case "user" -> lastUser = index;
                case "assistant" -> lastAssistant = index;
            }
        }
        if (lastUser < 1) return List.of();
        var pinned = new HashSet<String>();
        if (lastAssistant >= 0) {
            for (var tool : messages.get(lastAssistant).path("tool_calls"))
                pinned.add(tool.path("id").asText());
        }
        var slots = new ArrayList<Slot>();
        for (int index = 0; index < lastUser; index++) {
            var message = messages.get(index);
            String role = message.path("role").asText();
            if (!("user".equals(role)
                    || "tool".equals(role)
                            && !pinned.contains(message.path("tool_call_id").asText()))) continue;
            var content = message.path("content");
            if (content.isTextual()) {
                slots.add(new Slot(index, -1));
            } else if (content.isArray()) {
                for (int part = 0; part < content.size(); part++)
                    if ("text".equals(content.get(part).path("type").asText())
                            && content.get(part).path("text").isTextual()) slots.add(new Slot(index, part));
            }
        }
        return slots;
    }

    private static ObjectNode projection(ObjectNode original, List<Slot> slots, ApacheLlmTransport.Response response) {
        var types = response.headers().allValues("content-type");
        if (response.statusCode() != 200 || types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw new Unavailable();
        var reply = OpenAiChatJson.requestObject(response.body());
        if (reply == null
                || !"messages".equals(reply.path("wire_shape").textValue())
                || !validTurn(reply.path("turn_id"))
                || !tokenCount(reply.path("tokens_before"))
                || !tokenCount(reply.path("tokens_after"))
                || (reply.hasNonNull("tokens_saved") && !tokenCount(reply.path("tokens_saved")))
                || !reply.path("obligations").isArray()
                || !reply.path("obligations").isEmpty()
                || (reply.has("ccr_hashes")
                        && (!reply.path("ccr_hashes").isArray()
                                || !reply.path("ccr_hashes").isEmpty()))
                || (reply.has("compression_skipped")
                        && (!reply.path("compression_skipped").isBoolean()
                                || reply.path("compression_skipped").booleanValue()))) throw new Unavailable();
        var messages = original.path("messages");
        var offered = reply.path("body").path("messages");
        if (!offered.isArray() || offered.size() != messages.size()) throw new Unavailable();
        for (int index = 0; index < messages.size(); index++) {
            var before = messages.get(index);
            var after = offered.get(index);
            if (!after.isObject()) throw new Unavailable();
            for (String key : IDENTITY_FIELDS)
                if (!Objects.equals(before.get(key), after.get(key))) throw new Unavailable();
        }
        ObjectNode result = null;
        for (var slot : slots) {
            String before = slot.text(messages);
            String after = slot.text(offered);
            if (after == null || !StandardCharsets.UTF_8.newEncoder().canEncode(after)) throw new Unavailable();
            if (!after.equals(before) && after.contains(MARKER)) throw new Unavailable();
            if (!after.isBlank() && after.length() < before.length()) {
                if (result == null) result = original.deepCopy();
                slot.write(result.path("messages"), after);
            }
        }
        return result == null || JSON.writeValueAsBytes(result).length >= JSON.writeValueAsBytes(original).length
                ? original
                : result;
    }

    private static boolean tokenCount(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0;
    }

    private static boolean validTurn(JsonNode value) {
        return value.isTextual()
                && !value.textValue().isBlank()
                && value.textValue().length() <= 128;
    }

    private static ObjectNode unavailable(Policy policy, ObjectNode original) {
        if (policy.config().failOpen()) return original;
        throw new OpenAiApi.Failure(502, "server_error", "headroom_error", null, "Context compression is unavailable.");
    }

    private static IllegalArgumentException invalidConfig() {
        return new IllegalArgumentException("Invalid Headroom configuration.");
    }

    private record Slot(int row, int part) {
        String text(JsonNode messages) {
            var content = messages.get(row).path("content");
            if (part < 0) return content.textValue();
            var block = content.path(part);
            return "text".equals(block.path("type").asText())
                    ? block.path("text").textValue()
                    : null;
        }

        void write(JsonNode messages, String text) {
            var message = (ObjectNode) messages.get(row);
            if (part < 0) message.put("content", text);
            else ((ObjectNode) message.path("content").get(part)).put("text", text);
        }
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

    private static final class Unavailable extends RuntimeException {
        Unavailable() {
            super(null, null, false, false);
        }
    }
}
