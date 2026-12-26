package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** Process-local cosine index. Replays always resolve through the exact cache and its guards. */
public final class LlmSemanticChatCache {
    private static final double MIN_THRESHOLD = 0.95;
    private static final int MAX_TEXT_LENGTH = 1024;
    static final int MAX_DIMENSIONS = 3072;
    private static final int MAX_ENTRIES = 256;
    private static final int MAX_ENTRIES_PER_NAMESPACE = 32;
    private static final Set<String> SETTINGS_FIELDS =
            Set.of("embedding_model_id", "threshold", "include_history", "include_user_role");

    public record Settings(String embeddingModelId, double threshold, boolean includeHistory, boolean includeUserRole) {
        public Settings(String embeddingModelId, double threshold, boolean includeHistory) {
            this(embeddingModelId, threshold, includeHistory, false);
        }

        public Settings(String embeddingModelId, double threshold) {
            this(embeddingModelId, threshold, false);
        }

        public Settings {
            if (embeddingModelId == null
                    || !embeddingModelId.matches("[A-Za-z0-9_-]{1,36}")
                    || !validThreshold(threshold)) throw invalidSettings();
        }

        public static Settings parse(JsonNode node) {
            if (node == null || !node.isObject() || !SETTINGS_FIELDS.containsAll(node.propertyNames()))
                throw invalidSettings();
            var model = node.path("embedding_model_id");
            var threshold = node.path("threshold");
            if (!model.isTextual() || !threshold.isNumber()) throw invalidSettings();
            try {
                return new Settings(
                        model.textValue(),
                        threshold.doubleValue(),
                        flag(node, "include_history"),
                        flag(node, "include_user_role"));
            } catch (JsonNodeException failure) {
                throw invalidSettings();
            }
        }

        private static boolean flag(JsonNode node, String name) {
            var value = node.get(name);
            if (value == null) return false;
            if (!value.isBoolean()) throw invalidSettings();
            return value.booleanValue();
        }

        public ObjectNode toJson() {
            var output = JSON.createObjectNode()
                    .put("embedding_model_id", embeddingModelId)
                    .put("threshold", threshold);
            if (includeHistory) output.put("include_history", true);
            if (includeUserRole) output.put("include_user_role", true);
            return output;
        }
    }

    record Namespace(
            LlmExactChatCache.Key chatFingerprint,
            String embeddingModelId,
            long embeddingModelVersion,
            String embeddingProviderId,
            long embeddingProviderVersion,
            String embeddingAdapter,
            String embeddingEndpoint,
            String embeddingProviderModel) {}

    record Query(Namespace namespace, String text) {
        @Override
        public String toString() {
            return "Semantic Chat cache query";
        }
    }

    static final class Vector {
        private final double[] coordinates;

        private Vector(double[] coordinates) {
            this.coordinates = coordinates;
        }

        int dimensions() {
            return coordinates.length;
        }

        byte[] sharedBytes() {
            var vector = ByteBuffer.allocate(dimensions() * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            for (double coordinate : coordinates) vector.putFloat((float) coordinate);
            return vector.array();
        }

        double sharedSimilarity(byte[] encoded) {
            if (encoded == null || encoded.length != dimensions() * Float.BYTES) return Double.NaN;
            var bytes = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
            double dot = 0;
            double squares = 0;
            boolean identical = true;
            for (double coordinate : coordinates) {
                float saved = bytes.getFloat();
                if (!Float.isFinite(saved)) return Double.NaN;
                identical &= saved == (float) coordinate;
                dot += coordinate * saved;
                squares += (double) saved * saved;
            }
            if (squares == 0) return Double.NaN;
            return identical ? 1 : Math.min(Math.nextDown(1d), dot / Math.sqrt(squares));
        }

        private double similarity(Vector other) {
            double dot = 0;
            boolean identical = true;
            for (int i = 0; i < coordinates.length; i++) {
                identical &= coordinates[i] == other.coordinates[i];
                dot += coordinates[i] * other.coordinates[i];
            }
            // Rounding a near match up to one must not satisfy an exact threshold.
            return identical ? 1 : Math.min(Math.nextDown(1d), dot);
        }
    }

    private record Entry(Namespace namespace, Vector vector, long expiresAt) {
        boolean expired(long now) {
            return now - expiresAt >= 0;
        }
    }

    private final LinkedHashMap<LlmExactChatCache.Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final LongSupplier ticker;

    LlmSemanticChatCache() {
        this(System::nanoTime);
    }

    LlmSemanticChatCache(LongSupplier ticker) {
        this.ticker = ticker;
    }

