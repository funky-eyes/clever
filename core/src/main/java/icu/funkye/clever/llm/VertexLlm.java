package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Native Vertex endpoints for Google-publisher Gemini Chat and verified text embedding models. */
final class VertexLlm implements NativeLlmProvider {
    static final String ADAPTER = "vertex";
    private static final Pattern BASE_PATH = Pattern.compile(
            "/v1/projects/(?:[a-z][a-z0-9-]{4,29}[a-z0-9]|[0-9]{6,20})/locations/([a-z][a-z0-9-]{0,31})/?");
    private static final Pattern GEMINI =
            Pattern.compile("gemini-(?:2\\.0-flash(?:-lite)?(?:-001)?|2\\.5-(?:pro|flash(?:-lite)?))");
    private static final Set<String> CURRENT_GEMINI =
            Set.of("gemini-3.1-flash-lite", "gemini-3.5-flash", "gemini-3.5-flash-lite", "gemini-3.8-flash");
    private static final Set<String> EMBEDDINGS =
            Set.of("text-embedding-005", "text-multilingual-embedding-002", "gemini-embedding-001");
    private final VertexOAuth oauth = new VertexOAuth();

    static void validateBase(URI base) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null) throw invalidBase();
        var path = BASE_PATH.matcher(base.getRawPath());
        if (!path.matches()) throw invalidBase();
        if ("http".equals(base.getScheme()) && loopback(base) && base.getPort() > 0 && base.getPort() <= 65535) return;
        String location = path.group(1);
        String host = "global".equals(location) ? "aiplatform.googleapis.com" : location + "-aiplatform.googleapis.com";
        if (!"https".equals(base.getScheme())
                || !host.equals(base.getHost())
                || base.getPort() != -1 && base.getPort() != 443) throw invalidBase();
    }

    static boolean loopback(URI uri) {
        return "127.0.0.1".equals(uri.getHost()) || "[::1]".equals(uri.getHost());
    }

    private static IllegalArgumentException invalidBase() {
        return new IllegalArgumentException("Invalid Vertex project and location URL");
    }

    static void validateCredential(String value) {
        VertexOAuth.parse(value);
    }

    static void validateCredential(URI base, String value) {
        validateBase(base);
        VertexOAuth.validateDestination(base, VertexOAuth.parse(value).uri());
    }

    static boolean supportsModel(LlmRegistry.Capability capability, String model) {
        return model != null
                && ((capability == LlmRegistry.Capability.CHAT || capability == LlmRegistry.Capability.RESPONSES_BRIDGE)
                                && (CURRENT_GEMINI.contains(model)
                                        || GEMINI.matcher(model).matches())
                        || capability == LlmRegistry.Capability.EMBEDDINGS && EMBEDDINGS.contains(model));
    }

    @Override
    public boolean supportsRequest(ObjectNode chat, OpenAiEmbeddings.Request embeddings, String model) {
        try {
            payload(chat, embeddings, model, false);
            return true;
        } catch (Failure unsupported) {
            return false;
        }
    }

    @Override
    public ApacheLlmTransport.Request prepare(
            ObjectNode chat,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            String secret,
            ApacheLlmTransport http,
            long deadline,
            RequestAbortSignal abort,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        var body = payload(
                chat, embeddings, model.providerModel(), model.capability() == LlmRegistry.Capability.GEMINI_GENERATE);
        validateBase(base);
        boolean streaming = embeddings == null && chat.path("stream").asBoolean(false);
        String operation =
                embeddings != null ? "predict" : streaming ? "streamGenerateContent?alt=sse" : "generateContent";
        String path = base.getRawPath();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        URI target = base.resolve(path + "/publishers/google/models/" + model.providerModel() + ":" + operation);
        String bearer = oauth.authorize(http, model, base, secret, deadline, abort, recheck);
        return new ApacheLlmTransport.Request(
                target,
                Map.of(
                        "Authorization",
                        "Bearer " + bearer,
                        "Accept",
                        streaming ? streamContentType() : "application/json"),
                JSON.writeValueAsBytes(body));
    }

    private static ObjectNode payload(
            ObjectNode chat, OpenAiEmbeddings.Request embeddings, String model, boolean structuredToolResults) {
        var capability = embeddings == null ? LlmRegistry.Capability.CHAT : LlmRegistry.Capability.EMBEDDINGS;
        if (!supportsModel(capability, model)) throw Failure.invalid("model", "Unsupported Vertex publisher model.");
        return embeddings == null
                ? VertexGeminiWire.request(chat, !CURRENT_GEMINI.contains(model), structuredToolResults)
                : embeddingRequest(embeddings, model);
    }

    private static ObjectNode embeddingRequest(OpenAiEmbeddings.Request input, String model) {
        boolean gemini = "gemini-embedding-001".equals(model);
        if (input.count() > (gemini ? 1 : 5) || input.dimensions() > (gemini ? 3072 : 768))
            throw Failure.invalid("input", "Vertex embedding model input or dimension limit exceeded.");
        var result = JSON.createObjectNode();
        var instances = result.putArray("instances");
        var content = input.body().path("input");
        if (content.isTextual()) {
            instances.addObject().set("content", content);
        } else {
            for (var item : content) {
                if (!item.isTextual()) throw Failure.invalid("input", "Vertex embeddings require text inputs.");
                instances.addObject().set("content", item);
            }
        }
        var settings = result.putObject("parameters").put("autoTruncate", false);
        if (input.dimensions() > 0) settings.put("outputDimensionality", input.dimensions());
        return result;
    }

    @Override
    public ObjectNode chatResponse(byte[] body) {
        return VertexGeminiWire.response(body);
    }

    @Override
    public ObjectNode embeddingsResponse(byte[] body, OpenAiEmbeddings.Request input, String nativeModel) {
        var root = OpenAiChatJson.object(body);
        if (root == null) throw Failure.provider();
        var predictions = root.path("predictions");
        if (!predictions.isArray() || predictions.size() != input.count()) throw Failure.provider();
        var result = JSON.createObjectNode().put("object", "list").put("model", nativeModel);
        var data = result.putArray("data");
        long tokens = 0;
        boolean countComplete = true;
        for (int i = 0; i < predictions.size(); i++) {
            var value = predictions.get(i).path("embeddings");
            var statistics = value.path("statistics");
            if (!statistics.isMissingNode() && !statistics.isObject()) throw Failure.provider();
            if (statistics.has("truncated")
                    && (!statistics.path("truncated").isBoolean()
                            || statistics.path("truncated").booleanValue())) throw Failure.provider();
            var count = statistics.path("token_count");
            if (count.isMissingNode()) countComplete = false;
            else if (!OpenAiChatJson.whole(count) || count.longValue() > 2048) throw Failure.provider();
            else tokens += count.longValue();
            var values = value.path("values");
            if (values.size() > ("gemini-embedding-001".equals(nativeModel) ? 3072 : 768)) throw Failure.provider();
            JsonNode vector = NativeLlmProvider.embeddingVector(values, input);
            data.addObject().put("object", "embedding").put("index", i).set("embedding", vector);
        }
        if (countComplete)
            result.putObject("usage").put("prompt_tokens", tokens).put("total_tokens", tokens);
        return result;
    }

    @Override
    public NativeLlmProvider.Stream stream(String nativeModel, int frameLimit) {
        return new VertexGeminiWire.Events(nativeModel, frameLimit);
    }

    @Override
    public String streamContentType() {
        return "text/event-stream";
    }
}
