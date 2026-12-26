package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.function.Consumer;

/** Adapts the provider wire while keeping outbound I/O and accounting on the shared inference path. */
interface NativeLlmProvider {
    boolean supportsRequest(ObjectNode chat, OpenAiEmbeddings.Request embeddings, String model);

    ApacheLlmTransport.Request prepare(
            ObjectNode chat,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            String secret,
            ApacheLlmTransport http,
            long deadline,
            RequestAbortSignal abort,
            LlmCallerStore.Recheck recheck)
            throws Exception;

    default ObjectNode chatResponse(byte[] body) {
        return chatResponse(body, false);
    }

    /**
     * Translates a buffered native response body. {@code legacy} is set when the request declared legacy Chat
     * {@code functions} / {@code function_call} so providers that translate them natively can decode the reply.
     */
    ObjectNode chatResponse(byte[] body, boolean legacy);

    ObjectNode embeddingsResponse(byte[] body, OpenAiEmbeddings.Request input, String nativeModel);

    /** Validate before projecting native vectors into a new envelope that drops provider metadata. */
    static ObjectNode embeddingEnvelope(byte[] body) {
        var source = OpenAiChatJson.object(body);
        if (source == null || source.has("error")) throw OpenAiApi.Failure.provider();
        return source;
    }

    default Stream stream(String nativeModel, int frameLimit) {
        return stream(nativeModel, frameLimit, false);
    }

    /** Streams a native response; {@code legacy} mirrors {@link #chatResponse(byte[], boolean)}. */
    Stream stream(String nativeModel, int frameLimit, boolean legacy);

    String streamContentType();

    interface Stream {
        byte[] next(ByteBuffer batch);

        void accept(byte[] event, Consumer<ObjectNode> emit);

        void end(Consumer<ObjectNode> emit);
    }

    static JsonNode embeddingVector(JsonNode vector, OpenAiEmbeddings.Request input) {
        if (!vector.isArray()
                || vector.isEmpty()
                || vector.size() > 8192
                || input.dimensions() != 0 && vector.size() != input.dimensions()) throw OpenAiApi.Failure.provider();
        var binary = input.base64()
                ? ByteBuffer.allocate(vector.size() * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN)
                : null;
        for (var item : vector) {
            if (!item.isNumber()) throw OpenAiApi.Failure.provider();
            float value = (float) item.doubleValue();
            if (!Float.isFinite(value)) throw OpenAiApi.Failure.provider();
            if (binary != null) binary.putFloat(value);
        }
        return binary == null
                ? vector
                : OpenAiChatJson.JSON
                        .getNodeFactory()
                        .stringNode(Base64.getEncoder().encodeToString(binary.array()));
    }
}
