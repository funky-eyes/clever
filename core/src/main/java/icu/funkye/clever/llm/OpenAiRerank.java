package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/** Buffered reranking for compatible upstreams accepting text documents and returning scored indices. */
final class OpenAiRerank {
    private static final int MAX_QUERY_LENGTH = 4096;
    private static final int MAX_DOCUMENTS = 256;
    private static final int MAX_DOCUMENT_LENGTH = 32_768;
    private static final Set<String> FIELDS = Set.of("model", "query", "documents", "top_n");

    record Request(ObjectNode body, int documents, int topN) {}

    record Result(ObjectNode body, LlmUsageStore.Counts counts) implements OpenAiChatAdapter.JsonResult {}

    private OpenAiRerank() {}

    static Request request(byte[] bytes) {
        var body = OpenAiChatJson.object(bytes);
        if (body == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        if (!FIELDS.containsAll(body.propertyNames())) throw Failure.invalid(null, "Unsupported rerank request field.");
        if (!text(body.path("model"), 128)) throw Failure.invalid("model", "Expected a model alias.");
        if (!text(body.path("query"), MAX_QUERY_LENGTH))
            throw Failure.invalid("query", "Expected a nonblank string of up to 4096 characters.");
        var documents = body.path("documents");
        if (!documents.isArray() || documents.isEmpty() || documents.size() > MAX_DOCUMENTS)
            throw Failure.invalid("documents", "Expected a list of 1 to 256 documents.");
        for (var document : documents)
            if (!text(document, MAX_DOCUMENT_LENGTH))
                throw Failure.invalid("documents", "Expected nonblank text documents of up to 32768 characters.");
        var limit = body.path("top_n");
        if (body.has("top_n")
                && (!OpenAiChatJson.whole(limit) || limit.longValue() == 0 || limit.longValue() > documents.size()))
            throw Failure.invalid("top_n", "Expected an integer from 1 through the document count.");
        int topN = body.has("top_n") ? limit.intValue() : documents.size();
        body.put("top_n", topN);
        return new Request(body, documents.size(), topN);
    }

    static Result response(byte[] bytes, String alias, Request request) {
        var upstream = OpenAiChatJson.object(bytes);
        if (upstream == null) throw Failure.provider();
        var results = upstream.path("results");
        if (!results.isArray() || results.size() != request.topN()) throw Failure.provider();
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", alias);
        var output = body.putArray("results");
        var seen = new boolean[request.documents()];
        double previous = Double.POSITIVE_INFINITY;
        try {
            for (var item : results) {
                var index = item.path("index");
                var score = item.path("relevance_score");
                if (!OpenAiChatJson.whole(index) || index.longValue() >= seen.length || !score.isNumber())
                    throw Failure.provider();
                int position = index.intValue();
                double number = score.doubleValue();
                if (seen[position] || !Double.isFinite(number) || number > previous) throw Failure.provider();
                seen[position] = true;
                previous = number;
                output.addObject().put("index", position).set("relevance_score", score);
            }
        } catch (JsonNodeException e) {
            throw Failure.provider();
        }
        var counts = counts(upstream);
        if (counts != null)
            body.putObject("usage").put("prompt_tokens", counts.input()).put("total_tokens", counts.total());
        return new Result(body, counts);
    }

    private static LlmUsageStore.Counts counts(JsonNode response) {
        var usage = response.path("usage");
        var prompt = usage.path("prompt_tokens");
        var input = usage.path("input_tokens");
        var total = usage.path("total_tokens");
        var generated = usage.path("completion_tokens");
        var count = total;
        if (count.isMissingNode()) count = prompt;
        if (count.isMissingNode()) count = input;
        if (count.isMissingNode() && generated.isMissingNode())
            count = response.path("meta").path("billed_units").path("input_tokens");
        if (!OpenAiChatJson.whole(count)
                || !sameCountOrMissing(prompt, count.longValue())
                || !sameCountOrMissing(input, count.longValue())
                || (!generated.isMissingNode() && (!OpenAiChatJson.whole(generated) || generated.longValue() != 0)))
            return null;
        return new LlmUsageStore.Counts(count.longValue(), 0, null, count.longValue());
    }

    private static boolean sameCountOrMissing(JsonNode value, long expected) {
        return value.isMissingNode() || OpenAiChatJson.whole(value) && value.longValue() == expected;
    }

    private static boolean text(JsonNode value, int limit) {
        return value.isTextual()
                && value.textValue().length() <= limit
                && !value.textValue().isBlank();
    }
}
