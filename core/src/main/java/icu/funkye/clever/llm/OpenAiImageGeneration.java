package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;

/** Buffered JSON contract for OpenAI-compatible raster image generation. */
final class OpenAiImageGeneration {
    private static final Set<String> FIELDS = Set.of(
            "model", "prompt", "n", "size", "quality", "background", "output_format", "output_compression", "stream");
    private static final Set<String> SIZES = Set.of("auto", "1024x1024", "1536x1024", "1024x1536");
    private static final Set<String> QUALITIES = Set.of("auto", "low", "medium", "high", "xhigh", "max");
    private static final Set<String> BACKGROUNDS = Set.of("auto", "opaque", "transparent");
    private static final Pattern RASTER_SIZE = Pattern.compile("[1-9][0-9]{0,3}x[1-9][0-9]{0,3}");
    private static final int MAX_PROMPT = 32_000;

    private OpenAiImageGeneration() {}

    enum Format {
        PNG("png", "89504e470d0a1a0a"),
        JPEG("jpeg", "ffd8ff"),
        WEBP("webp", "52494646");

        private final String wireName;
        private final byte[] signature;

        Format(String wireName, String signature) {
            this.wireName = wireName;
            this.signature = HexFormat.of().parseHex(signature);
        }

        boolean matches(String data) {
            if (data.length() < 16 || !OpenAiChatContent.validBase64(data, 0)) return false;
            // Decode one bounded prefix to validate the type without allocating a second image.
            return matchesPrefix(Base64.getDecoder().decode(data.substring(0, 16)));
        }

        boolean matchesPrefix(byte[] prefix) {
            if (prefix.length < 12
                    || !java.util.Arrays.equals(signature, 0, signature.length, prefix, 0, signature.length))
                return false;
            return this != WEBP || prefix[8] == 'W' && prefix[9] == 'E' && prefix[10] == 'B' && prefix[11] == 'P';
        }
    }

    record Request(ObjectNode body, Format format) {}

    record Result(ObjectNode body, LlmUsageStore.Counts counts) implements OpenAiChatAdapter.JsonResult {}

    static Request request(byte[] bytes) {
        return request(OpenAiChatJson.requestObject(bytes));
    }

    static Request request(ObjectNode body) {
        if (body == null) throw Failure.invalid(null, "Expected a JSON object.");
        if (!FIELDS.containsAll(body.propertyNames()))
            throw Failure.invalid(null, "Unsupported Image Generation request field.");
        if (!text(body.path("model"), 128)) throw Failure.invalid("model", "Expected a model alias.");
        if (!text(body.path("prompt"), MAX_PROMPT))
            throw Failure.invalid("prompt", "Expected nonblank text with at most 32000 UTF-16 code units.");
        var count = body.get("n");
        if (count != null && (!count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() != 1))
            throw Failure.invalid("n", "Image Generation supports one image per request.");
        var stream = body.get("stream");
        if (stream != null && (!stream.isBoolean() || stream.booleanValue()))
            throw Failure.invalid("stream", "Image Generation supports buffered JSON.");
        option(body, "size", SIZES);
        option(body, "quality", QUALITIES);
        option(body, "background", BACKGROUNDS);
        var format = format(body.get("output_format"));
        if (format == Format.JPEG && OpenAiChatJson.textEquals(body.path("background"), "transparent"))
            throw Failure.invalid("background", "Transparent images require PNG or WebP.");
        var compression = body.get("output_compression");
        if (compression != null
                && (format == Format.PNG
                        || !compression.isIntegralNumber()
                        || !compression.canConvertToInt()
                        || compression.intValue() < 0
                        || compression.intValue() > 100))
            throw Failure.invalid("output_compression", "Expected an integer from 0 to 100 for JPEG or WebP.");
        return new Request(body, format);
    }

    private static boolean text(JsonNode value, int limit) {
        return value.isTextual()
                && value.textValue().length() <= limit
                && !value.textValue().isBlank();
    }

    private static void option(ObjectNode body, String name, Set<String> values) {
        if (body.has(name)
                && (!body.path(name).isTextual()
                        || !values.contains(body.path(name).textValue())))
            throw Failure.invalid(name, "Unsupported Image Generation option.");
    }

    private static Format format(JsonNode value) {
        if (value == null) return Format.PNG;
        for (var format : Format.values()) if (OpenAiChatJson.textEquals(value, format.wireName)) return format;
        throw Failure.invalid("output_format", "Expected PNG, JPEG or WebP.");
    }

    static Result response(byte[] bytes, Request request) {
        var source = OpenAiChatJson.object(bytes);
        // A document that also carries an error member is not a generated image, however valid its other fields.
        if (source == null || source.has("error") || !OpenAiChatJson.whole(source.path("created")))
            throw Failure.provider();
        var data = source.path("data");
        if (!data.isArray()
                || data.size() != 1
                || !data.get(0).isObject()
                || data.get(0).has("url")) throw Failure.provider();
        var image = data.get(0).path("b64_json");
        if (!image.isTextual() || !request.format().matches(image.textValue())) throw Failure.provider();

        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("created", source.path("created").longValue());
        result.putArray("data").addObject().set("b64_json", image);
        var format = source.get("output_format");
        if (format != null) {
            if (!OpenAiChatJson.textEquals(format, request.format().wireName)) throw Failure.provider();
            result.set("output_format", format);
        }
        var size = source.get("size");
        if (size != null) {
            if (!size.isTextual() || !RASTER_SIZE.matcher(size.textValue()).matches()) throw Failure.provider();
            result.set("size", size);
        }
        responseOption(source, result, "quality", QUALITIES);
        responseOption(source, result, "background", BACKGROUNDS);
        return new Result(result, usage(source.get("usage"), result));
    }

    private static void responseOption(ObjectNode source, ObjectNode result, String name, Set<String> values) {
        var value = source.get(name);
        if (value == null) return;
        if (!value.isTextual() || !values.contains(value.textValue())) throw Failure.provider();
        result.set(name, value);
    }

    private static LlmUsageStore.Counts usage(JsonNode source, ObjectNode result) {
        if (source == null || source.isNull()) return null;
        var input = source.path("input_tokens");
        var output = source.path("output_tokens");
        var total = source.path("total_tokens");
        if (!OpenAiChatJson.whole(input)
                || !OpenAiChatJson.whole(output)
                || !OpenAiChatJson.whole(total)
                || total.longValue() - input.longValue() != output.longValue()) throw Failure.provider();
        var usage = result.putObject("usage")
                .put("input_tokens", input.longValue())
                .put("output_tokens", output.longValue())
                .put("total_tokens", total.longValue());
        copyTokenDetails(source, usage, "input_tokens_details", input.longValue());
        copyTokenDetails(source, usage, "output_tokens_details", output.longValue());
        return new LlmUsageStore.Counts(input.longValue(), output.longValue(), null, total.longValue());
    }

    private static void copyTokenDetails(JsonNode source, ObjectNode usage, String name, long maximum) {
        var details = source.get(name);
        if (details == null || details.isNull()) return;
        if (!details.isObject()) throw Failure.provider();
        var text = details.path("text_tokens");
        var image = details.path("image_tokens");
        if (!OpenAiChatJson.whole(text)
                || !OpenAiChatJson.whole(image)
                || text.longValue() > maximum
                || image.longValue() > maximum - text.longValue()) throw Failure.provider();
        usage.putObject(name).put("text_tokens", text.longValue()).put("image_tokens", image.longValue());
    }
}
