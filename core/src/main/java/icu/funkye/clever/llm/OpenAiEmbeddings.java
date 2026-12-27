package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.sameCountOrMissing;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** The bounded, buffered subset of the OpenAI Embeddings wire contract. */
final class OpenAiEmbeddings {
    private static final int MAX_BATCH = 2048;
    private static final int MAX_TOKEN_IDS = 8192;
    private static final int MAX_DIMENSIONS = 8192;
    private static final int MAX_BASE64_CHARS = ((MAX_DIMENSIONS * Float.BYTES + 2) / 3) * 4;
    private static final Set<String> FIELDS =
            Set.of("model", "input", "encoding_format", "dimensions", "user", "input_type", "embedding_types");
    private static final Set<String> INPUT_TYPES =
            Set.of("search_document", "search_query", "classification", "clustering");

    record Request(ObjectNode body, int count, boolean base64, int dimensions) {
        String inputType() {
            return body.path("input_type").stringValue(null);
        }

        boolean textInput() {
            var input = body.path("input");
            return input.isTextual() || (input.isArray() && input.path(0).isTextual());
        }
    }

    private OpenAiEmbeddings() {}

    static Request request(byte[] bytes) {
        var body = OpenAiChatJson.object(bytes);
        if (body == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        if (!FIELDS.containsAll(body.propertyNames()))
            throw Failure.invalid(null, "Unsupported embeddings request field.");
        if (!text(body.path("model"), 128)) throw Failure.invalid("model", "Expected a model alias.");
        if (body.has("user") && !text(body.path("user"), 128))
            throw Failure.invalid("user", "Expected a nonblank string of up to 128 characters.");
        var format = body.path("encoding_format");
        boolean base64 = format.isTextual() && "base64".equals(format.textValue());
        if (body.has("encoding_format") && !base64 && !matches(format, "float"))
            throw Failure.invalid("encoding_format", "Expected float or base64.");
        var types = body.get("embedding_types");
        if (types != null) {
            if (!types.isArray()
                    || types.size() != 1
                    || !matches(types.get(0), "float") && !matches(types.get(0), "base64"))
                throw Failure.invalid("embedding_types", "Expected one encoding, float or base64.");
            if (body.has("encoding_format") && !format.equals(types.get(0)))
                throw Failure.invalid("embedding_types", "The embedding encoding options disagree.");
            base64 = matches(types.get(0), "base64");
        }
        var inputType = body.path("input_type");
        if (body.has("input_type") && (!inputType.isTextual() || !INPUT_TYPES.contains(inputType.textValue())))
            throw Failure.invalid("input_type", "Expected a supported Cohere text input type.");
        var length = body.path("dimensions");
        if (body.has("dimensions") && (!index(length, MAX_DIMENSIONS + 1) || length.intValue() == 0))
            throw Failure.invalid("dimensions", "Expected an integer from 1 to 8192.");
        return new Request(body, inputs(body.path("input")), base64, length.asInt(0));
    }

    private static int inputs(JsonNode input) {
        if (text(input, Integer.MAX_VALUE)) return 1;
        if (input.isArray() && !input.isEmpty()) {
            JsonNode first = input.get(0);
            if (first.isIntegralNumber() && tokens(input)) return 1;
            if (input.size() <= MAX_BATCH) {
                boolean valid = true;
                for (JsonNode item : input) {
                    if (first.isArray() ? !tokens(item) : !text(item, Integer.MAX_VALUE)) {
                        valid = false;
                        break;
                    }
                }
                if (valid) return input.size();
            }
        }
        throw Failure.invalid("input", "Expected nonblank text or token IDs, or a homogeneous batch.");
    }

    private static boolean tokens(JsonNode input) {
        if (!input.isArray() || input.isEmpty() || input.size() > MAX_TOKEN_IDS) return false;
        for (JsonNode id : input)
            if (!id.isIntegralNumber() || !id.canConvertToInt() || id.intValue() < 0) return false;
        return true;
    }

    static ObjectNode response(byte[] bytes, String alias, Request request) {
        return response(OpenAiChatJson.object(bytes), alias, request);
    }

    static ObjectNode response(ObjectNode src, String alias, Request request) {
        return response(src, alias, request, false);
    }

    static ObjectNode response(ObjectNode src, String alias, Request request, boolean omittedZeroIndex) {
        // A document that also carries a top-level error member is not a successful embedding list.
        if (src == null || src.has("error") || !matches(src.path("object"), "list") || !text(src.path("model"), 255))
            throw Failure.provider();
        var data = src.path("data");
        if (!data.isArray() || data.size() != request.count()) throw Failure.provider();
        var vectors = new ObjectNode[request.count()];
        int dimensions = request.dimensions();
        for (var item : data) {
            var position = item.path("index");
            if (!matches(item.path("object"), "embedding")) throw Failure.provider();
            if (!index(position, vectors.length) && !(omittedZeroIndex && position.isMissingNode()))
                throw Failure.provider();
            int i = position.isMissingNode() ? 0 : position.intValue();
            if (vectors[i] != null) throw Failure.provider();
            var vector = item.path("embedding");
            int size = request.base64() ? base64Dimensions(vector) : floatDimensions(vector);
            if (dimensions != 0 && size != dimensions) throw Failure.provider();
            dimensions = size;
            var entry = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("object", "embedding")
                    .put("index", i);
            entry.set("embedding", vector);
            vectors[i] = entry;
        }
        var result =
                OpenAiChatJson.JSON.createObjectNode().put("object", "list").put("model", alias);
        var output = result.putArray("data");
        for (var entry : vectors) output.add(entry);
        if (src.has("usage")) {
            var usage = src.path("usage");
            var prompt = usage.path("prompt_tokens");
            var total = usage.path("total_tokens");
            // Embeddings generate nothing: aliases must agree with prompt_tokens and generated counts must be zero.
            if (!whole(prompt)
                    || !whole(total)
                    || total.longValue() != prompt.longValue()
                    || !sameCountOrMissing(usage.path("input_tokens"), prompt.longValue())
                    || !sameCountOrMissing(usage.path("output_tokens"), 0)
                    || !sameCountOrMissing(usage.path("completion_tokens"), 0)) throw Failure.provider();
            result.putObject("usage").put("prompt_tokens", prompt.longValue()).put("total_tokens", total.longValue());
        }
        return result;
    }

    static LlmUsageStore.Counts cohereCounts(JsonNode upstream) {
        var reported = upstream.path("meta").path("billed_units").path("input_tokens");
        return OpenAiChatJson.whole(reported)
                ? new LlmUsageStore.Counts(reported.longValue(), 0, null, reported.longValue())
                : null;
    }

    static double[] normalizedVector(JsonNode item, int index, int dimensions) {
        var position = item.path("index");
        var values = item.path("embedding");
        if (!OpenAiChatJson.textEquals(item.path("object"), "embedding")
                || !position.isIntegralNumber()
                || !position.canConvertToInt()
                || position.intValue() != index
                || !values.isArray()
                || values.isEmpty()
                || values.size() > MAX_DIMENSIONS
                || (dimensions != 0 && values.size() != dimensions)) return null;
        var vector = new double[values.size()];
        double scale = 0;
        try {
            for (int i = 0; i < vector.length; i++) {
                var node = values.get(i);
                if (!node.isNumber()) return null;
                float value = (float) node.doubleValue();
                if (!Float.isFinite(value)) return null;
                vector[i] = value;
                scale = Math.max(scale, Math.abs(value));
            }
        } catch (JsonNodeException failure) {
            return null;
        }
        if (scale == 0) return null;
        // Start with the same ratios for proportional inputs, even when their norms round differently.
        double squares = 0;
        for (int i = 0; i < vector.length; i++) {
            vector[i] /= scale;
            squares += vector[i] * vector[i];
        }
        double norm = Math.sqrt(squares);
        for (int i = 0; i < vector.length; i++) vector[i] /= norm;
        return vector;
    }

    static double cosine(double[] a, double[] b) {
        boolean identical = true;
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            identical &= a[i] == b[i];
            sum += a[i] * b[i];
        }
        // Rounding a near match up to one must not satisfy an exact threshold.
        return identical ? 1 : Math.min(Math.nextDown(1d), sum);
    }

