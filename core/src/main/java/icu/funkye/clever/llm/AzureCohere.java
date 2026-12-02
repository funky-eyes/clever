package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

final class AzureCohere {
    static final String ADAPTER = "azure-cohere";
    private static final String PREFIX = "/providers/cohere";
    private static final Set<String> BASE_PATHS =
            Set.of("", "/", PREFIX, PREFIX + "/", PREFIX + "/v2", PREFIX + "/v2/");

    private record EmbeddingsResult(ObjectNode body, LlmUsageStore.Counts counts)
            implements OpenAiChatAdapter.JsonResult {}

    private AzureCohere() {}

    static void validateBase(URI base) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null
                || !BASE_PATHS.contains(base.getRawPath()))
            throw new IllegalArgumentException("Invalid Foundry resource URL");
    }

    static URI endpoint(URI base, String operation) {
        validateBase(base);
        return base.resolve(PREFIX + "/v2/" + operation);
    }

    static boolean supports(OpenAiEmbeddings.Request input) {
        return input.count() <= 96 && input.textInput();
    }

    static ObjectNode embeddingsRequest(OpenAiEmbeddings.Request input, String deployment) {
        if (!supports(input)) throw Failure.invalid("input", "Foundry Cohere accepts up to 96 text inputs.");
        var body = JSON.createObjectNode()
                .put("model", deployment)
                .put("input_type", input.inputType() == null ? "search_document" : input.inputType());
        var texts = body.putArray("texts");
        var source = input.body().path("input");
        if (source.isArray()) source.forEach(texts::add);
        else texts.add(source);
        body.putArray("embedding_types").add("float");
        if (input.dimensions() != 0) body.put("output_dimension", input.dimensions());
        return body;
    }

    static OpenAiChatAdapter.JsonResult embeddingsResponse(byte[] bytes, String alias, OpenAiEmbeddings.Request input) {
        var upstream = OpenAiChatJson.object(bytes);
        if (upstream == null) throw Failure.provider();
        var vectors = upstream.path("embeddings").path("float");
        if (!vectors.isArray() || vectors.size() != input.count()) throw Failure.provider();
        var projected = JSON.createObjectNode().put("object", "list").put("model", alias);
        var data = projected.putArray("data");
        int index = 0;
        for (var vector : vectors)
            data.addObject()
                    .put("object", "embedding")
                    .put("index", index++)
                    .set("embedding", NativeLlmProvider.embeddingVector(vector, input));

        var counts = OpenAiEmbeddings.cohereCounts(upstream);
        if (counts != null)
            projected.putObject("usage").put("prompt_tokens", counts.input()).put("total_tokens", counts.total());
        var result = OpenAiEmbeddings.response(projected, alias, input);
        return new EmbeddingsResult(result, counts);
    }
}
