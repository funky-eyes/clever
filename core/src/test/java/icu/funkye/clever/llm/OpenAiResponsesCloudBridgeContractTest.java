package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.zip.CRC32;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class OpenAiResponsesCloudBridgeContractTest {
    private static final String BEDROCK_MODEL = "anthropic.claude-3-haiku-20240307-v1:0";
    private static final String VERTEX_MODEL = "gemini-2.5-flash";
    private static final String VERTEX_PATH = "/v1/projects/fixture-project/locations/us-central1";
    private static final String ANSWER = "The cloud reply.";
    private static final String INPUT =
            """
            {"model":"%s","stream":%b,"store":false,"max_output_tokens":32,"input":"A question.",
             "tools":[{"type":"function","name":"lookup","parameters":{"type":"object"}}]}
            """;
    private static final String BEDROCK_SECRET =
            """
            {"region":"us-east-1","access_key_id":"AKIAIOSFODNN7EXAMPLE",
             "secret_access_key":"wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY","session_token":"test-session"}
            """;
    private static final String AZURE_REPLY =
            """
            {"object":"chat.completion","id":"upstream","created":1,"model":"private",
             "choices":[{"index":0,"message":{"role":"assistant","content":"The cloud reply."},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
            """;
    private static final String NATIVE_REPLY =
            """
            {"id":"resp_native","object":"response","created_at":1,"model":"native-deployment","status":"completed",
             "output":[{"type":"message","id":"msg_native","status":"completed","role":"assistant",
             "content":[{"type":"output_text","text":"The cloud reply."}]}],
             "usage":{"input_tokens":3,"output_tokens":2,"total_tokens":5}}
            """;
    private static final String AZURE_STREAM =
            """
            data: {"choices":[],"prompt_filter_results":[]}

            data: {"object":"chat.completion.chunk","id":"upstream","created":1,"model":"private","choices":[{"index":0,"delta":{"role":"assistant","content":"The cloud reply."},"finish_reason":null}]}

            data: {"object":"chat.completion.chunk","id":"upstream","created":1,"model":"private","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"object":"chat.completion.chunk","id":"upstream","created":1,"model":"private","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}

            data: [DONE]

            """;
    private static final String VERTEX_REPLY =
            """
            {"candidates":[{"content":{"role":"model","parts":[{"text":"The cloud reply."}]},"finishReason":"STOP"}],
             "usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}
            """;
    private static final String VERTEX_STREAM =
            """
            data: {"candidates":[{"content":{"role":"model","parts":[{"text":"The cloud reply."}]}}]}

            data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}

            """;
    private static final String BEDROCK_REPLY =
            """
            {"output":{"message":{"role":"assistant","content":[{"text":"The cloud reply."}]}},
             "stopReason":"end_turn","usage":{"inputTokens":3,"outputTokens":2,"totalTokens":5}}
            """;

    @Test
    void bridgesCloudJsonAndNativeStreamsThroughAuthorizedResponsesAliases() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        try (var fixture = new Fixture();
                var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, timeout);
                var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("cloud-responses-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("cloud-responses", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var azure = model(registry, team, "azure", "azure-openai", fixture.origin, "deployment", "fixture-key");
            var bedrock = model(
                    registry, team, "bedrock", "bedrock", fixture.origin + "/bedrock", BEDROCK_MODEL, BEDROCK_SECRET);
            var vertex = model(
                    registry,
                    team,
                    "vertex",
                    "vertex",
                    fixture.origin + VERTEX_PATH,
                    VERTEX_MODEL,
                    fixture.vertexSecret());
            var vertexText = saveModel(registry, team, "vertex-text", vertex.providerId(), "gemini-3.5-flash");
            var nativeProvider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "native", fixture.origin + "/native", "openai", true, true, 0);
            registry.createProvider(nativeProvider, "native-key");
            var mixed = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "mixed",
                    nativeProvider.id(),
                    "native-deployment",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_AUTO);
            registry.createModel(mixed);
            registry.replaceFallbacks(
                    team, mixed.id(), 0, List.of(new LlmRegistry.Target(azure.providerId(), "deployment")));
            var bedrockChat = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "native-chat",
                    bedrock.providerId(),
                    BEDROCK_MODEL,
                    true,
                    0,
                    LlmRegistry.Capability.CHAT);
            registry.createModel(bedrockChat);
            var jwt = new LocalJwtService(Optional.of("cloud-responses-test-signing-key-longer-than-32"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "cloud-responses",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(
                    token,
                    Set.of(azure.id(), bedrock.id(), vertex.id(), vertexText.id(), bedrockChat.id(), mixed.id()));
            var router = new Router();
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, 65536).register(router);
            String bearer = jwt.issueApiToken(token);
            String route = "/v1/responses";
            try (var gateway = new NettyHttp1TestServer(router)) {
                assertThat(gateway.post(route, bearer, INPUT.formatted("vertex-text", false))
                                .statusCode())
                        .isEqualTo(400);
                var image = gateway.post(
                        route,
                        bearer,
                        """
                        {"model":"azure","input":[{"role":"user","content":[
                          {"type":"input_image","image_url":"https://example.invalid/image.png"}]}]}
                        """);
                assertThat(image.statusCode()).isEqualTo(400);
                assertThat(fixture.calls).isEmpty();

                for (var model : List.of(azure, bedrock, vertex)) {
                    var json = gateway.post(route, bearer, INPUT.formatted(model.name(), false));
                    assertThat(json.statusCode()).as(json.body()).isEqualTo(200);
                    assertReply(JSON.readTree(json.body()), model.name());
                    assertRequest(fixture.calls.remove(), model.name(), false);
                    var stream = gateway.post(route, bearer, INPUT.formatted(model.name(), true));
                    assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
                    assertThat(stream.body())
                            .contains("event: response.output_text.delta", ANSWER)
                            .doesNotContain("event: error", "[DONE]");
                    var terminal = stream.body()
                            .lines()
                            .filter(line -> line.startsWith("data: "))
                            .toList()
                            .getLast();
                    var event = JSON.readTree(terminal.substring(6));
                    assertThat(event.path("type").textValue()).isEqualTo("response.completed");
                    assertReply(event.path("response"), model.name());
                    assertRequest(fixture.calls.remove(), model.name(), true);
                }
                verifyMixedResponses(gateway, bearer, route, fixture);
                verifyInlineImages(gateway, bearer, route, fixture);

                var rawChat = gateway.post(
                        "/v1/chat/completions",
                        bearer,
                        """
                        {"model":"native-chat","stream":true,"stream_options":{"include_usage":true},
                         "messages":[{"role":"user","content":"Question"}]}
                        """);
                assertThat(rawChat.statusCode()).as(rawChat.body()).isEqualTo(200);
                assertThat(rawChat.body())
                        .contains(ANSWER, "[DONE]", "\"total_tokens\":5")
                        .doesNotContain("response.completed");
                assertThat(fixture.calls.remove().path()).endsWith("/converse-stream");
                assertThat(fixture.calls).isEmpty();
            }
        }
    }

    private static void verifyMixedResponses(NettyHttp1TestServer gateway, String bearer, String route, Fixture fixture)
            throws Exception {
        var nativeOnly = gateway.post(route, bearer, INPUT.formatted("mixed", false));
        assertThat(nativeOnly.statusCode()).as(nativeOnly.body()).isEqualTo(200);
        assertReply(JSON.readTree(nativeOnly.body()), "mixed");
        var first = fixture.calls.remove();
        assertThat(first.path()).isEqualTo("/native/responses");
        assertThat(first.authorization()).isEqualTo("Bearer native-key");
        assertThat(first.body().path("model").textValue()).isEqualTo("native-deployment");
        assertThat(fixture.calls).isEmpty();

        for (boolean streaming : List.of(false, true)) {
            var fallback = gateway.post(
                    route, bearer, INPUT.formatted("mixed", streaming).replace("A question.", "Rate limit primary."));
            assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
            if (streaming) assertThat(fallback.body()).contains("event: response.completed", ANSWER);
            else assertReply(JSON.readTree(fallback.body()), "mixed");
            assertThat(fixture.calls.remove().path()).isEqualTo("/native/responses");
            assertThat(fixture.calls.remove().path())
                    .isEqualTo("/openai/deployments/deployment/chat/completions?api-version=2024-10-21");
        }

        var reasoning = gateway.post(
                route,
                bearer,
                """
                {"model":"mixed","input":"Rate limit primary.","reasoning":{"effort":"high"}}
                """);
        assertThat(reasoning.statusCode()).isEqualTo(429);
        assertThat(fixture.calls.remove().body().at("/reasoning/effort").textValue())
                .isEqualTo("high");
        assertThat(fixture.calls).isEmpty();

        var lite = gateway.post(
                route,
                bearer,
                """
                {"model":"mixed","input":[{"type":"additional_tools","tools":[
                   {"type":"function","name":"lookup","parameters":{"type":"object"}}]},
                   {"type":"message","role":"user","content":"A question."}]}
                """);
        assertThat(lite.statusCode()).as(lite.body()).isEqualTo(200);
        assertReply(JSON.readTree(lite.body()), "mixed");
        var chat = fixture.calls.remove();
        assertThat(chat.path()).isEqualTo("/native/chat/completions");
        assertThat(chat.body().at("/tools/0/function/name").textValue()).isEqualTo("lookup");
        assertThat(fixture.calls).isEmpty();
    }

    private static void verifyInlineImages(NettyHttp1TestServer gateway, String bearer, String route, Fixture fixture)
            throws Exception {
        var data = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLttAAAAABJRU5ErkJggg==";
        var image = "data:image/png;base64," + data;
        var request =
                """
                {"model":"%s","input":[{"role":"user","content":[
                  {"type":"input_text","text":"Describe this."},
                  {"type":"input_image","image_url":"%s","detail":"low"}]}]}
                """;
        var nativeResult = gateway.post(route, bearer, request.formatted("mixed", image));
        assertThat(nativeResult.statusCode()).as(nativeResult.body()).isEqualTo(200);
        var nativeCall = fixture.calls.remove();
        assertThat(nativeCall.path()).isEqualTo("/native/responses");
        assertThat(nativeCall.body().at("/input/0/content/1/image_url").textValue())
                .isEqualTo(image);

        var azure = gateway.post(route, bearer, request.formatted("azure", image));
        assertThat(azure.statusCode()).as(azure.body()).isEqualTo(200);
        var upstream = fixture.calls.remove();
        assertThat(upstream.path()).startsWith("/openai/deployments/");
        assertThat(upstream.body().at("/messages/0/content/1/image_url/url").textValue())
                .isEqualTo(image);
        assertThat(upstream.body().at("/messages/0/content/1/image_url/detail").textValue())
                .isEqualTo("low");

        var bedrock = gateway.post(route, bearer, request.formatted("bedrock", image));
        assertThat(bedrock.statusCode()).as(bedrock.body()).isEqualTo(200);
        assertThat(fixture.calls
                        .remove()
                        .body()
                        .at("/messages/0/content/1/image/source/bytes")
                        .textValue())
                .isEqualTo(data);

        for (String invalid : List.of("data:image/png;base64,!!==", "https://localhost/private.png")) {
            assertThat(gateway.post(route, bearer, request.formatted("azure", invalid))
                            .statusCode())
                    .isEqualTo(400);
        }
        assertThat(gateway.post(route, bearer, request.formatted("vertex-text", image))
                        .statusCode())
                .isEqualTo(400);
        assertThat(fixture.calls).isEmpty();
    }

    private static void assertReply(JsonNode body, String alias) {
        assertThat(body.path("object").textValue()).isEqualTo("response");
        assertThat(body.path("model").textValue()).isEqualTo(alias);
        assertThat(body.path("status").textValue()).isEqualTo("completed");
        assertThat(body.at("/output/0/content/0/text").textValue()).isEqualTo(ANSWER);
        assertThat(body.at("/usage/total_tokens").intValue()).isEqualTo(5);
    }

    private static void assertRequest(Call call, String provider, boolean streaming) {
        switch (provider) {
            case "azure" -> {
                assertThat(call.path())
                        .isEqualTo("/openai/deployments/deployment/chat/completions?api-version=2024-10-21");
                assertThat(call.key()).isEqualTo("fixture-key");
                assertThat(call.body().path("model").textValue()).isEqualTo("deployment");
                assertThat(call.body().at("/tools/0/function/name").textValue()).isEqualTo("lookup");
            }
            case "bedrock" -> {
                assertThat(call.path()).endsWith(streaming ? "/converse-stream" : "/converse");
                assertThat(call.authorization()).startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/");
                assertThat(call.body().at("/inferenceConfig/maxTokens").intValue())
                        .isEqualTo(32);
                assertThat(call.body().at("/toolConfig/tools/0/toolSpec/name").textValue())
                        .isEqualTo("lookup");
            }
            case "vertex" -> {
                assertThat(call.path()).endsWith(streaming ? ":streamGenerateContent?alt=sse" : ":generateContent");
                assertThat(call.authorization()).isEqualTo("Bearer fixture-token");
                assertThat(call.body().at("/generationConfig/maxOutputTokens").intValue())
                        .isEqualTo(32);
                assertThat(call.body()
                                .at("/tools/0/functionDeclarations/0/name")
                                .textValue())
                        .isEqualTo("lookup");
            }
            default -> throw new AssertionError(provider);
        }
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry,
            String team,
            String name,
            String adapter,
            String base,
            String model,
            String secret)
            throws Exception {
        var provider = new LlmRegistry.Provider(UUID.randomUUID().toString(), team, name, base, adapter, true, true, 0);
        registry.createProvider(provider, secret);
        return saveModel(registry, team, name, provider.id(), model);
    }

    private static LlmRegistry.Model saveModel(
            JdbcLlmRegistry registry, String team, String name, String provider, String model) throws Exception {
        var configured = new LlmRegistry.Model(
                UUID.randomUUID().toString(),
                team,
                name,
                provider,
                model,
                true,
                0,
                LlmRegistry.Capability.RESPONSES_BRIDGE);
        registry.createModel(configured);
        return configured;
    }

    private record Call(String path, String authorization, String key, JsonNode body) {}

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final String origin;
        private final byte[] bedrockStream;
        private final BlockingQueue<Call> calls = new LinkedBlockingQueue<>();

        Fixture() throws IOException {
            bedrockStream = bedrockStream();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
            origin = "http://127.0.0.1:" + server.getAddress().getPort();
        }

        String vertexSecret() throws Exception {
            var rsa = KeyPairGenerator.getInstance("RSA");
            rsa.initialize(2048);
            String encoded = Base64.getMimeEncoder(64, bytes("\n"))
                    .encodeToString(rsa.generateKeyPair().getPrivate().getEncoded());
            return JSON.createObjectNode()
                    .put("type", "service_account")
                    .put("client_email", "fixture@test.iam.gserviceaccount.com")
                    .put("private_key", "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n")
                    .put("private_key_id", "fixture-key")
                    .put("token_uri", origin + "/token")
                    .toString();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().toString();
                if ("/token".equals(path)) {
                    respond(
                            exchange,
                            "application/json",
                            bytes("{\"access_token\":\"fixture-token\",\"token_type\":\"Bearer\",\"expires_in\":120}"));
                    return;
                }
                var headers = exchange.getRequestHeaders();
                var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
                calls.add(new Call(path, headers.getFirst("Authorization"), headers.getFirst("api-key"), body));
                if (path.equals("/native/responses")) {
                    if ("Rate limit primary.".equals(body.path("input").stringValue(null))) {
                        exchange.sendResponseHeaders(429, -1);
                    } else {
                        respond(exchange, "application/json", bytes(NATIVE_REPLY));
                    }
                } else if (path.equals("/native/chat/completions")) {
                    respond(exchange, "application/json", bytes(AZURE_REPLY));
                } else if (path.startsWith("/openai/")) {
                    boolean stream = body.path("stream").asBoolean(false);
                    respond(
                            exchange,
                            stream ? "text/event-stream" : "application/json",
                            bytes(stream ? AZURE_STREAM : AZURE_REPLY));
                } else if (path.endsWith(":streamGenerateContent?alt=sse")) {
                    respond(exchange, "text/event-stream", bytes(VERTEX_STREAM));
                } else if (path.endsWith(":generateContent")) {
                    respond(exchange, "application/json", bytes(VERTEX_REPLY));
                } else if (path.endsWith("/converse-stream")) {
                    respond(exchange, BedrockEventStream.CONTENT_TYPE, bedrockStream);
                } else if (path.endsWith("/converse")) {
                    respond(exchange, "application/json", bytes(BEDROCK_REPLY));
                } else exchange.sendResponseHeaders(404, -1);
            }
        }

        private static void respond(HttpExchange exchange, String type, byte[] body) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static byte[] bedrockStream() throws IOException {
        var data = new ByteArrayOutputStream();
        var events = List.of(
                Map.entry("messageStart", "{\"role\":\"assistant\"}"),
                Map.entry("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"The cloud reply.\"}}"),
                Map.entry("contentBlockStop", "{\"contentBlockIndex\":0}"),
                Map.entry("messageStop", "{\"stopReason\":\"end_turn\"}"),
                Map.entry("metadata", "{\"usage\":{\"inputTokens\":3,\"outputTokens\":2,\"totalTokens\":5}}"));
        for (var event : events) {
            var headerBytes = new ByteArrayOutputStream();
            try (var headers = new DataOutputStream(headerBytes)) {
                header(headers, ":message-type", "event");
                header(headers, ":event-type", event.getKey());
                header(headers, ":content-type", "application/json");
            }
            byte[] payload = bytes(event.getValue());
            var frame = ByteBuffer.allocate(16 + headerBytes.size() + payload.length);
            frame.putInt(frame.capacity()).putInt(headerBytes.size());
            frame.putInt(checksum(frame));
            frame.put(headerBytes.toByteArray()).put(payload);
            frame.putInt(checksum(frame));
            data.writeBytes(frame.array());
        }
        return data.toByteArray();
    }

    private static void header(DataOutputStream out, String name, String value) throws IOException {
        out.writeByte(name.length());
        out.writeBytes(name);
        out.writeByte(7);
        out.writeShort(value.length());
        out.writeBytes(value);
    }

    private static int checksum(ByteBuffer event) {
        var crc = new CRC32();
        crc.update(event.array(), 0, event.position());
        return (int) crc.getValue();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