    private static int floatDimensions(JsonNode vector) {
        if (!vector.isArray() || vector.isEmpty() || vector.size() > MAX_DIMENSIONS) throw Failure.provider();
        try {
            for (JsonNode value : vector)
                if (!value.isNumber() || !Float.isFinite((float) value.doubleValue())) throw Failure.provider();
            return vector.size();
        } catch (JsonNodeException e) {
            throw Failure.provider();
        }
    }

    private static int base64Dimensions(JsonNode vector) {
        if (!text(vector, MAX_BASE64_CHARS)) throw Failure.provider();
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(vector.textValue());
        } catch (IllegalArgumentException e) {
            throw Failure.provider();
        }
        if (decoded.length == 0 || decoded.length % Float.BYTES != 0 || decoded.length / Float.BYTES > MAX_DIMENSIONS)
            throw Failure.provider();
        var values = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN);
        while (values.hasRemaining()) if (!Float.isFinite(values.getFloat())) throw Failure.provider();
        return decoded.length / Float.BYTES;
    }

    private static boolean text(JsonNode node, int limit) {
        return node.isTextual()
                && node.textValue().length() <= limit
                && !node.textValue().isBlank()
                && OpenAiChatJson.wellFormedUnicode(node.textValue());
    }

    private static boolean matches(JsonNode node, String expected) {
        return node.isTextual() && expected.equals(node.textValue());
    }

    private static boolean index(JsonNode value, int bound) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0 && value.intValue() < bound;
    }
}
