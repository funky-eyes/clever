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

/** Native Vertex endpoints for Google-publisher Gemini Chat, Anthropic-publisher Claude Chat and verified text embedding models. */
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
    private static final Pattern CLAUDE = Pattern.compile("claude-[a-z0-9]+(?:-[a-z0-9]+)*(?:@(?:[0-9]{8}|default))?");
    private static final Set<String> ANTHROPIC_BETAS = Set.of(
            "compact-2026-01-12",
            "computer-use-2025-01-24",
            "computer-use-2025-11-24",
            "context-1m-2025-08-07",
            "context-management-2025-06-27",
            "dangerous-tool-use-2026-09-03",
            "interleaved-thinking-2025-05-14",
            "per-turn-control-2026-07-01",
            "thinking-binding-controls-2026-08-01",
            "thinking-display-updates-2026-08-18",
            "tool-search-tool-2025-10-19",
            "web-search-2025-03-05",
            "inline-tools-2026-09-15");
    private final VertexOAuth oauth = new VertexOAuth();

    /** A caller may narrow the registered Google publisher scope, never supply a network target. */
    record Publisher(String path) {
        static Publisher parse(String project, String location) {
            if (project == null && location == null) return null;
            String path = "/v1/projects/" + project + "/locations/" + location;
            if (location == null || !BASE_PATH.matcher(path).matches() || path.endsWith("/"))
                throw OpenAiApi.Failure.invalid("model", "Invalid Vertex project or location.");
            return new Publisher(path);
        }

        boolean accepts(LlmRegistry.Route route) {
            return accepts(route.adapter(), route.providerModel(), URI.create(route.baseUrl()));
        }

        boolean accepts(String adapter, String model, URI base) {
            if (!"vertex".equals(adapter) || claudeModel(model)) return false;
            validateBase(base);
            return path.equals(base.getRawPath()) || (path + "/").equals(base.getRawPath());
        }
    }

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
                        || capability == LlmRegistry.Capability.CHAT && claudeModel(model)
                        || capability == LlmRegistry.Capability.EMBEDDINGS && EMBEDDINGS.contains(model));
    }

    static boolean claudeModel(String model) {
        return model != null && model.length() <= 128 && CLAUDE.matcher(model).matches();
    }

    /** Legacy Chat functions (`functions` / `function_call`) are translated for Gemini 2.x models and Claude models only. */
    static boolean supportsLegacyFunctions(String model) {
        return model != null && (GEMINI.matcher(model).matches() || claudeModel(model));
    }

    /**
     * Vertex Claude takes legacy Chat functions only through the native Messages translation, so the original caller body
     * is preflighted before any credentials are requested. Modern tools and every other Chat shape stay rejected.
     */
    private static AnthropicMessages.Request legacyClaude(ObjectNode chat, String model) {
        if (!chat.hasNonNull("functions"))
            throw Failure.invalid("model", "Unsupported Vertex publisher model for this route.");
        var n = chat.get("n");
        if (n != null && (!OpenAiChatJson.whole(n) || n.longValue() != 1))
            throw Failure.invalid("n", "Vertex Claude legacy functions require a single choice.");
        OpenAiTools.validateLegacy(chat);
        for (var function : chat.path("functions"))
            if (function.path("strict").asBoolean(false))
                throw Failure.invalid("functions", "Vertex Claude does not accept strict legacy functions.");
        boolean stream = chat.path("stream").asBoolean(false);
        var request = new AnthropicMessages.Request(
                AnthropicChat.request(chat, model, false), stream, Set.of(), AnthropicRequestOptions.STABLE);
        if (!supportsAnthropic(request, model))
            throw Failure.invalid("model", "The configured Vertex Claude model does not support this request.");
        return request;
    }

    static boolean supportsAnthropic(AnthropicMessages.Request input, String model) {
        return claudeModel(model) && !AnthropicMessages.hasRemoteImage(input);
    }

    ApacheLlmTransport.Request prepareAnthropic(
            AnthropicMessages.Request input,
            boolean count,
            LlmRegistry.Model model,
            URI base,
            String secret,
            ApacheLlmTransport http,
            long deadline,
            RequestAbortSignal abort,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        if (!supportsAnthropic(input, model.providerModel()))
            throw Failure.invalid("model", "The configured Vertex Claude model does not support this request.");
        validateBase(base);
        String upstreamModel = model.providerModel();
        var body = input.body().deepCopy();
        var headers = new java.util.HashMap<String, String>();
        String operation;
        if (count) {
            int version = upstreamModel.indexOf('@');
            body.put("model", version < 0 ? upstreamModel : upstreamModel.substring(0, version));
            operation = "count-tokens:rawPredict";
        } else {
            body.remove("model");
            body.put("anthropic_version", "vertex-2023-10-16");
            operation = upstreamModel + (input.stream() ? ":streamRawPredict" : ":rawPredict");
            var betas = new java.util.TreeSet<String>();
            if (input.options().beta() != null) {
                for (String token : input.options().beta().split(",")) {
                    String beta = token.strip();
                    if ("advanced-tool-use-2025-11-20".equals(beta)) beta = "tool-search-tool-2025-10-19";
                    if (ANTHROPIC_BETAS.contains(beta)) betas.add(beta);
                }
            }
            for (var edit : body.path("context_management").path("edits")) {
                betas.add(
                        OpenAiChatJson.textEquals(edit.path("type"), "compact_20260112")
                                ? "compact-2026-01-12"
                                : "context-management-2025-06-27");
            }
            if (!betas.isEmpty()) headers.put("anthropic-beta", String.join(",", betas));
        }
        String path = base.getRawPath();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        URI target = base.resolve(path + "/publishers/anthropic/models/" + operation);
        String bearer = oauth.authorize(http, model, base, secret, deadline, abort, recheck);
        headers.put("Authorization", "Bearer " + bearer);
        headers.put("Accept", !count && input.stream() ? "text/event-stream" : "application/json");
        return new ApacheLlmTransport.Request(target, headers, JSON.writeValueAsBytes(body));
    }

    @Override
    public boolean supportsRequest(ObjectNode chat, OpenAiEmbeddings.Request embeddings, String model) {
        try {
            if (embeddings == null && claudeModel(model)) legacyClaude(chat, model);
            else payload(chat, embeddings, model, false);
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
        if (claudeModel(model.providerModel()) && embeddings == null) {
            var request = legacyClaude(chat, model.providerModel());
            return prepareAnthropic(request, false, model, base, secret, http, deadline, abort, recheck);
        }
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
        if (!supportsModel(capability, model) || claudeModel(model))
            throw Failure.invalid("model", "Unsupported Vertex publisher model for this route.");
        return embeddings == null
                ? VertexGeminiWire.request(chat, supportsLegacyFunctions(model), structuredToolResults)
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
    public ObjectNode chatResponse(byte[] body, boolean legacy) {
        return VertexGeminiWire.response(body, legacy);
    }

    @Override
    public ObjectNode embeddingsResponse(byte[] body, OpenAiEmbeddings.Request input, String nativeModel) {
        var root = NativeLlmProvider.embeddingEnvelope(body);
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
    public NativeLlmProvider.Stream stream(String nativeModel, int frameLimit, boolean legacy) {
        return new VertexGeminiWire.Events(nativeModel, frameLimit, legacy);
    }

    @Override
    public String streamContentType() {
        return "text/event-stream";
    }
}
