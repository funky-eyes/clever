package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.sameCountOrMissing;

/** Buffered text reranking over OpenAI-compatible, Cohere and Jina HTTP APIs. */
final class OpenAiRerank {
    static final String COHERE = "cohere";
    static final String JINA = "jina";
    private static final int MAX_QUERY_LENGTH = 4096;
    private static final int MAX_DOCUMENTS = 256;
    private static final int MAX_DOCUMENT_LENGTH = 32_768;
    private static final Set<String> FIELDS = Set.of(
            "model",
            "query",
            "documents",
            "top_n",
            "max_tokens_per_doc",
            "return_documents",
            "priority",
            "relevant_spans");
    private static final Set<String> SPAN_OPTIONS = Set.of("mode", "threshold", "max_spans");
    private static final List<String> COHERE_SUFFIXES = List.of("/v2/rerank", "/compatibility/v1", "/v1", "/v2");
    private static final List<String> JINA_SUFFIXES = List.of("/v1/rerank", "/v1");

    record Request(ObjectNode body, int documents, int topN, String nativeOption) {
        boolean supportedBy(String adapter) {
            return switch (nativeOption) {
                case "max_tokens_per_doc" ->
                    COHERE.equals(adapter) || AzureCohere.ADAPTER.equals(adapter) || "bedrock".equals(adapter);
                case "priority", "relevant_spans" -> COHERE.equals(adapter) || AzureCohere.ADAPTER.equals(adapter);
                case "return_documents", "documents" -> JINA.equals(adapter);
                case null, default -> true;
            };
        }
    }

    static ObjectNode guardrailInput(Request input) {
        var view = OpenAiChatJson.JSON.createObjectNode();
        var messages = view.putArray("messages");
        messages.addObject().set("content", input.body().get("query"));
        for (var document : input.body().path("documents")) {
            messages.addObject().set("content", document.isObject() ? document.get("text") : document);
        }
        return view;
    }

