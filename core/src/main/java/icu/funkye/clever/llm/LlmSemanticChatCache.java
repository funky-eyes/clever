package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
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
    private static final Set<String> SETTINGS_FIELDS = Set.of("embedding_model_id", "threshold", "include_history");

    public record Settings(String embeddingModelId, double threshold, boolean includeHistory) {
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
            var history = node.path("include_history");
            if (!model.isTextual() || !threshold.isNumber() || (!history.isMissingNode() && !history.isBoolean()))
                throw invalidSettings();
            try {
                return new Settings(model.textValue(), threshold.doubleValue(), history.asBoolean(false));
            } catch (JsonNodeException failure) {
                throw invalidSettings();
            }
        }

        public ObjectNode toJson() {
            var output = JSON.createObjectNode()
                    .put("embedding_model_id", embeddingModelId)
                    .put("threshold", threshold);
            if (includeHistory) output.put("include_history", true);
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
            for (double coordinate : coordinates) {
                float saved = bytes.getFloat();
                if (!Float.isFinite(saved)) return Double.NaN;
                dot += coordinate * saved;
                squares += (double) saved * saved;
            }
            return squares == 0 ? Double.NaN : Math.min(1, dot / Math.sqrt(squares));
        }

        private double similarity(Vector other) {
            if (Arrays.equals(coordinates, other.coordinates)) return 1;
            double dot = 0;
            for (int i = 0; i < coordinates.length; i++) dot += coordinates[i] * other.coordinates[i];
            return Math.min(1, dot);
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
                policy.semanticCache().includeHistory());
    }

    static Query query(
            ObjectNode body,
            String cacheIdentity,
            List<LlmRegistry.Route> chatRoutes,
            long policyVersion,
            LlmRegistry.Route embeddingRoute,
            boolean includeHistory) {
        if (embeddingRoute == null
                || chatRoutes.isEmpty()
                || embeddingRoute.capability() != LlmRegistry.Capability.EMBEDDINGS
                || !chatRoutes.getFirst().teamId().equals(embeddingRoute.teamId())) return null;
        String prompt = eligibleText(body, includeHistory);
        if (prompt == null) return null;

        var shape = body.deepCopy();
        // Keep the message roles and boundaries in the namespace while comparing their text semantically.
        for (var message : shape.path("messages")) ((ObjectNode) message).put("content", "");
        var fingerprint = LlmExactChatCache.key(shape, cacheIdentity, chatRoutes, policyVersion);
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
        return eligibleText(body, settings.includeHistory());
    }

    static String eligibleText(ObjectNode body, boolean includeHistory) {
        var messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty() || !LlmExactChatCache.eligible(body, includeHistory)) return null;
        if (messages.size() == 1 && textEquals(messages.get(0).path("role"), "user")) {
            String prompt = textContent(messages.get(0).path("content"));
            return prompt != null && validText(prompt) ? prompt : null;
        }
        if (!includeHistory) return null;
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
        double squares = 0;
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
            squares += (double) value * value;
        }
        if (squares == 0) return null;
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

    synchronized void put(Query query, Vector vector, LlmExactChatCache.Key key, int ttlSeconds) {
        if (query == null
                || vector == null
                || key == null
                || ttlSeconds < 1
                || ttlSeconds > LlmExactChatCache.MAX_TTL_SECONDS) return;
        long now = ticker.getAsLong();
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
