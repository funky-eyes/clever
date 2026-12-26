package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import tools.jackson.databind.node.ObjectNode;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Titan accepts one text per signed invocation. Each item must enter the full gateway dispatch path. */
final class BedrockTitanBatch {
    private final OpenAiEmbeddings.Request request;

    private BedrockTitanBatch(OpenAiEmbeddings.Request request) {
        this.request = request;
    }

    static BedrockTitanBatch select(LlmRegistry.Route target, OpenAiEmbeddings.Request request) {
        return request != null
                        && request.count() > 1
                        && "bedrock".equals(target.adapter())
                        && BedrockLlm.titanModel(target.providerModel())
                ? new BedrockTitanBatch(request)
                : null;
    }

    boolean fits(int attempt) {
        return request.count() <= LlmRetryPolicy.MAX_INFERENCE_ATTEMPTS - attempt + 1;
    }

    boolean supported(NativeLlmProvider provider, String model) {
        if (!fits(1) || !request.textInput()) return false;
        // Validate every text and dimension before the first irreversible provider call.
        for (int i = 0; i < request.count(); i++) if (!provider.supportsRequest(null, item(i), model)) return false;
        return true;
    }

    OpenAiEmbeddings.Request item(int index) {
        var body = request.body().deepCopy();
        body.set("input", request.body().get("input").get(index));
        return new OpenAiEmbeddings.Request(body, 1, request.base64(), request.dimensions());
    }

    @FunctionalInterface
    interface Next {
        GatewayResponse send(int index) throws Exception;
    }

    /** A completed prefix is billable. Never resend it, switch vector spaces, or return partial data. */
    GatewayResponse complete(GatewayResponse first, int limit, Next next) throws Exception {
        var combined = JSON.createObjectNode().put("object", "list");
        combined.set("model", request.body().get("model"));
        var vectors = combined.putArray("data");
        var usage = combined.putObject("usage");
        long tokens = 0;
        GatewayResponse result = first;
        for (int index = 0; index < request.count(); index++) {
            // The native adapter has validated the entire single-item response and settled this attempt.
            var single = OpenAiChatJson.object((index == 0 ? first : next.send(index)).body());
            var value = single.at("/usage/total_tokens");
            if (!OpenAiChatJson.whole(value) || value.longValue() > Long.MAX_VALUE - tokens)
                throw OpenAiApi.Failure.provider();
            tokens += value.longValue();
            vectors.add(((ObjectNode) single.at("/data/0")).put("index", index));
            usage.put("prompt_tokens", tokens).put("total_tokens", tokens);
            result = OpenAiApi.json(200, combined);
            if (result.body().length > limit) throw OpenAiApi.Failure.provider();
        }
        return result;
    }
}
