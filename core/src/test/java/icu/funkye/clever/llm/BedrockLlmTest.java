package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.junit.jupiter.api.Assertions.*;

class BedrockLlmTest {
    private static final String MODEL = "anthropic.claude-3-haiku-20240307-v1:0";
    private static final String CLAUDE_MODEL = "anthropic.claude-sonnet-4-6";
    private static final String CLAUDE_PATH = "/fixture/model/";
    private static final String CLAUDE_REQUEST =
            """
            {"model":"claude","stream":%b,"max_tokens":2048,"thinking":{"type":"enabled","budget_tokens":1024,"display":"omitted"},
             "tools":[{"name":"lookup","input_schema":{"type":"object"}}],"messages":[
              {"role":"user","content":"first"},
              {"role":"assistant","content":[
                {"type":"thinking","thinking":"Previous thought.","signature":"previous-signature"},
                {"type":"tool_use","id":"toolu_before","name":"lookup","input":{"id":2}}]},
              {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_before","content":"found"}]}]}
            """;
    private static final String CLAUDE_REPLY =
            """
            {"type":"message","id":"msg_fixture","role":"assistant","model":"private-claude","stop_reason":"tool_use",
             "content":[{"type":"thinking","thinking":"Fixture thought.","signature":"new-signature"},
                        {"type":"tool_use","id":"toolu_new","name":"lookup","input":{"id":3}}],
             "usage":{"input_tokens":10,"output_tokens":3}}
            """;
    private static final String TITAN = "amazon.titan-embed-text-v2:0";
    private static final String COHERE = "cohere.embed-multilingual-v3";
    private static final String ACCESS = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final String SESSION = "test-sts-token";
    private static final Instant SIGNED_AT = Instant.parse("2015-08-30T12:36:00Z");
    private static final String CREDENTIAL =
            """
            {"region":"us-east-1","access_key_id":"%s","secret_access_key":"%s","session_token":"%s"}
            """
                    .formatted(ACCESS, SECRET, SESSION);
    private static final String CHAT =
            """
            {"model":"alias","messages":[{"role":"user","content":"Hello"}]}
            """;

    private static final Duration BUDGET = Duration.ofSeconds(3);
    private final BedrockLlm provider = new BedrockLlm(Clock.fixed(SIGNED_AT, ZoneOffset.UTC));

    @Test
    void matchesAwsSdkSigV4VectorWithEncodedModelAndTemporaryCredentials() {
        var headers = BedrockSigV4.headers(
                URI.create("https://bedrock-runtime.us-east-1.amazonaws.com/model/"
                        + "anthropic.claude-3-haiku-20240307-v1%3A0/converse"),
                bytes("{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"Hello\"}]}]}"),
                "us-east-1",
                ACCESS,
                SECRET,
                SESSION,
                "application/json",
                SIGNED_AT);
        assertEquals(SESSION, headers.get("x-amz-security-token"));
        // The AWS Java SDK 2.40.16 signer, using the same immutable POST and fixed timestamp.
        assertEquals(
                "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20150830/us-east-1/bedrock/aws4_request, "
                        + "SignedHeaders=accept;content-type;host;x-amz-content-sha256;x-amz-date;x-amz-security-token, "
                        + "Signature=b3cc4f44d7cd67dd1572736ced730011d196e5c90823ac96d6a951a0ae4fbdd5",
                headers.get("authorization"));
        assertFalse(headers.containsValue(SECRET));
    }

    @Test
    void matchesAwsSdkSigV4VectorForMantleCount() {
        var headers = BedrockSigV4.mantleHeaders(
                URI.create("https://bedrock-mantle.us-east-1.api.aws/anthropic/v1/messages/count_tokens"),
                bytes(
                        "{\"model\":\"anthropic.claude-sonnet-4-6\",\"messages\":[{\"role\":\"user\",\"content\":\"count only\"}]}"),
                "us-east-1",
                ACCESS,
                SECRET,
                SESSION,
                SIGNED_AT);
        // AWS SDK for Java 2.40.16, using the Mantle service name and the same immutable request.
        assertEquals(
                "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20150830/us-east-1/bedrock-mantle/aws4_request, "
                        + "SignedHeaders=accept;anthropic-version;content-type;host;x-amz-content-sha256;x-amz-date;x-amz-security-token, "
                        + "Signature=ff2d0126dc47876af11221c8bd4ed9e14b73a17f2607e6cafaffed459b7f753a",
                headers.get("authorization"));
    }

