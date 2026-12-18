package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** Validation of the OpenAI Chat Completions audio output fields. */
final class OpenAiChatAudio {
    private static final Set<String> OPTIONS = Set.of("voice", "format");
    private static final Set<String> FORMATS = Set.of("wav", "aac", "mp3", "flac", "opus", "pcm16");
    private static final Set<String> FIELDS = Set.of("id", "data", "transcript", "expires_at");
    private static final Set<String> INCOMPATIBLE = Set.of(
            "tools",
            "functions",
            "function_call",
            "tool_choice",
            "parallel_tool_calls",
            "response_format",
            "reasoning_effort");
    private static final int MAX_TRANSCRIPT = 65_536;
    private static final int MAX_IDENTIFIER = 128;

    private OpenAiChatAudio() {}

    static void validateRequest(ObjectNode body) {
        var modalities = body.get("modalities");
        var options = body.get("audio");
        if (modalities == null && options == null) return;
        if (options == null
                && modalities != null
                && modalities.isArray()
                && modalities.size() == 1
                && textEquals(modalities.get(0), "text")
                && OpenAiChatContent.hasAudio(body.path("messages"))) return;
        if (modalities == null || !modalities.isArray() || modalities.isEmpty() || modalities.size() > 2)
            throw invalidModalities();
        boolean audio = false;
        boolean text = false;
        for (var modality : modalities) {
            if (textEquals(modality, "audio") && !audio) audio = true;
            else if (textEquals(modality, "text") && !text) text = true;
            else throw invalidModalities();
        }
        if (!audio) throw invalidModalities();
        if (options == null
                || !options.isObject()
                || !OPTIONS.equals(options.propertyNames())
                || !validVoice(options.path("voice"))
                || !options.path("format").isTextual()
                || !FORMATS.contains(options.path("format").textValue()))
            throw Failure.invalid("audio", "Expected an audio voice and a supported output format.");
        if (body.path("stream").asBoolean(false) && !textEquals(options.path("format"), "pcm16"))
            throw Failure.invalid("audio", "Streamed Chat audio requires pcm16.");
        for (var field : INCOMPATIBLE) {
            if (body.hasNonNull(field))
                throw Failure.invalid(field, "This option is unsupported with Chat audio output.");
        }
    }

    private static Failure invalidModalities() {
        return Failure.invalid("modalities", "Expected audio, or text and audio, for Chat audio output.");
    }

    private static boolean validVoice(JsonNode voice) {
        return identifier(voice)
                || voice.isObject() && Set.of("id").equals(voice.propertyNames()) && identifier(voice.path("id"));
    }

    private static boolean identifier(JsonNode node) {
        if (!node.isTextual()) return false;
        var value = node.textValue();
        return !value.isEmpty()
                && value.length() <= MAX_IDENTIFIER
                && value.chars().allMatch(c -> c >= 33 && c <= 126);
    }

    private static boolean transcript(JsonNode node) {
        if (!node.isTextual() || node.textValue().length() > MAX_TRANSCRIPT) return false;
        return java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(node.textValue());
    }

    private static int audioBytes(JsonNode data) {
        if (!data.isTextual() || !OpenAiChatContent.validBase64(data.textValue(), 0)) throw Failure.provider();
        var text = data.textValue();
        int padding = text.endsWith("==") ? 2 : text.endsWith("=") ? 1 : 0;
        return text.length() / 4 * 3 - padding;
    }

    private static boolean expiry(JsonNode node) {
        return OpenAiChatJson.whole(node) && node.longValue() > 0;
    }

    static ObjectNode buffered(JsonNode value, String format, boolean suppressed) {
        if (OpenAiTools.absent(value) && suppressed) return null;
        if (!(value instanceof ObjectNode audio)
                || !FIELDS.equals(audio.propertyNames())
                || !identifier(audio.path("id"))
                || !transcript(audio.path("transcript"))
                || !expiry(audio.path("expires_at"))) throw Failure.provider();
        if ((audioBytes(audio.path("data")) & 1) != 0 && "pcm16".equals(format)) throw Failure.provider();
        return audio;
    }

    static final class Stream {
        private int remaining;
        private String id;
        private int bytes;
        private int transcriptUnits;
        private boolean transcriptSeen;
        private boolean expired;
        private boolean refused;

        Stream(int responseLimit) {
            remaining = responseLimit;
        }

        void frame(int size) {
            if (size > remaining) throw Failure.provider();
            remaining -= size;
        }

        void accept(JsonNode delta, ObjectNode target) {
            if (OpenAiChatJson.nonempty(delta.path("refusal"))) refused = true;
            var value = delta.path("audio");
            if (OpenAiTools.absent(value)) return;
            if (!value.isObject() || !FIELDS.containsAll(value.propertyNames()) || expired) throw Failure.provider();
            var projected = OpenAiChatJson.JSON.createObjectNode();
            var identifier = value.path("id");
            if (!OpenAiTools.absent(identifier)) {
                if (!identifier(identifier) || id != null && !id.equals(identifier.textValue()))
                    throw Failure.provider();
                id = identifier.textValue();
                projected.set("id", identifier);
            }
            if (id == null) throw Failure.provider();
            var text = value.path("transcript");
            if (!OpenAiTools.absent(text)) {
                if (!transcript(text) || text.textValue().length() > MAX_TRANSCRIPT - transcriptUnits)
                    throw Failure.provider();
                transcriptSeen = true;
                transcriptUnits += text.textValue().length();
                projected.set("transcript", text);
            }
            var data = value.path("data");
            if (!OpenAiTools.absent(data)) {
                int size = audioBytes(data);
                if (size > remaining) throw Failure.provider();
                bytes += size;
                projected.set("data", data);
            }
            var expires = value.path("expires_at");
            if (!OpenAiTools.absent(expires)) {
                if (!expiry(expires) || bytes == 0 || (bytes & 1) != 0 || !transcriptSeen) throw Failure.provider();
                expired = true;
                projected.set("expires_at", expires);
            }
            if (projected.isEmpty()) throw Failure.provider();
            target.set("audio", projected);
        }

        void finish(JsonNode reason) {
            if (textEquals(reason, "content_filter")) return;
            if (!expired && !(refused && id == null)) throw Failure.provider();
        }
    }
}
