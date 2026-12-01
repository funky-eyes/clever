package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.http.HttpHeaders;
import java.util.Locale;
import java.util.Set;

/** Strict request and response envelope for raw binary OpenAI-compatible Speech. */
final class OpenAiSpeech {
    private static final int TEXT_LIMIT = 4096;
    private static final Set<String> FIELDS =
            Set.of("model", "input", "voice", "instructions", "response_format", "speed", "stream_format");
    private static final Set<String> VOICES = Set.of(
            "alloy", "ash", "ballad", "cedar", "coral", "echo", "fable", "marin", "nova", "onyx", "sage", "shimmer",
            "verse");
    private static final BigDecimal MIN_SPEED = new BigDecimal("0.25");
    private static final BigDecimal MAX_SPEED = BigDecimal.valueOf(4);

    private OpenAiSpeech() {}

    enum Format {
        MP3("audio/mpeg", "audio/mp3"),
        OPUS("audio/ogg", "audio/opus"),
        AAC("audio/aac"),
        FLAC("audio/flac", "audio/x-flac"),
        WAV("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave"),
        PCM("audio/pcm", "audio/x-pcm");

        private final String mediaType;
        private final Set<String> aliases;

        Format(String mediaType, String... aliases) {
            this.mediaType = mediaType;
            this.aliases = Set.of(aliases);
        }

        String mediaType() {
            return mediaType;
        }

        boolean matches(String value) {
            if (!value.chars().allMatch(c -> c == '\t' || c >= 32 && c <= 126)) return false;
            String mime = value.trim().toLowerCase(Locale.ROOT);
            return "application/octet-stream".equals(mime) || mediaType.equals(mime) || aliases.contains(mime);
        }
    }

    record Request(ObjectNode body, Format format) {}

    static Request request(byte[] bytes) {
        ObjectNode body = OpenAiChatJson.requestObject(bytes);
        if (body == null) throw Failure.invalid(null, "Expected a JSON object.");
        if (!FIELDS.containsAll(body.propertyNames())) throw Failure.invalid(null, "Unsupported Speech request field.");
        if (!text(body.path("model"), 128)) throw Failure.invalid("model", "Expected a model alias.");
        if (!text(body.path("input"), TEXT_LIMIT))
            throw Failure.invalid("input", "Expected nonblank text with at most 4096 UTF-16 code units.");
        var voice = body.path("voice");
        if (!voice.isTextual() || !VOICES.contains(voice.textValue()))
            throw Failure.invalid("voice", "Expected a supported built-in voice.");
        var instructions = body.get("instructions");
        if (instructions != null
                && (!instructions.isTextual() || instructions.textValue().length() > TEXT_LIMIT))
            throw Failure.invalid("instructions", "Expected text with at most 4096 UTF-16 code units.");
        var speed = body.get("speed");
        if (speed != null) {
            if (!speed.isNumber()) throw Failure.invalid("speed", "Expected a number from 0.25 to 4.");
            BigDecimal value = speed.decimalValue();
            if (value.compareTo(MIN_SPEED) < 0 || value.compareTo(MAX_SPEED) > 0)
                throw Failure.invalid("speed", "Expected a number from 0.25 to 4.");
        }
        var stream = body.get("stream_format");
        if (stream != null && !OpenAiChatJson.textEquals(stream, "audio"))
            throw Failure.invalid("stream_format", "Expected the binary audio stream format.");
        return new Request(body, format(body.get("response_format")));
    }

    private static boolean text(JsonNode value, int limit) {
        return value.isTextual()
                && value.textValue().length() <= limit
                && !value.textValue().isBlank();
    }

    private static Format format(JsonNode value) {
        if (value == null) return Format.MP3;
        String name = value.isTextual() ? value.textValue() : "";
        return switch (name) {
            case "mp3" -> Format.MP3;
            case "opus" -> Format.OPUS;
            case "aac" -> Format.AAC;
            case "flac" -> Format.FLAC;
            case "wav" -> Format.WAV;
            case "pcm" -> Format.PCM;
            default -> throw Failure.invalid("response_format", "Unsupported Speech response format.");
        };
    }

    static int length(HttpHeaders headers, Format format, int limit) {
        var types = headers.allValues("content-type");
        if (types.size() != 1 || !format.matches(types.getFirst())) throw Failure.provider();
        var encodings = headers.allValues("content-encoding");
        if (!encodings.isEmpty()
                && (encodings.size() != 1
                        || !"identity".equalsIgnoreCase(encodings.getFirst().trim()))) throw Failure.provider();
        var lengths = headers.allValues("content-length");
        if (lengths.isEmpty()) return -1;
        if (lengths.size() != 1 || !lengths.getFirst().chars().allMatch(c -> c >= '0' && c <= '9'))
            throw Failure.provider();
        try {
            int length = Integer.parseInt(lengths.getFirst());
            if (length > 0 && length <= limit) return length;
        } catch (NumberFormatException ignored) {
            throw Failure.provider();
        }
        throw Failure.provider();
    }
}