    @Test
    void pinsProductionEndpointAndRejectsUnsupportedModelsAndRequests() throws Exception {
        URI valid = URI.create("https://bedrock-runtime.us-east-1.amazonaws.com");
        assertDoesNotThrow(() -> BedrockLlm.validateCredential(valid, CREDENTIAL));
        assertThrows(
                IllegalArgumentException.class,
                () -> BedrockLlm.validateCredential(
                        URI.create("https://bedrock-runtime.us-west-2.amazonaws.com"), CREDENTIAL));
        for (String url : List.of(
                "http://bedrock-runtime.us-east-1.amazonaws.com",
                "https://bedrock-runtime.us-east-1.amazonaws.com.invalid",
                "https://example.com",
                "https://bedrock-runtime.us-east-1.amazonaws.com:8443",
                "https://bedrock-runtime.us-east-1.amazonaws.com/?token=xyz",
                "http://127.0.0.1:1234/fixture/../target")) {
            assertThrows(IllegalArgumentException.class, () -> BedrockLlm.validateBase(URI.create(url)));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> BedrockLlm.validateCredential(CREDENTIAL.replace(SESSION, "not a token")));
        assertFalse(BedrockLlm.supportsModel(LlmRegistry.Capability.CHAT, TITAN));
        assertFalse(BedrockLlm.supportsModel(LlmRegistry.Capability.EMBEDDINGS, "unverified.embed-model"));
        assertFalse(BedrockLlm.supportsModel(LlmRegistry.Capability.EMBEDDINGS, MODEL));
        assertFalse(provider.supportsRequest(
                null, embedding("""
                {"model":"alias","input":[10,20]}
                """), TITAN));
        assertFalse(provider.supportsRequest(
                null,
                embedding("""
                {"model":"alias","input":"Hello","dimensions":17}
                """),
                TITAN));
        assertFalse(provider.supportsRequest(
                chat(
                        """
                {"model":"alias","response_format":{"type":"json_object"},
                 "messages":[{"role":"user","content":"Hello"}]}
                """),
                null,
                MODEL));
        assertThrows(
                IllegalArgumentException.class,
                () -> provider.prepare(
                        chat(CHAT),
                        null,
                        model(MODEL, LlmRegistry.Capability.CHAT),
                        URI.create("https://example.com"),
                        CREDENTIAL,
                        null,
                        System.nanoTime() + BUDGET.toNanos(),
                        RequestAbortSignal.NONE,
                        () -> {}));
    }

