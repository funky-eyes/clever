package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

final class BedrockLlm implements NativeLlmProvider {
    private static final String TITAN_G1 = "amazon.titan-embed-text-v1";
    private static final String TITAN_V2 = "amazon.titan-embed-text-v2:0";
    private static final Set<String> COHERE_V3 = Set.of("cohere.embed-english-v3", "cohere.embed-multilingual-v3");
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
        return capability == LlmRegistry.Capability.CHAT
                && !embeddingModel(model)
                && !model.contains("embed-")
                && (MODEL_ID.matcher(model).matches()
                        || MODEL_ARN.matcher(model).matches());
    }

    private static boolean embeddingModel(String model) {
        return TITAN_G1.equals(model) || TITAN_V2.equals(model) || COHERE_V3.contains(model);
    }

    @Override
    public boolean supportsRequest(ObjectNode chat, OpenAiEmbeddings.Request embeddings, String model) {
        if (!supportsModel(embeddings == null ? LlmRegistry.Capability.CHAT : LlmRegistry.Capability.EMBEDDINGS, model))
            return false;
        if (embeddings == null && chat == null) return false;
        try {
            if (embeddings != null) embeddingRequest(embeddings, model);
            else BedrockConverse.request(chat);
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
                ? BedrockConverse.request(chat)
                : embeddingRequest(embeddings, model.providerModel());

        validateBase(base);
        var credential = credential(secret);
        validateRegion(base, credential.region());
        var path = base.getRawPath();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        String operation = embeddings != null ? "invoke" : streaming ? "converse-stream" : "converse";
        var target = URI.create(base.getScheme() + "://" + base.getRawAuthority() + path + "/model/"
                + BedrockSigV4.encode(model.providerModel(), false) + "/" + operation);
        byte[] body = JSON.writeValueAsBytes(request);
        if (abort.isAborted()) throw new InterruptedIOException("Bedrock request cancelled");
        if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Bedrock request timed out");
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
    public ObjectNode chatResponse(byte[] body) {
        return BedrockConverse.response(body);
    }

    private static ObjectNode embeddingRequest(OpenAiEmbeddings.Request input, String model) {
        var body = JSON.createObjectNode();
        var source = input.body().path("input");
        if (COHERE_V3.contains(model)) {
            if (input.dimensions() != 0 || input.count() > 96)
                throw Failure.invalid("input", "Cohere Embed v3 accepts up to 96 text inputs and fixed dimensions.");
            var texts = body.putArray("texts");
            if (source.isArray()) {
                for (var item : source) texts.add(embeddingText(item, 2048));
            } else texts.add(embeddingText(source, 2048));
            return body.put("input_type", "search_document").put("truncate", "NONE");
        }
        if (!TITAN_G1.equals(model) && !TITAN_V2.equals(model))
            throw Failure.invalid("model", "Unsupported Bedrock embedding model.");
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
        var source = OpenAiChatJson.object(bytes);
        if (source == null) throw Failure.provider();
        int dimensions = input.dimensions() != 0 ? input.dimensions() : TITAN_G1.equals(model) ? 1536 : 1024;
        if (COHERE_V3.contains(model)) {
            var vectors = source.path("embeddings");
            if (!vectors.isArray() || vectors.size() != input.count()) throw Failure.provider();
            int index = 0;
            for (var vector : vectors) addEmbedding(data, input, vector, index++, dimensions);
        } else {
            if (!TITAN_G1.equals(model) && !TITAN_V2.equals(model)) throw Failure.provider();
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
    public NativeLlmProvider.Stream stream(String nativeModel, int frameLimit) {
        return new BedrockConverse.Stream(nativeModel, frameLimit);
    }

    @Override
    public String streamContentType() {
        return BedrockEventStream.CONTENT_TYPE;
    }
}