    static Query query(
            ObjectNode body,
            String cacheIdentity,
            List<LlmRegistry.Route> chatRoutes,
            long policyVersion,
            LlmRegistry.Route embeddingRoute) {
        return query(body, cacheIdentity, chatRoutes, policyVersion, embeddingRoute, false);
    }

    static Query query(
            ObjectNode body,
            String cacheIdentity,
            List<LlmRegistry.Route> chatRoutes,
            LlmRegistry.ChatPolicy policy,
            LlmRegistry.Route embeddingRoute) {
        return query(
                body,
                cacheIdentity,
                chatRoutes,
                policy.version(),
                embeddingRoute,
                eligibleText(body, policy.semanticCache()),
                policy.cacheScope());
    }

    static Query query(
            ObjectNode body,
            String cacheIdentity,
            List<LlmRegistry.Route> chatRoutes,
            long policyVersion,
            LlmRegistry.Route embeddingRoute,
            boolean includeHistory) {
        return query(
                body,
                cacheIdentity,
                chatRoutes,
                policyVersion,
                embeddingRoute,
                eligibleText(body, includeHistory),
                LlmRegistry.CacheScope.CALLER);
    }

    private static Query query(
            ObjectNode body,
            String cacheIdentity,
            List<LlmRegistry.Route> chatRoutes,
            long policyVersion,
            LlmRegistry.Route embeddingRoute,
            String prompt,
            LlmRegistry.CacheScope scope) {
        if (embeddingRoute == null
                || chatRoutes.isEmpty()
                || embeddingRoute.capability() != LlmRegistry.Capability.EMBEDDINGS
                || !chatRoutes.getFirst().teamId().equals(embeddingRoute.teamId())) return null;
        if (prompt == null) return null;

        var shape = body.deepCopy();
        // Keep the message roles and boundaries in the namespace while comparing their text semantically.
        for (var message : shape.path("messages")) ((ObjectNode) message).put("content", "");
        var fingerprint = LlmExactChatCache.key(shape, cacheIdentity, chatRoutes, policyVersion, false, scope);
        if (fingerprint == null) return null;
        var namespace = new Namespace(
                fingerprint,
                embeddingRoute.modelId(),
                embeddingRoute.modelVersion(),
                embeddingRoute.providerId(),
                embeddingRoute.providerVersion(),
                embeddingRoute.adapter(),
                embeddingRoute.baseUrl(),
                embeddingRoute.providerModel());
        return new Query(namespace, prompt);
    }

    static String eligibleText(ObjectNode body) {
        return eligibleText(body, false);
    }

    static String eligibleText(ObjectNode body, Settings settings) {
        return eligibleText(body, settings.includeHistory(), settings.includeUserRole());
    }

    static String eligibleText(ObjectNode body, boolean includeHistory) {
        return eligibleText(body, includeHistory, false);
    }

    private static String eligibleText(ObjectNode body, boolean includeHistory, boolean includeUserRole) {
        if (!LlmExactChatCache.eligible(body, includeHistory)) return null;
        return boundedText(body.path("messages"), includeHistory, includeUserRole);
    }

    /** Call only after validating the message roles and text-only content. */
    static String boundedText(JsonNode messages, boolean includeHistory, boolean includeUserRole) {
        if (!messages.isArray() || messages.isEmpty()) return null;
        boolean singleUser = messages.size() == 1 && textEquals(messages.get(0).path("role"), "user");
        if (!singleUser && !includeHistory) return null;
        if (singleUser && !includeUserRole) {
            String prompt = textContent(messages.get(0).path("content"));
            return prompt != null && validText(prompt) ? prompt : null;
        }
        var transcript = new StringBuilder();
        boolean hasText = false;
        for (var message : messages) {
            String content = textContent(message.path("content"));
            if (content == null || content.length() > MAX_TEXT_LENGTH) return null;
            hasText |= !content.isBlank();
            transcript
                    .append(message.path("role").textValue())
                    .append(": ")
                    .append(content.replace("\\", "\\\\").replace("\n", "\\n"))
                    .append('\n');
            if (transcript.length() > MAX_TEXT_LENGTH) return null;
        }
        String prompt = transcript.toString();
        return hasText && validText(prompt) ? prompt : null;
    }

    private static String textContent(JsonNode content) {
        if (content.isTextual()) return content.textValue();
        var text = new StringBuilder();
        for (var part : content) {
            String value = part.path("text").textValue();
            if (value.length() > MAX_TEXT_LENGTH - text.length()) return null;
            text.append(value);
        }
        return text.toString();
    }

