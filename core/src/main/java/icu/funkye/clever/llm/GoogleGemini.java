package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Google AI Studio's native Developer API. */
final class GoogleGemini {
    static final String ADAPTER = "google";
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Set<String> BASE_PATHS = Set.of("", "/", "/v1", "/v1/", "/v1beta", "/v1beta/");

    private GoogleGemini() {}

    static void validateBase(URI base) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null
                || !BASE_PATHS.contains(base.getRawPath()))
            throw new IllegalArgumentException("Invalid Google AI Studio endpoint");
        if ("http".equals(base.getScheme())
                && VertexLlm.loopback(base)
                && base.getPort() > 0
                && base.getPort() <= 65535) return;
        if (!"https".equals(base.getScheme())
                || !"generativelanguage.googleapis.com".equals(base.getHost())
                || base.getPort() != -1 && base.getPort() != 443)
            throw new IllegalArgumentException("Invalid Google AI Studio endpoint");
    }

    static void validateCredential(String key) {
        if (key == null || key.isEmpty() || !key.chars().allMatch(c -> c >= 33 && c <= 126 && c != ','))
            throw new IllegalArgumentException("Invalid Google API key");
    }

    static boolean supportsModel(String model) {
        return model != null && MODEL.matcher(model).matches();
    }

    static boolean requiresChatPolicy(LlmRegistry.ChatPolicy policy) {
        return policy.guardrails() != null
                || policy.externalGuardrails() != null
                || policy.cacheTtlSeconds() != 0
                || policy.semanticCache() != null
                || policy.semanticRouting() != null
                || policy.ensemble() != null
                || policy.headroom() != null;
    }

    static ApacheLlmTransport.Request prepare(
            GeminiGenerateContent.Request input, String providerModel, URI base, String secret) {
        if (!supportsModel(providerModel)) throw Failure.invalid("model", "Invalid Google model ID.");
        var body = input.nativeBody();
        var contents = body.path("contents");
        if (!contents.isArray() || contents.isEmpty())
            throw Failure.invalid("contents", "Expected a nonempty contents array.");
        if (body.has("model")) throw Failure.invalid("model", "Specify the model alias in the request path.");
        validateBase(base);
        validateCredential(secret);
        String version = "/v1".equals(base.getRawPath()) || "/v1/".equals(base.getRawPath()) ? "/v1" : "/v1beta";
        String operation = input.stream() ? "streamGenerateContent?alt=sse" : "generateContent";
        URI target = base.resolve(version + "/models/" + providerModel + ":" + operation);
        return new ApacheLlmTransport.Request(
                target,
                Map.of("x-goog-api-key", secret, "Accept", input.stream() ? "text/event-stream" : "application/json"),
                input.caller().body());
    }

    static ApacheLlmTransport.Request prepareEmbeddings(
            OpenAiEmbeddings.Request input, String providerModel, URI base, String secret) {
        if (!supportsModel(providerModel)) throw Failure.invalid("model", "Invalid Google model ID.");
        if (!input.textInput()) throw Failure.invalid("input", "Google embeddings require text.");
        validateBase(base);
        validateCredential(secret);
        var body = JSON.createObjectNode().setAll(input.body()).put("model", providerModel);
        return new ApacheLlmTransport.Request(
                base.resolve("/v1beta/openai/embeddings"),
                Map.of("Authorization", "Bearer " + secret, "Accept", "application/json"),
                JSON.writeValueAsBytes(body));
    }

    static LlmUsageStore.Counts response(byte[] body, LlmUsageAttempt usage) {
        var root = read(body);
        var candidates = root.path("candidates");
        if ((!candidates.isArray() || candidates.isEmpty()) && !blocked(root)) throw Failure.provider();
        var counts = counts(root);
        if (usage != null && hasContent(candidates)) usage.content();
        return counts;
    }

    private static JsonNode read(byte[] data) {
        var root = OpenAiChatJson.requestObject(data);
        if (root == null
                || root.has("error")
                || !root.has("candidates") && !root.has("promptFeedback") && !root.has("usageMetadata")
                || root.has("candidates") && !root.path("candidates").isArray()
                || root.has("promptFeedback") && !root.path("promptFeedback").isObject()) throw Failure.provider();
        for (var candidate : root.path("candidates")) {
            if (!candidate.isObject()
                    || candidate.has("content") && !candidate.path("content").isObject()
                    || candidate.has("finishReason")
                            && !candidate.path("finishReason").isTextual()
                    || candidate.has("index")
                            && (!whole(candidate.path("index"))
                                    || !candidate.path("index").canConvertToInt())) throw Failure.provider();
        }
        return root;
    }

    private static boolean blocked(JsonNode root) {
        String reason = root.path("promptFeedback").path("blockReason").stringValue("");
        return !reason.isEmpty() && !"BLOCK_REASON_UNSPECIFIED".equals(reason);
    }

    private static boolean hasContent(JsonNode candidates) {
        for (var candidate : candidates) {
            var parts = candidate.path("content").path("parts");
            if (parts.isArray() && !parts.isEmpty()) return true;
        }
        return false;
    }

    private static LlmUsageStore.Counts counts(JsonNode root) {
        var metadata = root.path("usageMetadata");
        if (metadata.isMissingNode()) return null;
        if (!metadata.isObject()) throw Failure.provider();
        long prompt = count(metadata, "promptTokenCount");
        long tools = count(metadata, "toolUsePromptTokenCount");
        long cache = count(metadata, "cachedContentTokenCount");
        long candidates = count(metadata, "candidatesTokenCount");
        long thoughts = count(metadata, "thoughtsTokenCount");
        long total = count(metadata, "totalTokenCount");
        if (!metadata.has("totalTokenCount")) return null;
        long input = prompt + tools;
        if (cache > prompt || total < input + candidates + thoughts) throw Failure.provider();
        return new LlmUsageStore.Counts(
                input, total - input, metadata.has("cachedContentTokenCount") ? cache : null, total);
    }

    private static long count(JsonNode metadata, String name) {
        var value = metadata.path(name);
        if (value.isMissingNode()) return 0;
        if (!whole(value) || !value.canConvertToInt()) throw Failure.provider();
        return value.longValue();
    }

    static final class Stream implements OpenAiStreams.CompletionChunks {
        static final byte[] END = new byte[0];
        private final LlmUsageAttempt usage;
        private final Set<Integer> unfinished = new HashSet<>();
        private final Set<Integer> finished = new HashSet<>();
        private boolean blocked;
        private int remainingBytes;
        private volatile LlmUsageStore.Counts counts;

        Stream(int maxBytes, LlmUsageAttempt usage) {
            remainingBytes = maxBytes;
            this.usage = usage;
        }

        void readBatch(ByteBuffer batch) {
            if (batch.remaining() > remainingBytes) throw Failure.provider();
            remainingBytes -= batch.remaining();
        }

        byte[] end(boolean incomplete) {
            if (incomplete || !unfinished.isEmpty() || finished.isEmpty() && !blocked) throw Failure.provider();
            return END;
        }

        @Override
        public byte[] project(byte[] data) {
            var root = read(data);
            var candidates = root.path("candidates");
            int ordinal = 0;
            for (var candidate : candidates) {
                int index = candidate.path("index").asInt(ordinal++);
                String reason = candidate.path("finishReason").stringValue("");
                if (blocked || index >= 128 || finished.contains(index)) throw Failure.provider();
                if (reason.isEmpty() || "FINISH_REASON_UNSPECIFIED".equals(reason)) unfinished.add(index);
                else {
                    unfinished.remove(index);
                    finished.add(index);
                }
            }
            if (blocked(root)) {
                if (!finished.isEmpty() || !unfinished.isEmpty()) throw Failure.provider();
                blocked = true;
            }
            var reported = GoogleGemini.counts(root);
            if (reported != null) counts = reported;
            if (usage != null && hasContent(candidates)) usage.content();
            return OpenAiStreamChunks.frame(JSON.writeValueAsBytes(root));
        }

        @Override
        public LlmUsageStore.Counts counts() {
            return counts;
        }

        static byte[] error(boolean timeout) {
            return OpenAiStreamChunks.frame(JSON.writeValueAsBytes(GeminiGenerateContent.error(
                    timeout ? 504 : 502,
                    timeout ? "The model provider timed out." : "The model provider stream was interrupted.")));
        }
    }
}