    static void applyGuardrailInput(Request input, ObjectNode view) {
        var messages = view.path("messages");
        var query = messages.get(0).get("content");
        if (!text(query, MAX_QUERY_LENGTH)) throw Failure.tooLarge();
        input.body().set("query", query);
        var documents = (ArrayNode) input.body().get("documents");
        for (int i = 0; i < documents.size(); i++) {
            var content = messages.get(i + 1).get("content");
            if (!text(content, MAX_DOCUMENT_LENGTH)) throw Failure.tooLarge();
            if (documents.get(i) instanceof ObjectNode document) document.set("text", content);
            else documents.set(i, content);
        }
    }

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
        boolean structuredDocuments = false;
        for (var document : documents) {
            boolean textObject = document.isObject() && document.size() == 1;
            if (!text(textObject ? document.path("text") : document, MAX_DOCUMENT_LENGTH))
                throw Failure.invalid(
                        "documents",
                        "Expected nonblank strings or single-field text objects of up to 32768 characters.");
            structuredDocuments |= textObject;
        }
        var limit = body.path("top_n");
        if (body.has("top_n")
                && (!OpenAiChatJson.whole(limit) || limit.longValue() == 0 || limit.longValue() > documents.size()))
            throw Failure.invalid("top_n", "Expected an integer from 1 through the document count.");
        int topN = body.has("top_n") ? limit.intValue() : documents.size();
        body.put("top_n", topN);
        var maxTokens = body.get("max_tokens_per_doc");
        if (maxTokens != null
                && (!maxTokens.isIntegralNumber() || !maxTokens.canConvertToInt() || maxTokens.intValue() <= 0))
            throw Failure.invalid("max_tokens_per_doc", "Expected a positive integer.");
        var returnDocuments = body.get("return_documents");
        if (returnDocuments != null && !returnDocuments.isBoolean())
            throw Failure.invalid("return_documents", "Expected a boolean.");
        var priority = body.get("priority");
        if (priority != null && (!OpenAiChatJson.whole(priority) || priority.longValue() > 999))
            throw Failure.invalid("priority", "Expected an integer from 0 through 999.");
        var spans = body.get("relevant_spans");
        if (spans != null) validateSpanOptions(spans);
        String cohereOption = maxTokens != null ? "max_tokens_per_doc" : priority != null ? "priority" : null;
        if (spans != null) cohereOption = "relevant_spans";
        if (cohereOption != null && returnDocuments != null)
            throw Failure.invalid("return_documents", "Cohere and Jina rerank options cannot be combined.");
        if (cohereOption != null && structuredDocuments)
            throw Failure.invalid("documents", "Cohere reranking requires string documents.");
        String nativeOption = cohereOption;
        if (structuredDocuments) nativeOption = "documents";
        else if (returnDocuments != null) nativeOption = "return_documents";
        return new Request(body, documents.size(), topN, nativeOption);
    }

    private static void validateSpanOptions(JsonNode spans) {
        var mode = spans.path("mode");
        var threshold = spans.path("threshold");
        var maximum = spans.path("max_spans");
        if (!spans.isObject()
                || !SPAN_OPTIONS.containsAll(spans.propertyNames())
                || !(OpenAiChatJson.textEquals(mode, "enabled") || OpenAiChatJson.textEquals(mode, "disabled"))
                || (!threshold.isMissingNode() && !normalizedScore(threshold))
                || (!maximum.isMissingNode()
                        && (!maximum.isIntegralNumber() || !maximum.canConvertToInt() || maximum.intValue() < 1)))
            throw Failure.invalid(
                    "relevant_spans", "Expected a valid span mode, threshold from 0 through 1, and positive maximum.");
    }

    static URI endpoint(URI base, String adapter) {
        if (!COHERE.equals(adapter) && !JINA.equals(adapter)) return OpenAiChatAdapter.endpoint(base, "rerank");
        if (base.getRawQuery() != null || base.getRawFragment() != null || base.getRawUserInfo() != null)
            throw Failure.provider();
        boolean cohere = COHERE.equals(adapter);
        String root = base.toASCIIString().replaceFirst("/+$", "");
        String path = base.getRawPath().replaceFirst("/+$", "");
        for (String suffix : cohere ? COHERE_SUFFIXES : JINA_SUFFIXES) {
            if (path.endsWith(suffix)) {
                root = root.substring(0, root.length() - suffix.length());
                break;
            }
        }
        return OpenAiChatAdapter.endpoint(URI.create(root), cohere ? "v2/rerank" : "v1/rerank");
    }

    static Result response(byte[] bytes, String alias, Request request) {
        var upstream = OpenAiChatJson.object(bytes);
        // A document that also carries a top-level error member is not a successful rerank result.
        if (upstream == null || upstream.has("error")) throw Failure.provider();
        var results = upstream.path("results");
        if (!results.isArray() || results.size() != request.topN()) throw Failure.provider();
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", alias);
        var output = body.putArray("results");
        var seen = new boolean[request.documents()];
        boolean returnDocuments = request.body().path("return_documents").asBoolean(false);
        var documents = request.body().path("documents");
        var spanOptions = request.body().path("relevant_spans");
        boolean spansEnabled = OpenAiChatJson.textEquals(spanOptions.path("mode"), "enabled");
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
                var result = output.addObject().put("index", position);
                result.set("relevance_score", score);
                var document = documents.get(position);
                if (returnDocuments)
                    result.putObject("document").set("text", document.isTextual() ? document : document.get("text"));
                if (spansEnabled && item.hasNonNull("relevant_spans"))
                    appendSpans(result, item.path("relevant_spans"), document.textValue(), spanOptions);
            }
        } catch (JsonNodeException e) {
            throw Failure.provider();
        }
        var counts = counts(upstream);
        if (counts != null)
            body.putObject("usage").put("prompt_tokens", counts.input()).put("total_tokens", counts.total());
        return new Result(body, counts);
    }

    private static void appendSpans(ObjectNode result, JsonNode spans, String document, JsonNode options) {
        int max = options.path("max_spans").asInt(Integer.MAX_VALUE);
        if (!spans.isArray() || spans.size() > max) throw Failure.provider();
        int length = document.codePointCount(0, document.length());
        var projected = result.putArray("relevant_spans");
        for (var span : spans) {
            var start = span.path("start");
            var end = span.path("end");
            var score = span.path("score");
            if (!OpenAiChatJson.whole(start)
                    || !OpenAiChatJson.whole(end)
                    || start.longValue() >= end.longValue()
                    || end.longValue() > length
                    || !normalizedScore(score)) throw Failure.provider();
            projected
                    .addObject()
                    .put("start", start.intValue())
                    .put("end", end.intValue())
                    .set("score", score);
        }
    }

    private static boolean normalizedScore(JsonNode value) {
        if (!value.isNumber()) return false;
        double score = value.doubleValue();
        return Double.isFinite(score) && score >= 0 && score <= 1;
    }

    static LlmUsageStore.Counts counts(JsonNode response) {
        var usage = response.path("usage");
        var prompt = usage.path("prompt_tokens");
        var input = usage.path("input_tokens");
        var total = usage.path("total_tokens");
        var generated = usage.path("completion_tokens");
        var output = usage.path("output_tokens");
        var count = total;
        if (count.isMissingNode()) count = prompt;
        if (count.isMissingNode()) count = input;
        if (count.isMissingNode() && generated.isMissingNode())
            count = response.path("meta").path("billed_units").path("input_tokens");
        if (!OpenAiChatJson.whole(count)
                || !sameCountOrMissing(prompt, count.longValue())
                || !sameCountOrMissing(input, count.longValue())
                || !sameCountOrMissing(generated, 0)
                || !sameCountOrMissing(output, 0)) return null;
        return new LlmUsageStore.Counts(count.longValue(), 0, null, count.longValue());
    }

    private static boolean text(JsonNode value, int limit) {
        return value.isTextual()
                && value.textValue().length() <= limit
                && !value.textValue().isBlank()
                && OpenAiChatJson.wellFormedUnicode(value.textValue());
    }
}
