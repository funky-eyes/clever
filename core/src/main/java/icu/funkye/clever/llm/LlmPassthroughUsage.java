package icu.funkye.clever.llm;

import icu.funkye.clever.routing.JsonContentType;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;

/** Observes eligible complete JSON bodies alongside the byte relay. */
final class LlmPassthroughUsage {
    private static final int MAX_INSPECTION_BYTES = 256 * 1024;
    private static final long MAX_TOKENS = 0xffff_ffffL;

    private LlmPassthroughUsage() {}

    static LlmPassthroughMatch.BufferedUsage request(
            LlmPassthroughMatch match, String method, ContentType type, byte[] bytes) {
        if (match == null
                || match.bufferedUsage() == null
                || !"POST".equals(method)
                || type == null
                || !"application/json".equals(type.getMimeType())
                || bytes.length > MAX_INSPECTION_BYTES) return null;
        var body = OpenAiChatJson.object(bytes);
        if (body == null || body.path("stream").asBoolean(false)) return null;
        boolean recognized =
                switch (match.bufferedUsage()) {
                    case RERANK ->
                        body.path("query").isTextual() && body.path("documents").isArray();
                    case DASHSCOPE_NATIVE ->
                        body.path("model").isTextual() && body.path("input").isObject();
                };
        return recognized ? match.bufferedUsage() : null;
    }

    static Capture response(LlmPassthroughMatch.BufferedUsage mode, int length, String contentType) {
        return mode != null && length <= MAX_INSPECTION_BYTES && JsonContentType.matches(contentType)
                ? new Capture(mode)
                : null;
    }

    static final class Capture {
        private final LlmPassthroughMatch.BufferedUsage mode;
        private ByteArrayOutputStream collected = new ByteArrayOutputStream();

        Capture(LlmPassthroughMatch.BufferedUsage mode) {
            this.mode = mode;
        }

        void append(byte[] chunk) {
            if (collected == null) return;
            if (chunk.length > MAX_INSPECTION_BYTES - collected.size()) collected = null;
            else collected.writeBytes(chunk);
        }

        LlmUsageStore.Counts counts() {
            if (collected == null) return null;
            var body = OpenAiChatJson.object(collected.toByteArray());
            collected = null;
            if (body == null) return null;
            if (mode == LlmPassthroughMatch.BufferedUsage.DASHSCOPE_NATIVE) return dashScope(body.path("usage"));
            var counts = OpenAiRerank.counts(body);
            return counts != null && counts.total() <= MAX_TOKENS ? counts : null;
        }
    }

    private static LlmUsageStore.Counts dashScope(JsonNode usage) {
        try {
            Long total = count(usage.path("total_tokens"));
            Long input = aliases(usage, "input_tokens", "prompt_tokens");
            Long output = aliases(usage, "output_tokens", "completion_tokens");
            Long images = count(usage.path("image_tokens"));
            Long cached = maximum(
                    usage.path("prompt_tokens_details").path("cached_tokens"),
                    usage.path("input_tokens_details").path("cached_tokens"));
            if (total == null && input == null && output == null && images == null) return null;
            long completion = zero(output);
            long prompt = total == null ? zero(input) + zero(images) : total - completion;
            if (prompt < zero(input) || prompt < zero(cached) || prompt + completion > MAX_TOKENS) return null;
            return new LlmUsageStore.Counts(prompt, completion, cached, prompt + completion);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static Long aliases(JsonNode node, String primary, String alternate) {
        Long first = count(node.path(primary));
        Long next = count(node.path(alternate));
        if (first == null) return next;
        if (next != null && !first.equals(next)) throw new IllegalArgumentException("Inconsistent usage count");
        return first;
    }

    private static Long maximum(JsonNode first, JsonNode next) {
        Long a = count(first), b = count(next);
        if (a == null) return b;
        if (b == null) return a;
        return Math.max(a, b);
    }

    private static Long count(JsonNode node) {
        if (node.isMissingNode()) return null;
        if (!OpenAiChatJson.whole(node) || node.longValue() > MAX_TOKENS)
            throw new IllegalArgumentException("Invalid passthrough usage count");
        return node.longValue();
    }

    private static long zero(Long value) {
        return value == null ? 0 : value;
    }
}
