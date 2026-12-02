package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmRegistry.Capability.CHAT;
import static icu.funkye.clever.llm.LlmRegistry.Capability.EMBEDDINGS;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VertexLlmTest {
    private static final String CHAT_MODEL = "gemini-3.5-flash";
    private static final String TOOL_MODEL = "gemini-2.5-flash";
    private static final String EMBEDDING_MODEL = "gemini-embedding-001";
    private static final String BASE_PATH = "/v1/projects/fixture-project/locations/us-central1";
    private static final String MODEL_PATH = BASE_PATH + "/publishers/google/models/";
    private static final String EMAIL = "fixture@test.iam.gserviceaccount.com";
    private static final Duration BUDGET = Duration.ofSeconds(4);
    private static KeyPair keyPair;

    @BeforeAll
    static void generateFixtureKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
    }

    @Test
    void pinsGoogleEndpointsAndRejectsUnsupportedModelsAndShapesBeforeOAuth() throws Exception {
        assertThat(VertexLlm.supportsModel(CHAT, CHAT_MODEL)).isTrue();
        assertThat(VertexLlm.supportsModel(CHAT, "gemini-3.8-flash-cyber")).isFalse();
        assertThat(VertexLlm.supportsModel(CHAT, "gemini-3.8-live")).isFalse();
        assertThat(VertexLlm.supportsModel(EMBEDDINGS, CHAT_MODEL)).isFalse();
        assertThat(VertexLlm.supportsModel(EMBEDDINGS, EMBEDDING_MODEL)).isTrue();

        URI regional = URI.create("https://us-central1-aiplatform.googleapis.com" + BASE_PATH);
        URI global = URI.create("https://aiplatform.googleapis.com/v1/projects/fixture-project/locations/global");
        VertexLlm.validateBase(regional);
        VertexLlm.validateBase(global);
        VertexLlm.validateCredential(regional, credential("https://oauth2.googleapis.com/token", "fixture-key"));
        for (String invalid : List.of(
                "https://aiplatform.googleapis.com" + BASE_PATH,
                "https://europe-west1-aiplatform.googleapis.com" + BASE_PATH,
                "https://us-central1-aiplatform.googleapis.com.example" + BASE_PATH,
                "https://us-central1-aiplatform.googleapis.com:8443" + BASE_PATH,
                "https://us-central1-aiplatform.googleapis.com" + BASE_PATH + "/%2e",
                "https://user@us-central1-aiplatform.googleapis.com" + BASE_PATH,
                "https://us-central1-aiplatform.googleapis.com" + BASE_PATH + "?access_token=test")) {
            assertThatThrownBy(() -> VertexLlm.validateBase(URI.create(invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> VertexLlm.validateCredential(credential("https://example.com/token", "fixture-key")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid Vertex service-account credential");
        assertThatThrownBy(() -> VertexLlm.validateCredential(
                        regional, credential("http://127.0.0.1:49152/token", "fixture-key")))
                .isInstanceOf(IllegalArgumentException.class);

        var nativeProvider = new VertexLlm();
        var two = OpenAiEmbeddings.request(bytes("{\"model\":\"alias\",\"input\":[\"one\",\"two\"]}"));
        var ids = OpenAiEmbeddings.request(bytes("{\"model\":\"alias\",\"input\":[1,2]}"));
        assertThat(nativeProvider.supportsRequest(null, two, EMBEDDING_MODEL)).isFalse();
        assertThat(nativeProvider.supportsRequest(null, two, "text-embedding-005"))
                .isTrue();
        assertThat(nativeProvider.supportsRequest(null, ids, "text-embedding-005"))
                .isFalse();
        var tools = json(
                """
                {"model":"alias","messages":[{"role":"user","content":"check"}],
                 "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]}
                """);
        assertThat(nativeProvider.supportsRequest(tools, null, CHAT_MODEL)).isFalse();
        assertThat(nativeProvider.supportsRequest(tools, null, TOOL_MODEL)).isTrue();
        try (var fixture = new Fixture();
                var http = new ApacheLlmTransport(2, BUDGET)) {
            assertThatThrownBy(() -> prepare(
                            nativeProvider,
                            http,
                            tools,
                            null,
                            newModel("provider", CHAT_MODEL, CHAT),
                            fixture.base(),
                            fixture.secret("key"),
                            () -> {}))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThatThrownBy(() -> prepare(
                            nativeProvider,
                            http,
                            prompt(),
                            null,
                            newModel("provider", CHAT_MODEL, CHAT),
                            fixture.base(),
                            credential("http://127.0.0.1:1/token", "fixture-key"),
                            () -> {}))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(fixture.calls).isEmpty();
        }
    }

    @Test
    void exchangesRsaAssertionsAndRefreshesOrIsolatesTokensBeforeSendingRealVertexRequests() throws Exception {
        var adapter = new VertexLlm();
        try (var fixture = new Fixture();
                var http = new ApacheLlmTransport(2, BUDGET)) {
            var model = newModel("provider-a", CHAT_MODEL, CHAT);
            var rechecks = new AtomicInteger();
            var response =
                    invokeChat(adapter, fixture, http, model, fixture.secret("key-one"), rechecks::incrementAndGet);
            assertThat(response.at("/choices/0/message/content").asText()).isEqualTo("你好");
            assertThat(response.at("/usage/completion_tokens").asInt()).isEqualTo(6);
            assertThat(response.at("/usage/completion_tokens_details/reasoning_tokens")
                            .asInt())
                    .isEqualTo(4);
            assertThat(response.at("/usage/prompt_tokens_details/cached_tokens").asInt())
                    .isEqualTo(1);
            invokeChat(adapter, fixture, http, model, fixture.secret("key-one"), rechecks::incrementAndGet);
            invokeChat(adapter, fixture, http, model, fixture.secret("key-one"), rechecks::incrementAndGet);
            invokeChat(adapter, fixture, http, model, fixture.secret("key-rotated"), rechecks::incrementAndGet);
            invokeChat(
                    adapter,
                    fixture,
                    http,
                    newModel("provider-b", CHAT_MODEL, CHAT),
                    fixture.secret("key-one"),
                    rechecks::incrementAndGet);

            var tokens = fixture.calls.stream()
                    .filter(call -> "/token".equals(call.path()))
                    .toList();
            assertThat(tokens).hasSize(4);
            assertThat(rechecks).hasValue(8);
            assertThat(fixture.calls.stream()
                            .filter(call -> !"/token".equals(call.path()))
                            .map(Call::authorization))
                    .containsExactly(
                            "Bearer fixture-token-1",
                            "Bearer fixture-token-2",
                            "Bearer fixture-token-2",
                            "Bearer fixture-token-3",
                            "Bearer fixture-token-4");
            assertAssertion(tokens.getFirst(), fixture, "key-one");
            assertAssertion(tokens.get(2), fixture, "key-rotated");
            var firstChat = fixture.calls.stream()
                    .filter(call -> call.path().endsWith(":generateContent"))
                    .findFirst()
                    .orElseThrow();
            assertThat(firstChat.path()).isEqualTo(MODEL_PATH + CHAT_MODEL + ":generateContent");
            var payload = json(firstChat.body());
            assertThat(payload.at("/systemInstruction/parts/0/text").asText()).isEqualTo("system");
            assertThat(payload.at("/contents/0/parts/0/text").asText()).isEqualTo("hello");
            assertThat(payload.at("/generationConfig/maxOutputTokens").asInt()).isEqualTo(60);
            assertThat(payload.has("model")).isFalse();

            var stale = newModel("revoked-during-exchange", CHAT_MODEL, CHAT);
            int sentBefore = fixture.calls.size();
            var phase = new AtomicInteger();
            assertThatThrownBy(() -> prepare(
                            adapter, http, prompt(), null, stale, fixture.base(), fixture.secret("key-one"), () -> {
                                if (phase.incrementAndGet() > 1) throw new LlmCallerAccess.Denied();
                            }))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
            assertThat(fixture.calls).hasSize(sentBefore + 1);
            assertThat(fixture.calls.stream().skip(sentBefore).map(Call::path)).containsExactly("/token");
            invokeChat(adapter, fixture, http, stale, fixture.secret("key-one"), () -> {});
            assertThat(fixture.calls.stream().skip(sentBefore).map(Call::path))
                    .containsExactly("/token", "/token", MODEL_PATH + CHAT_MODEL + ":generateContent");
        }
    }

    @Test
    void translatesFunctionHistoryAndEmbeddingResponsesWithRealVertexWirePayloads() throws Exception {
        var adapter = new VertexLlm();
        try (var fixture = new Fixture();
                var http = new ApacheLlmTransport(2, BUDGET)) {
            var body = json(
                    """
                    {"model":"alias","messages":[
                      {"role":"developer","content":"Start here."},
                      {"role":"user","content":"lookup"},
                      {"role":"assistant","content":null,"tool_calls":[
                        {"id":"a","type":"function","function":{"name":"lookup","arguments":"{\\"id\\":1}"}},
                        {"id":"b","type":"function","function":{"name":"lookup","arguments":"{\\"id\\":2}"}}]},
                      {"role":"tool","tool_call_id":"b","content":"second"},
                      {"role":"system","content":"Combine the results."},
                      {"role":"tool","tool_call_id":"a","content":"first"},
                      {"role":"user","content":"Answer the question."}],
                     "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}],
                     "tool_choice":{"type":"function","function":{"name":"lookup"}}}
                    """);
            var model = newModel("provider", TOOL_MODEL, CHAT);
            var request = prepare(adapter, http, body, null, model, fixture.base(), fixture.secret("key"), () -> {});
            var response = http.send(request, BUDGET, 16 * 1024, RequestAbortSignal.NONE);
            var translated = adapter.chatResponse(response.body());
            assertThat(translated.at("/choices/0/finish_reason").asText()).isEqualTo("tool_calls");
            assertThat(translated
                            .at("/choices/0/message/tool_calls/0/function/name")
                            .asText())
                    .isEqualTo("lookup");
            assertThat(translated
                            .at("/choices/0/message/tool_calls/0/function/arguments")
                            .asText())
                    .isEqualTo("{\"id\":3}");
            assertThat(translated.at("/choices/0/message/tool_calls/0/id").asText())
                    .startsWith("call_vertex_");
            var sent = json(fixture.lastCall().body());
            assertThat(sent.at("/contents/1/parts/0/functionCall/args/id").asInt())
                    .isEqualTo(1);
            assertThat(sent.at("/contents/2/parts/0/functionResponse/response/output")
                            .asText())
                    .isEqualTo("first");
            assertThat(sent.at("/contents/2/parts/1/functionResponse/response/output")
                            .asText())
                    .isEqualTo("second");
            assertThat(sent.path("systemInstruction").path("parts").size()).isEqualTo(1);
            assertThat(sent.at("/systemInstruction/parts/0/text").asText()).isEqualTo("Start here.");
            assertThat(sent.at("/contents/2/parts").size()).isEqualTo(2);
            assertThat(sent.at("/contents/3/parts/0/text").asText()).contains("application instruction");
            assertThat(sent.at("/contents/3/parts/1/text").asText()).isEqualTo("Combine the results.");
            assertThat(sent.at("/contents/3/parts/2/text").asText()).isEqualTo("Answer the question.");
            assertThat(sent.at("/toolConfig/functionCallingConfig/allowedFunctionNames/0")
                            .asText())
                    .isEqualTo("lookup");

            var input = OpenAiEmbeddings.request(
                    bytes(
                            """
                    {"model":"alias","input":"hello","dimensions":2,"encoding_format":"base64"}
                    """));
            var embedding = newModel("provider", EMBEDDING_MODEL, EMBEDDINGS);
            var embeddingRequest =
                    prepare(adapter, http, null, input, embedding, fixture.base(), fixture.secret("key"), () -> {});
            var vectors = http.send(embeddingRequest, BUDGET, 16 * 1024, RequestAbortSignal.NONE);
            var projected = adapter.embeddingsResponse(vectors.body(), input, EMBEDDING_MODEL);
            assertThat(projected.at("/data/0/embedding").asText()).isEqualTo("AACAPwAAAEA=");
            assertThat(projected.at("/usage/total_tokens").asLong()).isEqualTo(2);
            var outgoing = fixture.lastCall();
            assertThat(outgoing.path()).isEqualTo(MODEL_PATH + EMBEDDING_MODEL + ":predict");
            assertThat(json(outgoing.body()).at("/parameters/autoTruncate").asBoolean())
                    .isFalse();
            assertThat(json(outgoing.body())
                            .at("/parameters/outputDimensionality")
                            .asInt())
                    .isEqualTo(2);
        }
    }

    @Test
    void streamsNativeSseAndChecksTerminalFramesAndUsageBeforeCleanEof() throws Exception {
        var adapter = new VertexLlm();
        try (var fixture = new Fixture();
                var http = new ApacheLlmTransport(2, BUDGET)) {
            var request = prepare(
                    adapter,
                    http,
                    prompt().put("stream", true),
                    null,
                    newModel("provider", CHAT_MODEL, CHAT),
                    fixture.base(),
                    fixture.secret("key"),
                    () -> {});
            var input = new ApacheLlmTransport.Stream();
            long deadline = System.nanoTime() + BUDGET.toNanos();
            try {
                http.open(request, BUDGET, input);
                assertThat(input.headers(deadline).headers().firstValue("content-type"))
                        .contains("text/event-stream");
                var wire = adapter.stream(CHAT_MODEL, 4096);
                var chunks = new ArrayList<ObjectNode>();
                ByteBuffer batch;
                while ((batch = input.readOrEnd(deadline)) != null) {
                    while (batch.hasRemaining()) {
                        byte[] event = wire.next(batch);
                        if (event != null) wire.accept(event, chunks::add);
                    }
                }
                wire.end(chunks::add);
                assertThat(chunks).hasSize(3);
                assertThat(chunks.getFirst().at("/choices/0/delta/content").asText())
                        .isEqualTo("你好");
                assertThat(chunks.get(1).at("/choices/0/finish_reason").asText())
                        .isEqualTo("stop");
                assertThat(chunks.getLast().at("/usage/total_tokens").asInt()).isEqualTo(9);
                var common = new OpenAiStreamChunks("alias", true);
                assertThat(chunks.stream().map(common::project)).doesNotContainNull();
                assertThat(common.counts().total()).isEqualTo(9);
                assertThat(fixture.lastCall().path()).endsWith(":streamGenerateContent?alt=sse");
            } finally {
                input.cancel();
            }
        }
        var malformed = adapter.stream(CHAT_MODEL, 512);
        malformed.accept(bytes("{\"candidates\":[{\"finishReason\":\"STOP\"}]}"), ignored -> {});
        malformed.next(ByteBuffer.wrap(bytes("data: {\"usageMetadata\":")));
        assertThatThrownBy(() -> malformed.end(ignored -> {})).isInstanceOf(OpenAiApi.Failure.class);
        var missing = adapter.stream(CHAT_MODEL, 512);
        missing.accept(
                bytes("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"unfinished\"}]}}]}"), ignored -> {});
        assertThatThrownBy(() -> missing.end(ignored -> {})).isInstanceOf(OpenAiApi.Failure.class);

        byte[] blocked = bytes(
                """
                {"candidates":[{"content":{"parts":[{"text":"withheld"}]},"finishReason":"SAFETY"}]}
                """);
        assertThat(adapter.chatResponse(blocked)
                        .at("/choices/0/message/content")
                        .isNull())
                .isTrue();
        var filtered = adapter.stream(CHAT_MODEL, 512);
        var chunks = new ArrayList<ObjectNode>();
        filtered.accept(blocked, chunks::add);
        assertThat(chunks).isEmpty();
        filtered.end(chunks::add);
        assertThat(chunks.getFirst().at("/choices/0/finish_reason").asText()).isEqualTo("content_filter");
    }

    private static ObjectNode invokeChat(
            VertexLlm adapter,
            Fixture fixture,
            ApacheLlmTransport http,
            LlmRegistry.Model model,
            String secret,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        var request = prepare(adapter, http, prompt(), null, model, fixture.base(), secret, recheck);
        return adapter.chatResponse(
                http.send(request, BUDGET, 16 * 1024, RequestAbortSignal.NONE).body());
    }

    private static ApacheLlmTransport.Request prepare(
            VertexLlm adapter,
            ApacheLlmTransport http,
            ObjectNode body,
            OpenAiEmbeddings.Request embedding,
            LlmRegistry.Model model,
            URI base,
            String secret,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        return adapter.prepare(
                body,
                embedding,
                model,
                base,
                secret,
                http,
                System.nanoTime() + BUDGET.toNanos(),
                RequestAbortSignal.NONE,
                recheck);
    }

    private static void assertAssertion(Call call, Fixture fixture, String kid) throws Exception {
        assertThat(call.authorization()).isNull();
        var pieces = call.body().split("&", 2);
        assertThat(URLDecoder.decode(pieces[0], StandardCharsets.UTF_8))
                .isEqualTo("grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer");
        assertThat(pieces[1]).startsWith("assertion=");
        var data = pieces[1].substring("assertion=".length()).split("\\.");
        assertThat(data).hasSize(3);
        var decoder = Base64.getUrlDecoder();
        var header = OpenAiChatJson.object(decoder.decode(data[0]));
        var claims = OpenAiChatJson.object(decoder.decode(data[1]));
        assertThat(header.path("alg").asText()).isEqualTo("RS256");
        assertThat(header.path("kid").asText()).isEqualTo(kid);
        assertThat(claims.path("iss").asText()).isEqualTo(EMAIL);
        assertThat(claims.path("aud").asText()).isEqualTo(fixture.origin() + "/token");
        assertThat(claims.path("scope").asText()).isEqualTo("https://www.googleapis.com/auth/cloud-platform");
        assertThat(claims.path("exp").asLong() - claims.path("iat").asLong()).isEqualTo(3600);
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(keyPair.getPublic());
        verifier.update(bytes(data[0] + "." + data[1]));
        assertThat(verifier.verify(decoder.decode(data[2]))).isTrue();
    }

    private static LlmRegistry.Model newModel(String provider, String model, LlmRegistry.Capability capability) {
        return new LlmRegistry.Model("model-id", "team-id", "alias", provider, model, true, 0, capability);
    }

    private static ObjectNode prompt() {
        return json(
                """
                {"model":"alias","messages":[{"role":"system","content":"system"},{"role":"user","content":"hello"}],
                 "max_completion_tokens":60}
                """);
    }

    private static String credential(String token, String kid) {
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, bytes("\n"))
                        .encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        return JSON.createObjectNode()
                .put("type", "service_account")
                .put("client_email", EMAIL)
                .put("private_key", pem)
                .put("private_key_id", kid)
                .put("token_uri", token)
                .toString();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static ObjectNode json(String value) {
        var result = OpenAiChatJson.object(bytes(value));
        assertThat(result).isNotNull();
        return result;
    }

    private record Call(String path, String authorization, String body) {}

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger tokens = new AtomicInteger();
        final ConcurrentLinkedQueue<Call> calls = new ConcurrentLinkedQueue<>();

        Fixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        URI base() {
            return URI.create(origin() + BASE_PATH);
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        Call lastCall() {
            return List.copyOf(calls).getLast();
        }

        String secret(String kid) {
            return credential(origin() + "/token", kid);
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String target = exchange.getRequestURI().toString();
                calls.add(new Call(
                        target,
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                if ("/token".equals(target)) {
                    int attempt = tokens.incrementAndGet();
                    var token = JSON.createObjectNode()
                            .put("access_token", "fixture-token-" + attempt)
                            .put("token_type", "Bearer")
                            .put("expires_in", attempt == 1 ? 1 : 90);
                    reply(exchange, "application/json; charset=utf-8", token.toString());
                } else if (target.endsWith(":predict")) {
                    reply(
                            exchange,
                            "application/json",
                            """
                            {"predictions":[{"embeddings":{"statistics":{"truncated":false,"token_count":2},"values":[1,2]}}]}
                            """);
                } else if (target.endsWith(":streamGenerateContent?alt=sse")) {
                    reply(
                            exchange,
                            "text/event-stream",
                            """
                            data: {"candidates":[{"content":{"role":"model","parts":[{"text":"你好"}]}}]}

                            data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"thoughtsTokenCount":4,"totalTokenCount":9}}

                            """);
                } else if (target.contains(TOOL_MODEL)) {
                    reply(
                            exchange,
                            "application/json",
                            """
                            {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"lookup","args":{"id":3}}}]},"finishReason":"STOP"}]}
                            """);
                } else {
                    reply(
                            exchange,
                            "application/json",
                            """
                            {"candidates":[{"content":{"role":"model","parts":[{"text":"private thought","thought":true},{"text":"你好"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"cachedContentTokenCount":1,"candidatesTokenCount":2,"thoughtsTokenCount":4,"totalTokenCount":9}}
                            """);
                }
            }
        }

        private void reply(HttpExchange exchange, String contentType, String content) throws IOException {
            byte[] value = bytes(content);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, value.length);
            exchange.getResponseBody().write(value);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
