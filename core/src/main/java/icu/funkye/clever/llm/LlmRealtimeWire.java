package icu.funkye.clever.llm;

import icu.funkye.clever.routing.WebSocketEndpoint;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

final class LlmRealtimeWire {
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern EVENT_ITEM_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Set<String> CLIENT_EVENTS = Set.of(
            "session.update",
            "input_audio_buffer.append",
            "input_audio_buffer.commit",
            "input_audio_buffer.clear",
            "conversation.item.create",
            "conversation.item.retrieve",
            "conversation.item.truncate",
            "conversation.item.delete",
            "response.create",
            "response.cancel");
    private static final int MAX_COMPLETIONS = 512;
    private static final long MAX_EVENT_TOKENS = Integer.MAX_VALUE;
    private static final String AZURE_PREVIEW_VERSION = "2024-10-01-preview";

    private LlmRealtimeWire() {}

    static String alias(String query) {
        if (query == null
                || !query.startsWith("model=")
                || !MODEL.matcher(query.substring(6)).matches())
            throw OpenAiApi.Failure.invalid("model", "Exactly one Realtime model alias is required.");
        return query.substring(6);
    }

    record Target(URI uri, String host, InetSocketAddress address, boolean tls) {}

    static Target target(URI base, String providerModel, UpstreamTargetPolicy policy) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null
                || providerModel == null
                || !MODEL.matcher(providerModel).matches()) throw OpenAiApi.Failure.provider();
        String rawPath = base.getRawPath();
        if (rawPath == null || !rawPath.matches("(?:/[A-Za-z0-9_-]+)*/?")) throw OpenAiApi.Failure.provider();
        if (rawPath.endsWith("/")) rawPath = rawPath.substring(0, rawPath.length() - 1);
        return pin(base, rawPath + "/realtime?model=" + providerModel, policy);
    }

    static Target azureTarget(URI base, String deployment, UpstreamTargetPolicy policy) {
        if (deployment == null || !AzureOpenAi.deployment(deployment)) throw OpenAiApi.Failure.provider();
        final String version;
        try {
            String configured = AzureOpenAi.version(base);
            version = base.getRawQuery() == null ? AZURE_PREVIEW_VERSION : configured;
        } catch (IllegalArgumentException invalid) {
            throw OpenAiApi.Failure.provider();
        }
        String path = "v1".equals(version)
                ? "/openai/v1/realtime?model=" + deployment
                : "/openai/realtime?api-version=" + version + "&deployment=" + deployment;
        return pin(base, path, policy);
    }

    static Target pin(URI base, String operation, UpstreamTargetPolicy policy) {
        boolean tls = "https".equalsIgnoreCase(base.getScheme());
        if (!tls && !"http".equalsIgnoreCase(base.getScheme())) throw OpenAiApi.Failure.provider();
        int port = base.getPort() < 0 ? (tls ? 443 : 80) : base.getPort();
        var pinned = policy.resolveHostPort(base.getHost(), port);
        if (!tls && pinned.addresses().stream().anyMatch(address -> !address.isLoopbackAddress()))
            throw OpenAiApi.Failure.provider();
        var uri = URI.create((tls ? "wss://" : "ws://") + base.getRawAuthority() + operation);
        // Use a validated address directly. The original authority is retained for SNI and HTTP Host.
        return new Target(
                uri, base.getHost(), new InetSocketAddress(pinned.addresses().getFirst(), port), tls);
    }

    static boolean validSecret(String secret) {
        return secret != null && !secret.isEmpty() && secret.chars().allMatch(c -> c > 32 && c < 127);
    }

    static ObjectNode event(String text) {
        var event = eventObject(text);
        return event != null && event.path("type").isTextual() ? event : null;
    }

    /** Parse Realtime and Fun-ASR JSON before checking protocol-specific fields. */
    static ObjectNode eventObject(String text) {
        if (text == null || text.length() > WebSocketEndpoint.MAX_MESSAGE_BYTES) return null;
        if (!OpenAiChatJson.wellFormedUnicode(text)) return null;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > WebSocketEndpoint.MAX_MESSAGE_BYTES) return null;
        var event = OpenAiChatJson.object(bytes);
        if (event == null) return null;
        if (text.contains("\\u") && !OpenAiChatJson.wellFormedJsonStrings(event)) return null;
        return event;
    }

    static String callerEvent(String text, ObjectNode event, String alias, String providerModel) {
        String type = event.path("type").stringValue(null);
        if (!CLIENT_EVENTS.contains(type) || !boundModel(event, alias)) return null;
        var nested =
                switch (type) {
                    case "session.update" -> event.path("session");
                    case "response.create" -> event.path("response");
                    default -> null;
                };
        if ("session.update".equals(type) && nested.isMissingNode()) return null;
        if (nested != null && !nested.isMissingNode()) {
            if (!(nested instanceof ObjectNode settings)
                    || !boundModel(settings, alias)
                    || !functionTools(settings.path("tools"))
                    || ("session.update".equals(type)
                            && settings.has("type")
                            && !"realtime".equals(settings.path("type").stringValue(null)))) return null;
            if (settings.has("model")) {
                if ("session.update".equals(type)) settings.put("model", providerModel);
                else settings.remove("model");
            }
        }
        boolean changed = event.remove("model") != null || nested != null;
        if (changed) {
            String forwarded = OpenAiChatJson.JSON.writeValueAsString(event);
            return forwarded.getBytes(StandardCharsets.UTF_8).length <= WebSocketEndpoint.MAX_MESSAGE_BYTES
                    ? forwarded
                    : null;
        }
        return text;
    }

    private static boolean boundModel(ObjectNode object, String alias) {
        return !object.has("model") || alias.equals(object.path("model").stringValue(null));
    }

    private static boolean functionTools(JsonNode tools) {
        if (tools.isMissingNode() || tools.isNull()) return true;
        if (!tools.isArray()) return false;
        for (var tool : tools) if (!"function".equals(tool.path("type").stringValue(null))) return false;
        return true;
    }

    static String supplierEvent(String text, ObjectNode event, String alias) {
        var type = event.path("type").stringValue(null);
        if (("session.created".equals(type) || "session.updated".equals(type))
                && event.path("session") instanceof ObjectNode session) {
            session.remove("client_secret");
            session.remove("clientSecret");
            session.put("model", alias);
            String projected = OpenAiChatJson.JSON.writeValueAsString(event);
            if (projected.getBytes(StandardCharsets.UTF_8).length > WebSocketEndpoint.MAX_MESSAGE_BYTES) return null;
            return projected;
        }
        return text;
    }

    /** Bounded session ledger. A response or transcribed audio part contributes usage once. */
    static final class Usage {
        private final ReentrantLock lock = new ReentrantLock();

        private record Completion(String id, int contentIndex) {}

        private final Set<Completion> done = new HashSet<>();
        private long input;
        private long output;
        private long cached;
        private boolean hasUsage;
        private boolean cacheKnown = true;
        private boolean complete = true;

        boolean observe(ObjectNode event) {
            lock.lock();
            try {
                String type = event.path("type").stringValue(null);
                if ("conversation.item.input_audio_transcription.completed".equals(type)) {
                    var usage = event.path("usage");
                    // Some ASR models report seconds. A duration is not a token count.
                    if (!"tokens".equals(usage.path("type").stringValue(null))) return true;
                    String itemId = event.path("item_id").stringValue(null);
                    var index = event.path("content_index");
                    if (!validId(itemId)
                            || !index.isIntegralNumber()
                            || !index.canConvertToInt()
                            || index.intValue() < 0) return false;
                    return record(new Completion(itemId, index.intValue()), usage, true);
                }
                if (!"response.done".equals(type)) return true;
                var response = event.path("response");
                String id = response.path("id").stringValue(null);
                return validId(id) && record(new Completion(id, -1), response.path("usage"), false);
            } finally {
                lock.unlock();
            }
        }

        private boolean record(Completion completion, JsonNode usage, boolean transcription) {
            if (done.contains(completion)) return true;
            if (!hasCapacity()) return false;
            if (usage.isMissingNode() || usage.isNull()) {
                complete = false;
                done.add(completion);
                return true;
            }
            long in = token(usage.path("input_tokens"));
            long out = token(usage.path("output_tokens"));
            long total = token(usage.path("total_tokens"));
            var cache = usage.path("input_token_details").path("cached_tokens");
            boolean absentCache = !transcription && (cache.isNull() || cache.isMissingNode());
            long hit = transcription || absentCache ? 0 : token(cache);
            if (in < 0 || out < 0 || total != in + out || hit < 0 || hit > in) return false;
            done.add(completion);
            input += in;
            output += out;
            cached += hit;
            cacheKnown &= !absentCache;
            hasUsage = true;
            return true;
        }

        private static boolean validId(String id) {
            return id != null && EVENT_ITEM_ID.matcher(id).matches();
        }

        boolean hasCapacity() {
            lock.lock();
            try {
                return done.size() < MAX_COMPLETIONS;
            } finally {
                lock.unlock();
            }
        }

        LlmUsageStore.Counts counts() {
            lock.lock();
            try {
                return hasUsage && complete
                        ? new LlmUsageStore.Counts(input, output, cacheKnown ? cached : null, input + output)
                        : null;
            } finally {
                lock.unlock();
            }
        }

        private static long token(JsonNode value) {
            return value.isIntegralNumber()
                            && value.canConvertToLong()
                            && value.longValue() >= 0
                            && value.longValue() <= MAX_EVENT_TOKENS
                    ? value.longValue()
                    : -1;
        }
    }
}