    @Test
    void sendsSignedConverseAndInvokeRequestsOverRealHttp() throws Exception {
        var seen = new AtomicReference<List<String>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fixture/model/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getRawPath();
                byte[] body = exchange.getRequestBody().readAllBytes();
                var headers = exchange.getRequestHeaders();
                seen.set(List.of(
                        path,
                        headers.getFirst("Authorization"),
                        headers.getFirst("Content-Type"),
                        headers.getFirst("x-amz-security-token"),
                        headers.getFirst("Host"),
                        new String(body, StandardCharsets.UTF_8)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] result;
                if (path.endsWith("/invoke")) {
                    var reply = JSON.createObjectNode().put("inputTextTokenCount", 1);
                    var vector = reply.putArray("embedding");
                    for (int i = 0; i < 256; i++) vector.add(0.25);
                    result = JSON.writeValueAsBytes(reply);
                } else {
                    result = bytes(
                            """
                            {"output":{"message":{"role":"assistant","content":[{"toolUse":{
                              "toolUseId":"id-2","name":"weather","input":{"city":"Paris"}}}]}},
                             "stopReason":"tool_use","usage":{"inputTokens":21,"outputTokens":7,"totalTokens":28}}
                            """);
                }
                exchange.sendResponseHeaders(200, result.length);
                exchange.getResponseBody().write(result);
            }
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/fixture");
        try (var http = new ApacheLlmTransport(1, BUDGET)) {
            var chat = chat(
                    """
                    {"model":"alias","max_tokens":20,"temperature":0.5,"tool_choice":"required",
                     "tools":[{"type":"function","function":{"name":"weather","parameters":{"type":"object"}}}],
                     "messages":[{"role":"system","content":"Check the weather."},{"role":"user","content":"Weather?"},
                       {"role":"assistant","content":null,"tool_calls":[{"id":"id-1","type":"function",
                         "function":{"name":"weather","arguments":"{}"}}, {"id":"id-2","type":"function",
                         "function":{"name":"weather","arguments":"{}"}}]},
                       {"role":"tool","tool_call_id":"id-1","content":"initial result"},
                       {"role":"developer","content":[{"type":"text","text":"Use Celsius."}]},
                       {"role":"tool","tool_call_id":"id-2","content":"second result"},
                       {"role":"user","content":"Summarize both."}]}
                    """);
            var request = provider.prepare(
                    chat,
                    null,
                    model(MODEL, LlmRegistry.Capability.CHAT),
                    base,
                    CREDENTIAL,
                    http,
                    System.nanoTime() + BUDGET.toNanos(),
                    RequestAbortSignal.NONE,
                    () -> {});
            var response = http.send(request, BUDGET, 64 * 1024, RequestAbortSignal.NONE);
            var raw = seen.get();
            assertEquals("/fixture/model/anthropic.claude-3-haiku-20240307-v1%3A0/converse", raw.get(0));
            assertEquals(request.headers().get("authorization"), raw.get(1));
            assertTrue(raw.get(2).equalsIgnoreCase("application/json"));
            assertEquals(SESSION, raw.get(3));
            assertEquals(base.getRawAuthority(), raw.get(4));
            var wire = JSON.readTree(raw.get(5));
            assertEquals(
                    "id-1",
                    wire.at("/messages/2/content/0/toolResult/toolUseId").asText());
            assertEquals("Check the weather.", wire.at("/system/0/text").asText());
            assertEquals(1, wire.path("system").size());
            assertEquals(
                    "id-2",
                    wire.at("/messages/2/content/1/toolResult/toolUseId").asText());
            assertTrue(wire.at("/messages/2/content/2/text").asText().contains("application instruction"));
            assertEquals("Use Celsius.", wire.at("/messages/2/content/3/text").asText());
            assertEquals(
                    "Summarize both.", wire.at("/messages/2/content/4/text").asText());
            assertTrue(wire.at("/toolConfig/toolChoice/any").isObject());
            assertEquals(20, wire.at("/inferenceConfig/maxTokens").asInt());
            var output = OpenAiChatJson.response(
                    provider.chatResponse(response.body()), "alias", OpenAiTools.selection(chat));
            assertEquals("tool_calls", output.at("/choices/0/finish_reason").asText());
            assertEquals(
                    "Paris",
                    JSON.readTree(output.at("/choices/0/message/tool_calls/0/function/arguments")
                                    .asText())
                            .path("city")
                            .asText());
            assertEquals(28, output.at("/usage/total_tokens").asInt());

            var input = embedding(
                    """
                    {"model":"alias","input":"Hello","dimensions":256,"encoding_format":"base64"}
                    """);
            request = provider.prepare(
                    null,
                    input,
                    model(TITAN, LlmRegistry.Capability.EMBEDDINGS),
                    base,
                    CREDENTIAL,
                    http,
                    System.nanoTime() + BUDGET.toNanos(),
                    RequestAbortSignal.NONE,
                    () -> {});
            response = http.send(request, BUDGET, 64 * 1024, RequestAbortSignal.NONE);
            assertEquals(
                    "/fixture/model/amazon.titan-embed-text-v2%3A0/invoke",
                    seen.get().getFirst());
            assertEquals(
                    256, JSON.readTree(seen.get().getLast()).path("dimensions").asInt());
            var mapped = provider.embeddingsResponse(response.body(), input, TITAN);
            var vectors = OpenAiEmbeddings.response(JSON.writeValueAsBytes(mapped), "alias", input);
            byte[] decoded =
                    Base64.getDecoder().decode(vectors.at("/data/0/embedding").textValue());
            assertEquals(256 * Float.BYTES, decoded.length);
            assertArrayEquals(new byte[] {0, 0, (byte) 0x80, 0x3e}, java.util.Arrays.copyOf(decoded, 4));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exposesSignedBedrockClaudeMessagesAndCountsThroughThePublicRoutes() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var wire = new ConcurrentLinkedQueue<ClaudeCall>();
        var corrupt = new AtomicBoolean();
        var runtimeCountStatus = new AtomicInteger(200);
        var beforeCountReply = new AtomicReference<Runnable>(() -> {});
        byte[] stream = claudeStream();
        byte[] damaged = stream.clone();
        damaged[15] ^= 1;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fixture/", exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getRawPath();
                var headers = exchange.getRequestHeaders();
                wire.add(new ClaudeCall(
                        path,
                        headers.getFirst("authorization"),
                        headers.getFirst("x-amz-security-token"),
                        headers.getFirst("accept"),
                        headers.getFirst("anthropic-version"),
                        JSON.readTree(exchange.getRequestBody().readAllBytes())));
                boolean streaming = path.endsWith("/invoke-with-response-stream");
                int status = 200;
                byte[] body;
                if (streaming) {
                    body = corrupt.get() ? damaged : stream;
                } else if (path.endsWith("/count-tokens")) {
                    status = runtimeCountStatus.get();
                    beforeCountReply.get().run();
                    body = bytes(status == 200 ? "{\"inputTokens\":37}" : "{\"message\":\"Runtime rejection\"}");
                } else if (path.endsWith("/count_tokens")) {
                    body = bytes("{\"input_tokens\":41}");
                } else {
                    body = bytes(CLAUDE_REPLY);
                }
                exchange.getResponseHeaders()
                        .set("Content-Type", streaming ? BedrockEventStream.CONTENT_TYPE : "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var db = new HikariDataSource(config);
                var http = new ApacheLlmTransport(2, BUDGET)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("bedrock-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("bedrock-claude", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var cloud = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "bedrock",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/fixture",
                    "bedrock",
                    true,
                    true,
                    0);
            registry.createProvider(cloud, CREDENTIAL);
            var model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "claude",
                    cloud.id(),
                    "us." + CLAUDE_MODEL,
                    true,
                    0,
                    LlmRegistry.Capability.CHAT);
            registry.createModel(model);
            var jwt = new LocalJwtService(Optional.of("bedrock-claude-test-signing-key-32"));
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
                    "bedrock-claude-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(token, Set.of(model.id()));
            var usage = new JdbcLlmUsageStore(db);
            var router = new Router();
            try (var adapter =
                    new OpenAiChatAdapter(http, BUDGET, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, 65536).register(router);
                String bearer = jwt.issueApiToken(token);
                String messages = "/v1/messages";
                var headers = Map.of("anthropic-beta", List.of("interleaved-thinking-2025-05-14,unknown-2025-01-01"));
                try (var gateway = new NettyHttp1TestServer(router)) {
                    var forbidden = gateway.post(
                            messages,
                            bearer,
                            """
                        {"model":"claude","max_tokens":100,"messages":[{"role":"user","content":[
                         {"type":"image","source":{"type":"url","url":"https://example.invalid/image.png"}}]}]}
                        """);
                    assertEquals(403, forbidden.statusCode());
                    assertTrue(wire.isEmpty());

                    var buffered = gateway.post(messages, bearer, CLAUDE_REQUEST.formatted(false), headers);
                    assertEquals(200, buffered.statusCode(), buffered.body());
                    var reply = JSON.readTree(buffered.body());
                    assertEquals("claude", reply.path("model").textValue());
                    assertEquals(
                            "new-signature", reply.at("/content/0/signature").textValue());
                    assertEquals("toolu_new", reply.at("/content/1/id").textValue());
                    assertEquals(3, reply.at("/content/1/input/id").intValue());
                    assertClaudeCall(wire.remove(), "us." + CLAUDE_MODEL + "/invoke", false);
                    var bufferedId =
                            buffered.headers().firstValue("x-clever-request-id").orElseThrow();
                    assertEquals(
                            13L, usage.diagnostics(team, bufferedId).getFirst().totalTokens());

                    var streamed = gateway.post(messages, bearer, CLAUDE_REQUEST.formatted(true), headers);
                    assertEquals(200, streamed.statusCode(), streamed.body());
                    assertTrue(streamed.body().contains("event: message_stop"), streamed.body());
                    assertTrue(streamed.body().contains("new-signature"));
                    assertTrue(streamed.body().contains("input_json_delta"));
                    assertTrue(streamed.body().contains("toolu_new"));
                    assertTrue(streamed.body().contains("\"model\":\"claude\""));
                    assertFalse(streamed.body().contains("private-claude"));
                    assertFalse(streamed.body().contains("event: error"));
                    assertClaudeCall(wire.remove(), "us." + CLAUDE_MODEL + "/invoke-with-response-stream", true);
                    corrupt.set(true);
                    var broken = gateway.post(messages, bearer, CLAUDE_REQUEST.formatted(true), headers);
                    assertEquals(502, broken.statusCode(), broken.body());
                    assertClaudeCall(wire.remove(), "us." + CLAUDE_MODEL + "/invoke-with-response-stream", true);

                    new JdbcLlmQuotaStore(db)
                            .replace(
                                    team,
                                    LlmQuotaStore.Scope.MODEL,
                                    model.id(),
                                    0,
                                    new LlmQuotaStore.Limits(null, 1L, 1L, 1L));
                    String countRoute = messages + "/count_tokens";
                    String countBody =
                            """
                        {"model":"claude","thinking":{"type":"enabled","budget_tokens":1024,"display":"omitted"},
                         "messages":[{"role":"user","content":"count only"}]}
                        """;
                    var counted = gateway.post(countRoute, bearer, countBody, headers);
                    assertEquals(200, counted.statusCode(), counted.body());
                    assertEquals(
                            37,
                            JSON.readTree(counted.body()).path("input_tokens").intValue());
                    ClaudeCall count = wire.remove();
                    assertSigned(count, CLAUDE_MODEL + "/count-tokens", false);
                    var invoke = JSON.readTree(Base64.getDecoder()
                            .decode(count.body().at("/input/invokeModel/body").textValue()));
                    assertEquals(
                            "bedrock-2023-05-31",
                            invoke.path("anthropic_version").textValue());
                    assertEquals(
                            "count only",
                            invoke.at("/messages/0/content/0/text").textValue());
                    assertEquals(1025, invoke.path("max_tokens").intValue());
                    assertFalse(invoke.has("anthropic_beta"));
                    assertFalse(invoke.has("model"));
                    assertFalse(invoke.has("stream"));
                    var countId =
                            counted.headers().firstValue("x-clever-request-id").orElseThrow();
                    var estimate = usage.diagnostics(team, countId).getFirst();
                    assertEquals("COUNT", estimate.operation());
                    assertEquals("SUCCESS", estimate.outcome());
                    assertNull(estimate.inputTokens());
                    assertNull(estimate.totalTokens());
                    var firstInference = gateway.post(messages, bearer, CLAUDE_REQUEST.formatted(false), headers);
                    assertEquals(200, firstInference.statusCode(), firstInference.body());
                    assertClaudeCall(wire.remove(), "us." + CLAUDE_MODEL + "/invoke", false);
                    var blocked = gateway.post(messages, bearer, CLAUDE_REQUEST.formatted(false), headers);
                    assertEquals(429, blocked.statusCode(), blocked.body());
                    assertTrue(wire.isEmpty());

                    for (int status : List.of(400, 404)) {
                        runtimeCountStatus.set(status);
                        var fallback = gateway.post(countRoute, bearer, countBody, headers);
                        assertEquals(200, fallback.statusCode(), fallback.body());
                        assertEquals(
                                41,
                                JSON.readTree(fallback.body())
                                        .path("input_tokens")
                                        .intValue());
                        assertSigned(wire.remove(), CLAUDE_MODEL + "/count-tokens", false);
                        var mantle = wire.remove();
                        assertEquals("/fixture/anthropic/v1/messages/count_tokens", mantle.path());
                        assertTrue(mantle.authorization().contains("/us-east-1/bedrock-mantle/aws4_request,"));
                        assertTrue(mantle.authorization().contains("SignedHeaders=accept;anthropic-version;"));
                        assertEquals(SESSION, mantle.session());
                        assertEquals(AnthropicMessages.VERSION, mantle.anthropicVersion());
                        assertEquals(CLAUDE_MODEL, mantle.body().path("model").textValue());
                        assertEquals(
                                "count only",
                                mantle.body().at("/messages/0/content").textValue());
                        assertFalse(mantle.body().path("thinking").has("display"));
                        assertFalse(mantle.body().has("max_tokens"));
                        assertTrue(wire.isEmpty());
                        var diagnostics = usage.diagnostics(
                                team,
                                fallback.headers()
                                        .firstValue("x-clever-request-id")
                                        .orElseThrow());
                        assertEquals(1, diagnostics.size());
                        assertEquals("COUNT", diagnostics.getFirst().operation());
                        assertNull(diagnostics.getFirst().totalTokens());
                    }

                    runtimeCountStatus.set(429);
                    var throttled = gateway.post(countRoute, bearer, countBody, headers);
                    assertEquals(429, throttled.statusCode(), throttled.body());
                    assertSigned(wire.remove(), CLAUDE_MODEL + "/count-tokens", false);
                    assertTrue(wire.isEmpty());

                    runtimeCountStatus.set(400);
                    beforeCountReply.set(() -> {
                        try {
                            registry.updateProvider(cloud, true, CREDENTIAL.replace(SESSION, "rotated-session-token"));
                        } catch (java.sql.SQLException ex) {
                            throw new IllegalStateException(ex);
                        }
                    });
                    var stale = gateway.post(countRoute, bearer, countBody, headers);
                    assertEquals(403, stale.statusCode(), stale.body());
                    assertSigned(wire.remove(), CLAUDE_MODEL + "/count-tokens", false);
                    assertTrue(wire.isEmpty());
                    beforeCountReply.set(() -> {});
                    var fresh = gateway.post(countRoute, bearer, countBody, headers);
                    assertEquals(200, fresh.statusCode(), fresh.body());
                    assertEquals("rotated-session-token", wire.remove().session());
                    assertEquals("rotated-session-token", wire.remove().session());
                    assertTrue(wire.isEmpty());
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private record ClaudeCall(
            String path, String authorization, String session, String accept, String anthropicVersion, JsonNode body) {}

    private static void assertSigned(ClaudeCall call, String path, boolean stream) {
        assertEquals(CLAUDE_PATH + path, call.path());
        assertTrue(call.authorization().startsWith("AWS4-HMAC-SHA256 Credential=" + ACCESS + "/"));
        assertEquals(SESSION, call.session());
        assertEquals(stream ? BedrockEventStream.CONTENT_TYPE : "application/json", call.accept());
    }

    private static void assertClaudeCall(ClaudeCall call, String path, boolean stream) {
        assertSigned(call, path, stream);
        var body = call.body();
        assertEquals("bedrock-2023-05-31", body.path("anthropic_version").textValue());
        assertEquals(1, body.path("anthropic_beta").size());
        assertEquals(
                "interleaved-thinking-2025-05-14", body.at("/anthropic_beta/0").textValue());
        assertEquals(
                "previous-signature", body.at("/messages/1/content/0/signature").textValue());
        assertEquals(
                "toolu_before", body.at("/messages/2/content/0/tool_use_id").textValue());
        assertEquals(1024, body.at("/thinking/budget_tokens").intValue());
        assertEquals("omitted", body.at("/thinking/display").textValue());
        assertFalse(body.has("model"));
        assertFalse(body.has("stream"));
    }

    private static byte[] claudeStream() throws Exception {
        var result = new ByteArrayOutputStream();
        for (String payload : List.of(
                "{\"type\":\"message_start\",\"message\":{\"type\":\"message\",\"id\":\"msg_fixture\",\"role\":\"assistant\",\"model\":\"private-claude\",\"content\":[],\"stop_reason\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}",
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}}",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Fixture thought.\"}}",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"new-signature\"}}",
                "{\"type\":\"content_block_stop\",\"index\":0}",
                "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_new\",\"name\":\"lookup\",\"input\":{}}}",
                "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}}",
                "{\"type\":\"content_block_stop\",\"index\":1}",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":3}}",
                "{\"type\":\"message_stop\"}")) {
            var part = JSON.createObjectNode().put("bytes", Base64.getEncoder().encodeToString(bytes(payload)));
            result.write(event("chunk", part.toString()));
        }
        return result.toByteArray();
    }

    @Test
    void mapsNativeCohereVectorsAndRejectsWrongDimensions() {
        var input = embedding(
                """
                {"model":"alias","input":["one","two"],"encoding_format":"float"}
                """);
        assertTrue(provider.supportsRequest(null, input, COHERE));
        assertFalse(provider.supportsRequest(null, input, TITAN));
        var source = JSON.createObjectNode().putArray("embeddings");
        for (int j = 0; j < 2; j++) {
            var vector = source.addArray();
            for (int i = 0; i < 1024; i++) vector.add(0.25 + j);
        }
        var mapped = provider.embeddingsResponse(bytes("{\"embeddings\":" + source + "}"), input, COHERE);
        assertEquals(1, mapped.at("/data/1/index").intValue());
        assertEquals(1.25, mapped.at("/data/1/embedding/0").doubleValue());
        assertFalse(mapped.has("usage"));
        assertThrows(
                Failure.class,
                () -> provider.embeddingsResponse(
                        bytes("""
                {"embeddings":[[1],[2]]}
                """), input, COHERE));
    }

    @Test
    void incrementallyDecodesBinaryToolFramesAndRejectsCorruptionAndTruncation() throws Exception {
        var frames = List.of(
                event("messageStart", "{\"role\":\"assistant\"}"),
                event(
                        "contentBlockStart",
                        """
                        {"contentBlockIndex":0,"start":{"toolUse":{"toolUseId":"stream-id","name":"weather"}}}
                        """),
                event(
                        "contentBlockDelta",
                        """
                        {"contentBlockIndex":0,"delta":{"toolUse":{"input":"{\\"city\\":"}}}
                        """),
                event(
                        "contentBlockDelta",
                        """
                        {"contentBlockIndex":0,"delta":{"toolUse":{"input":"\\"Paris\\"}"}}}
                        """),
                event("contentBlockStop", "{\"contentBlockIndex\":0}"),
                event("messageStop", "{\"stopReason\":\"tool_use\"}"),
                event("metadata", "{\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"totalTokens\":15}}"));
        var output = new ArrayList<ObjectNode>();
        var stream = provider.stream(MODEL, 4096);
        for (byte[] frame : frames) feedInSmallParts(stream, frame, output);
        stream.end(output::add);
        assertEquals("assistant", output.getFirst().at("/choices/0/delta/role").textValue());
        assertEquals(
                "stream-id",
                output.get(1).at("/choices/0/delta/tool_calls/0/id").textValue());
        assertEquals(
                "{\"city\":",
                output.get(2)
                        .at("/choices/0/delta/tool_calls/0/function/arguments")
                        .textValue());
        assertEquals("tool_calls", output.get(4).at("/choices/0/finish_reason").textValue());
        assertEquals(15, output.getLast().at("/usage/total_tokens").intValue());

        byte[] damaged = frames.getFirst().clone();
        damaged[damaged.length - 1] ^= 1;
        assertThrows(Failure.class, () -> provider.stream(MODEL, 4096).next(ByteBuffer.wrap(damaged)));
        damaged[8] ^= 1;
        assertThrows(Failure.class, () -> provider.stream(MODEL, 4096).next(ByteBuffer.wrap(damaged, 0, 12)));
        assertThrows(Failure.class, () -> provider.stream(MODEL, 32).next(ByteBuffer.wrap(frames.getFirst())));
        var partial = provider.stream(MODEL, 4096);
        assertNull(partial.next(ByteBuffer.wrap(frames.getFirst(), 0, 10)));
        assertThrows(Failure.class, () -> partial.end(output::add));
    }

    private static void feedInSmallParts(NativeLlmProvider.Stream stream, byte[] frame, ArrayList<ObjectNode> output) {
        for (int cursor = 0; cursor < frame.length; cursor += 11) {
            var part = ByteBuffer.wrap(frame, cursor, Math.min(11, frame.length - cursor));
            byte[] decoded = stream.next(part);
            assertFalse(part.hasRemaining());
            if (decoded != null) stream.accept(decoded, output::add);
        }
    }

    private static byte[] event(String type, String json) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var headers = new DataOutputStream(buffer)) {
            header(headers, ":message-type", "event");
            header(headers, ":event-type", type);
            header(headers, ":content-type", "application/json");
        }
        byte[] payload = bytes(json);
        var frame = ByteBuffer.allocate(16 + buffer.size() + payload.length);
        frame.putInt(frame.capacity()).putInt(buffer.size());
        frame.putInt(crc(frame.array(), frame.position()));
        frame.put(buffer.toByteArray()).put(payload);
        frame.putInt(crc(frame.array(), frame.position()));
        return frame.array();
    }

    private static void header(DataOutputStream output, String key, String value) throws Exception {
        output.writeByte(key.length());
        output.writeBytes(key);
        output.writeByte(7);
        output.writeShort(value.length());
        output.writeBytes(value);
    }

    private static int crc(byte[] bytes, int length) {
        var crc = new CRC32();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static ObjectNode chat(String value) {
        return OpenAiChatJson.request(bytes(value));
    }

    private static OpenAiEmbeddings.Request embedding(String value) {
        return OpenAiEmbeddings.request(bytes(value));
    }

    private static LlmRegistry.Model model(String upstream, LlmRegistry.Capability kind) {
        return new LlmRegistry.Model("alias-id", LlmRegistry.PLATFORM, "alias", "provider-id", upstream, true, 0, kind);
    }
}
