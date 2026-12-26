package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

final class BedrockLlm implements NativeLlmProvider {
    static final String COHERE_RERANK = "cohere.rerank-v3-5:0";
    private static final String TITAN_G1 = "amazon.titan-embed-text-v1";
    private static final String TITAN_V2 = "amazon.titan-embed-text-v2:0";
    private static final Set<String> COHERE_V3 = Set.of("cohere.embed-english-v3", "cohere.embed-multilingual-v3");
    private static final String COHERE_V4 = "cohere.embed-v4:0";
    private static final Set<String> COHERE_V4_MODELS =
            Set.of(COHERE_V4, "us." + COHERE_V4, "eu." + COHERE_V4, "global." + COHERE_V4);
    private static final Set<String> CONVERSE_PDF_MODELS = Set.of(
            "amazon.nova-lite-v1:0",
            "amazon.nova-pro-v1:0",
            "amazon.nova-premier-v1:0",
            "amazon.nova-2-lite-v1:0",
            "anthropic.claude-haiku-4-5-20251001-v1:0",
            "anthropic.claude-sonnet-4-20250514-v1:0");
    private static final Set<String> PDF_PROFILE_PREFIXES = Set.of("us", "eu", "apac", "global", "au", "jp", "ca");
    private static final Set<String> CREDENTIAL_FIELDS =
            Set.of("region", "access_key_id", "secret_access_key", "session_token");
    private static final Pattern REGION = Pattern.compile("[a-z]{2}(?:-[a-z0-9]+){1,4}-[1-9][0-9]?");
    private static final Pattern ACCESS_KEY = Pattern.compile("[A-Z0-9]{16,128}");
    private static final Pattern SECRET_KEY = Pattern.compile("[A-Za-z0-9/+=]{40}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9/+_.=-]{1,4096}");
    private static final Pattern MODEL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,254}");
    private static final Pattern MODEL_ARN = Pattern.compile(
            "arn:aws(?:-[a-z]+)*:bedrock:[a-z0-9-]+:[0-9]{12}:(?:application-inference-profile|inference-profile|provisioned-model|custom-model-deployment)/[A-Za-z0-9._:-]+");
    private static final Pattern LOOPBACK_PREFIX = Pattern.compile("(?:/[A-Za-z0-9_-]+)*/?");
    private static final String AWS_PREFIX = "bedrock-runtime.";
    private static final String AWS_SUFFIX = ".amazonaws.com";
    private static final String CHINA_SUFFIX = ".amazonaws.com.cn";
    private static final Pattern CLAUDE_FAMILY =
            Pattern.compile("^anthropic\\.claude-(?:(?:opus|sonnet|haiku)-)?([0-9]{1,2})-([0-9]{1,2})(?:-|:|$)");
    private static final Map<String, String> ANTHROPIC_CONTEXT_BETAS = Map.of(
            "compact_20260112", "compact-2026-01-12",
            "clear_tool_uses_20250919", "context-management-2025-06-27");
    private static final Set<String> ANTHROPIC_BETAS = Set.of(
            "claude-code-20250219",
            "compact-2026-01-12",
            "computer-use-2025-01-24",
            "computer-use-2025-11-24",
            "context-1m-2025-08-07",
            "context-management-2025-06-27",
            "dev-full-thinking-2025-05-14",
            "effort-2025-11-24",
            "fine-grained-tool-streaming-2025-05-14",
            "interleaved-thinking-2025-05-14",
            "mid-conversation-output-config-2026-07-01",
            "mid-conversation-tool-changes-2026-07-01",
            "output-128k-2025-02-19",
            "structured-outputs-2025-11-13",
            "thinking-token-count-2026-05-13",
            "token-efficient-tools-2025-02-19",
            "tool-examples-2025-10-29",
            "tool-search-tool-2025-10-19");
    private final Clock clock;

    private record Credential(String region, String access, String secret, String session) {
        @Override
        public String toString() {
            return "Bedrock credential";
        }
    }

    BedrockLlm() {
        this(Clock.systemUTC());
    }

    BedrockLlm(Clock clock) {
        this.clock = clock;
    }

    static void validateBase(URI base) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null
                || base.getPort() == 0
                || base.getPort() > 65_535) throw new IllegalArgumentException("Invalid Bedrock endpoint");
        if (loopback(base)) {
            if (!("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                    || !LOOPBACK_PREFIX.matcher(base.getRawPath()).matches())
                throw new IllegalArgumentException("Invalid Bedrock fixture endpoint");
            return;
        }
        String host = base.getHost().toLowerCase(Locale.ROOT);
        String region = hostRegion(host);
        if (!"https".equals(base.getScheme())
                || (base.getPort() != -1 && base.getPort() != 443)
                || !(base.getRawPath().isEmpty() || "/".equals(base.getRawPath()))
                || region == null
                || !host.equals(hostFor(region)))
            throw new IllegalArgumentException("Expected an AWS Bedrock Runtime HTTPS endpoint");
    }

    static void validateCredential(String secret) {
        credential(secret);
    }

    static void validateCredential(URI base, String secret) {
        validateBase(base);
        validateRegion(base, credential(secret).region());
    }

    private static void validateRegion(URI base, String region) {
        if (!loopback(base) && !hostFor(region).equalsIgnoreCase(base.getHost()))
            throw new IllegalArgumentException("Bedrock signing region must match the endpoint");
    }

    private static String hostFor(String region) {
        return AWS_PREFIX + region + (region.startsWith("cn-") ? CHINA_SUFFIX : AWS_SUFFIX);
    }

    private static String hostRegion(String host) {
        if (!host.startsWith(AWS_PREFIX)) return null;
        String suffix = host.endsWith(CHINA_SUFFIX) ? CHINA_SUFFIX : AWS_SUFFIX;
        if (!host.endsWith(suffix) || host.length() <= AWS_PREFIX.length() + suffix.length()) return null;
        String region = host.substring(AWS_PREFIX.length(), host.length() - suffix.length());
        return REGION.matcher(region).matches() ? region : null;
    }

    private static boolean loopback(URI base) {
        return "127.0.0.1".equals(base.getHost()) || "[::1]".equals(base.getHost());
    }

    private static Credential credential(String raw) {
        if (raw == null || raw.length() > 8192) throw new IllegalArgumentException("Invalid Bedrock credential");
        var body = OpenAiChatJson.object(raw.getBytes(StandardCharsets.UTF_8));
        if (body == null
                || !CREDENTIAL_FIELDS.containsAll(body.propertyNames())
                || !field(body.path("region"), REGION)
                || !field(body.path("access_key_id"), ACCESS_KEY)
                || !field(body.path("secret_access_key"), SECRET_KEY)
                || body.has("session_token") && !field(body.path("session_token"), TOKEN))
            throw new IllegalArgumentException("Invalid Bedrock credential");
        return new Credential(
                body.path("region").textValue(),
                body.path("access_key_id").textValue(),
                body.path("secret_access_key").textValue(),
                body.has("session_token") ? body.path("session_token").textValue() : null);
    }

    private static boolean field(JsonNode field, Pattern pattern) {
        return field.isTextual() && pattern.matcher(field.textValue()).matches();
    }

    static boolean supportsModel(LlmRegistry.Capability capability, String model) {
        if (model == null || model.isEmpty() || model.length() > 255) return false;
        if (capability == LlmRegistry.Capability.EMBEDDINGS) return embeddingModel(model);
        if (capability == LlmRegistry.Capability.RERANK) return COHERE_RERANK.equals(model);
        return (capability == LlmRegistry.Capability.CHAT
                        || capability == LlmRegistry.Capability.RESPONSES_BRIDGE
                        || capability == LlmRegistry.Capability.RESPONSES_AUTO)
                && !COHERE_RERANK.equals(model)
                && !embeddingModel(model)
                && !model.contains("embed-")
                && (MODEL_ID.matcher(model).matches()
                        || MODEL_ARN.matcher(model).matches());
    }

    static boolean supportsConversePdf(String model) {
        if (!supportsModel(LlmRegistry.Capability.RESPONSES_BRIDGE, model)) return false;
        var base = profileModel(model);
        return base != null && CONVERSE_PDF_MODELS.contains(base);
    }

    static String profileModel(String model) {
        if (model.startsWith("arn:")) {
            int slash = model.lastIndexOf('/');
            if (slash < 0 || !model.substring(0, slash).endsWith(":inference-profile")) return null;
            model = model.substring(slash + 1);
        }
        int dot = model.indexOf('.');
        if (dot > 0 && PDF_PROFILE_PREFIXES.contains(model.substring(0, dot))) model = model.substring(dot + 1);
        return model;
    }

    private static boolean embeddingModel(String model) {
        return titanModel(model) || cohereEmbeddingModel(model);
    }

    static boolean titanModel(String model) {
        return TITAN_G1.equals(model) || TITAN_V2.equals(model);
    }

    static boolean cohereEmbeddingModel(String model) {
        return COHERE_V3.contains(model) || COHERE_V4_MODELS.contains(model);
    }

    @Override
    public boolean supportsRequest(ObjectNode chat, OpenAiEmbeddings.Request embeddings, String model) {
        if (!supportsModel(embeddings == null ? LlmRegistry.Capability.CHAT : LlmRegistry.Capability.EMBEDDINGS, model))
            return false;
        if (embeddings == null && chat == null) return false;
        try {
            if (embeddings != null) embeddingRequest(embeddings, model);
            else BedrockConverse.request(chat, supportsConversePdf(model), model);
            return true;
        } catch (Failure e) {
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
        if (!supportsModel(model.capability(), model.providerModel()))
            throw Failure.invalid("model", "The model is not supported by this Bedrock operation.");
        boolean streaming = embeddings == null && chat.path("stream").asBoolean(false);
        var request = embeddings == null
                ? BedrockConverse.request(chat, supportsConversePdf(model.providerModel()), model.providerModel())
                : embeddingRequest(embeddings, model.providerModel());

        String operation = embeddings != null || LlmStructuredOutput.bufferedClaude(chat, model.providerModel())
                ? "invoke"
                : streaming ? "converse-stream" : "converse";
        return signedRequest(model.providerModel(), base, secret, deadline, abort, request, operation, streaming);
    }

    ApacheLlmTransport.Request prepareRerank(
            OpenAiRerank.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            long deadline,
            RequestAbortSignal abort)
            throws InterruptedIOException, HttpTimeoutException {
        if (!supportsModel(LlmRegistry.Capability.RERANK, model.providerModel()))
            throw Failure.invalid("model", "The model is not supported by Bedrock reranking.");
        var body = input.body().deepCopy();
        body.remove("model");
        body.put("api_version", 2);
        return signedRequest(model.providerModel(), base, secret, deadline, abort, body, "invoke", false);
    }

    static boolean supportsAnthropic(AnthropicMessages.Request input, String model) {
        if (!supportsModel(LlmRegistry.Capability.CHAT, model) || AnthropicMessages.hasRemoteImage(input)) return false;
        if (anthropicId(model) == null) return false;
        for (var edit : input.body().path("context_management").path("edits")) {
            if (!ANTHROPIC_CONTEXT_BETAS.containsKey(edit.path("type").textValue())) return false;
        }
        return true;
    }

    private static String anthropicId(String model) {
        String tail = model.substring(model.lastIndexOf('/') + 1);
        int prefix = tail.indexOf("anthropic.claude-");
        return prefix == 0 || prefix > 0 && tail.charAt(prefix - 1) == '.' ? tail.substring(prefix) : null;
    }

    private static boolean requiresEffortBeta(String anthropicId) {
        var family = CLAUDE_FAMILY.matcher(anthropicId);
        if (!family.find()) return true;
        int major = Integer.parseInt(family.group(1));
        int minor = Integer.parseInt(family.group(2));
        return major < 4 || major == 4 && minor < 6;
    }

    ApacheLlmTransport.Request prepareAnthropic(
            AnthropicMessages.Request input,
            boolean count,
            LlmRegistry.Model model,
            URI base,
            String secret,
            long deadline,
            RequestAbortSignal abort)
            throws InterruptedIOException, HttpTimeoutException {
        if (!supportsAnthropic(input, model.providerModel()))
            throw Failure.invalid("model", "The configured Bedrock Claude model does not support this request.");
        var body = input.body().deepCopy();
        body.remove(java.util.List.of("model", "stream", "cache_control"));
        body.put("anthropic_version", "bedrock-2023-05-31");
        var betas = new java.util.TreeSet<String>();
        if (!count && input.options().beta() != null) {
            for (String token : input.options().beta().split(",")) {
                String beta = token.strip();
                if ("advanced-tool-use-2025-11-20".equals(beta)) beta = "tool-search-tool-2025-10-19";
                if (ANTHROPIC_BETAS.contains(beta)) betas.add(beta);
            }
        }
        String baseModel = anthropicId(model.providerModel());
        for (var edit : body.path("context_management").path("edits")) {
            betas.add(ANTHROPIC_CONTEXT_BETAS.get(edit.path("type").textValue()));
        }
        if (body.path("output_config").has("effort") && requiresEffortBeta(baseModel)) {
            betas.add("effort-2025-11-24");
        }
        if (!betas.isEmpty()) {
            var upstreamBetas = body.putArray("anthropic_beta");
            betas.forEach(upstreamBetas::add);
        }
        if (count) {
            for (var message : body.path("messages")) {
                if (message.path("content").isTextual()) {
                    String text = message.path("content").textValue();
                    ((ObjectNode) message)
                            .putArray("content")
                            .addObject()
                            .put("type", "text")
                            .put("text", text);
                }
            }
            body.put(
                    "max_tokens",
                    Math.max(
                            1024L,
                            1 + body.path("thinking").path("budget_tokens").asLong(0)));
            var countBody = JSON.createObjectNode();
            countBody
                    .putObject("input")
                    .putObject("invokeModel")
                    .put("body", java.util.Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(body)));
            return signedRequest(baseModel, base, secret, deadline, abort, countBody, "count-tokens", false);
        }
        return signedRequest(
                model.providerModel(),
                base,
                secret,
                deadline,
                abort,
                body,
                input.stream() ? "invoke-with-response-stream" : "invoke",
                input.stream());
    }

    ApacheLlmTransport.Request prepareMantleCount(
            AnthropicMessages.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            long deadline,
            RequestAbortSignal abort,
            UpstreamTargetPolicy targets)
            throws InterruptedIOException, HttpTimeoutException {
        validateBase(base);
        var credential = credential(secret);
        validateRegion(base, credential.region());
        if (credential.region().startsWith("cn-") || credential.region().startsWith("us-gov-")) return null;
        String path = "/anthropic/v1/messages/count_tokens";
        String endpoint;
        if (loopback(base)) {
            String prefix = base.getRawPath();
            if (prefix.endsWith("/")) prefix = prefix.substring(0, prefix.length() - 1);
            endpoint = base.getScheme() + "://" + base.getRawAuthority() + prefix + path;
        } else {
            endpoint = "https://bedrock-mantle." + credential.region() + ".api.aws" + path;
        }
        requireActive(deadline, abort);
        URI target = targets.validate(endpoint);
        var body = input.body().deepCopy();
        body.retain("messages", "system", "tools", "thinking", "tool_choice", "output_config");
        body.put("model", anthropicId(model.providerModel()));
        if (body.path("thinking") instanceof ObjectNode thinking) thinking.remove("display");
        byte[] payload = JSON.writeValueAsBytes(body);
        requireActive(deadline, abort);
        var headers = BedrockSigV4.mantleHeaders(
                target,
                payload,
                credential.region(),
                credential.access(),
                credential.secret(),
                credential.session(),
                clock.instant());
        return new ApacheLlmTransport.Request(target, headers, payload);
    }

    private static void requireActive(long deadline, RequestAbortSignal abort)
            throws InterruptedIOException, HttpTimeoutException {
        if (abort.isAborted()) throw new InterruptedIOException("Bedrock request cancelled");
        if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Bedrock request timed out");
    }

    private ApacheLlmTransport.Request signedRequest(
            String model,
            URI base,
            String secret,
            long deadline,
            RequestAbortSignal abort,
            ObjectNode request,
            String operation,
            boolean streaming)
            throws InterruptedIOException, HttpTimeoutException {
        validateBase(base);
        var credential = credential(secret);
        validateRegion(base, credential.region());
        var path = base.getRawPath();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        var target = URI.create(base.getScheme() + "://" + base.getRawAuthority() + path + "/model/"
                + BedrockSigV4.encode(model, false) + "/" + operation);
        byte[] body = JSON.writeValueAsBytes(request);
        requireActive(deadline, abort);
        var headers = BedrockSigV4.headers(
                target,
                body,
                credential.region(),
                credential.access(),
                credential.secret(),
                credential.session(),
                streaming ? BedrockEventStream.CONTENT_TYPE : "application/json",
                clock.instant());
        return new ApacheLlmTransport.Request(target, headers, body);
    }

    @Override
    public ObjectNode chatResponse(byte[] body, boolean legacy) {
        return BedrockConverse.response(body, legacy);
    }

    private static ObjectNode embeddingRequest(OpenAiEmbeddings.Request input, String model) {
        var body = JSON.createObjectNode();
        var source = input.body().path("input");
        if (cohereEmbeddingModel(model)) {
            boolean v4 = COHERE_V4_MODELS.contains(model);
            int dimensions = input.dimensions();
            if (dimensions != 0
                    && !(v4 && (dimensions == 256 || dimensions == 512 || dimensions == 1024 || dimensions == 1536)))
                throw Failure.invalid("dimensions", "Unsupported dimensions for this Cohere embedding model.");
            if (input.count() > 96) throw Failure.invalid("input", "Cohere accepts up to 96 text inputs.");
            int limit = v4 ? 50_000 : 2048;
            var texts = body.putArray("texts");
            if (source.isArray()) {
                for (var item : source) texts.add(embeddingText(item, limit));
            } else texts.add(embeddingText(source, limit));
            body.put("input_type", input.inputType() == null ? "search_document" : input.inputType())
                    .put("truncate", "NONE");
            if (v4) {
                body.putArray("embedding_types").add("float");
                if (dimensions != 0) body.put("output_dimension", dimensions);
            }
            return body;
        }
        if (!titanModel(model)) throw Failure.invalid("model", "Unsupported Bedrock embedding model.");
        boolean v2 = TITAN_V2.equals(model);
        int dimensions = input.dimensions();
        if (dimensions != 0 && !(v2 && (dimensions == 256 || dimensions == 512 || dimensions == 1024)))
            throw Failure.invalid("dimensions", "Unsupported dimensions for this Titan embedding model.");
        if (input.count() != 1) throw Failure.invalid("input", "Titan accepts one text input per request.");
        if (source.isArray() && source.size() == 1) source = source.get(0);
        body.put("inputText", embeddingText(source, 50_000));
        if (dimensions != 0) body.put("dimensions", dimensions);
        return body;
    }

    private static String embeddingText(JsonNode value, int limit) {
        if (!value.isTextual()
                || value.textValue().isBlank()
                || value.textValue().codePointCount(0, value.textValue().length()) > limit)
            throw Failure.invalid("input", "Expected bounded nonblank text for Bedrock embeddings.");
        return value.textValue();
    }

    @Override
    public ObjectNode embeddingsResponse(byte[] bytes, OpenAiEmbeddings.Request input, String model) {
        var result = JSON.createObjectNode().put("object", "list").put("model", model);
        ArrayNode data = result.putArray("data");
        var source = NativeLlmProvider.embeddingEnvelope(bytes);
        boolean cohereV4 = COHERE_V4_MODELS.contains(model);
        int dimensions =
                input.dimensions() != 0 ? input.dimensions() : TITAN_G1.equals(model) || cohereV4 ? 1536 : 1024;
        if (cohereEmbeddingModel(model)) {
            var vectors = source.path("embeddings");
            if (vectors.isObject() && cohereV4) vectors = vectors.path("float");
            if (!vectors.isArray() || vectors.size() != input.count()) throw Failure.provider();
            int index = 0;
            for (var vector : vectors) addEmbedding(data, input, vector, index++, dimensions);
            var counts = OpenAiEmbeddings.cohereCounts(source);
            if (counts != null)
                result.putObject("usage").put("prompt_tokens", counts.input()).put("total_tokens", counts.total());
        } else {
            if (!titanModel(model)) throw Failure.provider();
            addEmbedding(data, input, source.path("embedding"), 0, dimensions);
            var count = source.path("inputTextTokenCount");
            if (!whole(count)) throw Failure.provider();
            result.putObject("usage").put("prompt_tokens", count.longValue()).put("total_tokens", count.longValue());
        }
        return result;
    }

    private static void addEmbedding(
            ArrayNode data, OpenAiEmbeddings.Request input, JsonNode vector, int index, int dimensions) {
        if (!vector.isArray() || vector.size() != dimensions) throw Failure.provider();
        data.addObject()
                .put("object", "embedding")
                .put("index", index)
                .set("embedding", NativeLlmProvider.embeddingVector(vector, input));
    }

    @Override
    public NativeLlmProvider.Stream stream(String nativeModel, int frameLimit, boolean legacy) {
        return new BedrockConverse.Stream(nativeModel, frameLimit, legacy);
    }

    @Override
    public String streamContentType() {
        return BedrockEventStream.CONTENT_TYPE;
    }
}