    private static boolean validText(String prompt) {
        return !prompt.isBlank()
                && prompt.length() <= MAX_TEXT_LENGTH
                && StandardCharsets.UTF_8.newEncoder().canEncode(prompt);
    }

    static Vector vector(GatewayResponse response) {
        if (response == null || response.status() != 200 || response.streaming()) return null;
        var body = OpenAiChatJson.object(response.body());
        if (body == null || !textEquals(body.path("object"), "list")) return null;
        var data = body.path("data");
        if (!data.isArray() || data.size() != 1) return null;
        var item = data.get(0);
        var index = item.path("index");
        var values = item.path("embedding");
        if (!textEquals(item.path("object"), "embedding")
                || !index.isIntegralNumber()
                || !index.canConvertToInt()
                || index.intValue() != 0
                || !values.isArray()
                || values.isEmpty()
                || values.size() > MAX_DIMENSIONS) return null;
        var coordinates = new double[values.size()];
        double scale = 0;
        for (int i = 0; i < coordinates.length; i++) {
            JsonNode coordinate = values.get(i);
            if (!coordinate.isNumber()) return null;
            float value;
            try {
                value = (float) coordinate.doubleValue();
            } catch (JsonNodeException failure) {
                return null;
            }
            if (!Float.isFinite(value)) return null;
            coordinates[i] = value;
            scale = Math.max(scale, Math.abs(value));
        }
        if (scale == 0) return null;
        // Start with the same ratios for proportional inputs, even when their norms round differently.
        double squares = 0;
        for (int i = 0; i < coordinates.length; i++) {
            coordinates[i] /= scale;
            squares += coordinates[i] * coordinates[i];
        }
        double norm = Math.sqrt(squares);
        for (int i = 0; i < coordinates.length; i++) coordinates[i] /= norm;
        return new Vector(coordinates);
    }

    record Match(LlmExactChatCache.Key key, double similarity) {}

    synchronized Match find(Query query, Vector vector, double threshold) {
        if (query == null || vector == null || !validThreshold(threshold)) return null;
        LlmExactChatCache.Key best = null;
        double bestScore = threshold;
        long now = ticker.getAsLong();
        var saved = entries.entrySet().iterator();
        while (saved.hasNext()) {
            var candidate = saved.next();
            var entry = candidate.getValue();
            if (entry.expired(now) || incompatible(entry, query, vector)) {
                saved.remove();
            } else if (entry.namespace().equals(query.namespace())) {
                double score = entry.vector().similarity(vector);
                // Iteration is least to most recently used, so a tie selects the more recent candidate.
                if (score >= bestScore) {
                    best = candidate.getKey();
                    bestScore = score;
                }
            }
        }
        if (best == null) return null;
        entries.get(best);
        return new Match(best, bestScore);
    }

    void put(Query query, Vector vector, LlmExactChatCache.Key key, int ttlSeconds) {
        put(query, vector, key, ttlSeconds, ticker.getAsLong());
    }

    synchronized void put(Query query, Vector vector, LlmExactChatCache.Key key, int ttlSeconds, long now) {
        if (query == null
                || vector == null
                || key == null
                || ttlSeconds < 1
                || ttlSeconds > LlmExactChatCache.MAX_TTL_SECONDS) return;
        entries.put(key, new Entry(query.namespace(), vector, now + TimeUnit.SECONDS.toNanos(ttlSeconds)));
        LlmExactChatCache.Key oldest = null;
        int count = 0;
        var saved = entries.entrySet().iterator();
        while (saved.hasNext()) {
            var candidate = saved.next();
            var entry = candidate.getValue();
            if (entry.expired(now) || incompatible(entry, query, vector)) {
                saved.remove();
            } else if (entry.namespace().equals(query.namespace())) {
                if (oldest == null) oldest = candidate.getKey();
                count++;
            }
        }
        if (count > MAX_ENTRIES_PER_NAMESPACE) entries.remove(oldest);
        if (entries.size() > MAX_ENTRIES) entries.pollFirstEntry();
    }

    synchronized void remove(LlmExactChatCache.Key key) {
        entries.remove(key);
    }

    private static boolean incompatible(Entry entry, Query query, Vector vector) {
        return entry.namespace().equals(query.namespace())
                && entry.vector().coordinates.length != vector.coordinates.length;
    }

    private static boolean validThreshold(double threshold) {
        return threshold >= MIN_THRESHOLD && threshold <= 1;
    }

    private static IllegalArgumentException invalidSettings() {
        return new IllegalArgumentException("Invalid semantic Chat cache settings");
    }
}
