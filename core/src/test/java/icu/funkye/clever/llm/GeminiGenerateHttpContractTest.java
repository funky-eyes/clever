package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class GeminiGenerateHttpContractTest {
    private static final int LIMIT = 65536;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String PROMPT = "{\"contents\":[{\"parts\":[{\"text\":\"hello\"}]}]}";
    private static final String COMPLETION =
            """
            {"id":"fixture-chat","object":"chat.completion","created":1,"model":"native-chat",
              "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"你好, 日本"}}],
              "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
            """;
    private static final String STREAM =
            """
            data: {"id":"fixture-stream","object":"chat.completion.chunk","created":1,"model":"native-chat","choices":[{"index":0,"delta":{"role":"assistant","content":"你好"},"finish_reason":null}]}

            data: {"id":"fixture-stream","object":"chat.completion.chunk","created":1,"model":"native-chat","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"id":"fixture-stream","object":"chat.completion.chunk","created":1,"model":"native-chat","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}

            data: [DONE]

            """;

    private static final String NATIVE_INPUT =
            """
            {"contents":[{"role":"user","parts":[{"text":"Open the file"}]},
              {"role":"model","parts":[{"thoughtSignature":"YWJj","functionCall":{"name":"read_file","args":{"path":"d.txt"}}}]},
              {"role":"user","parts":[{"functionResponse":{"name":"read_file","response":{"content":"你好"}}}]}],
              "tools":[{"functionDeclarations":[{"name":"read_file","parametersJsonSchema":{"type":"object"}}]}],
              "generationConfig":{"candidateCount":2,"thinkingConfig":{"includeThoughts":true}}}
            """;
    private static final String NATIVE_CANDIDATES =
            """
            {"candidates":[{"index":0,"content":{"role":"model","parts":[{"thought":true,"text":"Plan","thoughtSignature":"YQo="},
              {"functionCall":{"name":"read_file","args":{"path":"例.txt"}},"thoughtSignature":"YWJj"}]},"finishReason":"STOP"},
              {"index":1,"content":{"role":"model","parts":[{"text":"第二候補"}]},"finishReason":"MAX_TOKENS"}]}
            """;
    private static final String NATIVE_USAGE =
            """
            {"usageMetadata":{"promptTokenCount":10,"toolUsePromptTokenCount":2,"cachedContentTokenCount":3,
              "candidatesTokenCount":6,"thoughtsTokenCount":4,"totalTokenCount":22},"modelVersion":"gemini-release"}
            """;

    @Test
    @Timeout(25)
    void exposesOnlyExplicitGeminiAliasesWithAccountedJsonAndSse() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var outbound = new AtomicInteger();
        var providerAuth = new AtomicReference<String>();
        var googleHeader = new AtomicReference<String>();
        var providerBody = new AtomicReference<ObjectNode>();
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                outbound.incrementAndGet();
                providerAuth.set(exchange.getRequestHeaders().getFirst("authorization"));
                googleHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
                var body = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                providerBody.set(body);
                boolean stream = body.path("stream").asBoolean(false);
                exchange.getResponseHeaders().set("content-type", stream ? "text/event-stream" : "application/json");
                byte[] bytes = (stream ? STREAM : COMPLETION).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        var nativePaths = new CopyOnWriteArrayList<String>();
        var nativeBody = new AtomicReference<String>();
        var nativeAuth = new AtomicReference<String>();
        var nativeKey = new AtomicReference<String>();
        var releaseUsage = new CountDownLatch(1);
        upstream.createContext("/v1beta/models/", exchange -> {
            try (exchange) {
                nativePaths.add(exchange.getRequestURI().toString());
                nativeBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                nativeAuth.set(exchange.getRequestHeaders().getFirst("authorization"));
                nativeKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
                boolean stream = exchange.getRequestURI().getPath().endsWith(":streamGenerateContent");
                exchange.getResponseHeaders().set("content-type", stream ? "text/event-stream" : "application/json");
                if (stream) {
                    exchange.sendResponseHeaders(200, 0);
                    var output = exchange.getResponseBody();
                    output.write(("data: " + compact(NATIVE_CANDIDATES) + "\n\n").getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    try {
                        if (!releaseUsage.await(3, TimeUnit.SECONDS))
                            throw new IOException("Client did not read the first event");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                    String tail = nativeBody.get().contains("truncate")
                            ? "data: {"
                            : "data: " + compact(NATIVE_USAGE) + "\n\n";
                    output.write(tail.getBytes(StandardCharsets.UTF_8));
                } else {
                    var result = (ObjectNode) JSON.readTree(NATIVE_CANDIDATES);
                    result.setAll((ObjectNode) JSON.readTree(NATIVE_USAGE));
                    byte[] body = JSON.writeValueAsBytes(result);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        var embeddingCalls = new AtomicInteger();
        var embeddingAuth = new AtomicReference<String>();
        var embeddingBody = new AtomicReference<ObjectNode>();
        upstream.createContext("/v1beta/openai/embeddings", exchange -> {
            try (exchange) {
                embeddingCalls.incrementAndGet();
                embeddingAuth.set(exchange.getRequestHeaders().getFirst("authorization"));
                var body = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                embeddingBody.set(body);
                var input = body.path("input");
                var response = JSON.createObjectNode().put("object", "list").put("model", "gemini-embedding-001");
                var data = response.putArray("data");
                data.addObject()
                        .put("object", "embedding")
                        .putArray("embedding")
                        .add(.11)
                        .add(-.22);
                if (input.isArray()) {
                    var second = data.addObject().put("object", "embedding");
                    if (!input.get(1).asText().equals("duplicate-zero")) second.put("index", 1);
                    second.putArray("embedding").add(.33).add(-.44);
                }
                if ("reported".equals(input.stringValue(null)))
                    response.putObject("usage").put("prompt_tokens", 17).put("total_tokens", 17);
                var bytes = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("gemini-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("gemini-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    id(),
                    team,
                    "fixture",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                    "openai",
                    true,
                    true,
                    0);
            registry.createProvider(provider, "provider-secret");
            var gemini = new LlmRegistry.Model(
                    id(),
                    team,
                    "gemini-alias",
                    provider.id(),
                    "native-chat",
                    true,
                    0,
                    LlmRegistry.Capability.GEMINI_GENERATE);
            var chat = new LlmRegistry.Model(
                    id(), team, "chat-alias", provider.id(), "native-chat", true, 0, LlmRegistry.Capability.CHAT);
            registry.createModel(gemini);
            registry.createModel(chat);
            var google = new LlmRegistry.Provider(
                    id(),
                    team,
                    "google",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1beta",
                    GoogleGemini.ADAPTER,
                    true,
                    true,
                    0);
            registry.createProvider(google, "google-provider-key");
            var googleModel = new LlmRegistry.Model(
                    id(),
                    team,
                    "studio-alias",
                    google.id(),
                    "gemini-direct",
                    true,
                    0,
                    LlmRegistry.Capability.GEMINI_GENERATE);
            registry.createModel(googleModel);
            var embedding = new LlmRegistry.Model(
                    id(),
                    team,
                    "studio-embedding",
                    google.id(),
                    "gemini-embedding-001",
                    true,
                    0,
                    LlmRegistry.Capability.EMBEDDINGS);
            registry.createModel(embedding);
            var ungranted = new LlmRegistry.Model(
                    id(),
                    team,
                    "ungranted-studio",
                    google.id(),
                    "gemini-direct",
                    true,
                    0,
                    LlmRegistry.Capability.GEMINI_GENERATE);
            registry.createModel(ungranted);
            long now = Instant.now().getEpochSecond();
            var jwt = new LocalJwtService(Optional.of("only-a-gemini-test-signing-key-12345"));
            var caller = new ApiTokenRecord(
                    id(), owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(caller, Set.of(gemini.id(), chat.id(), googleModel.id(), embedding.id()));
            String token = jwt.issueApiToken(caller);
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var usage = new JdbcLlmUsageStore(db);
            try (var adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage)) {
                var router = new Router();
                new OpenAiApi(
                                new LlmCallerAccess(
                                        auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                                adapter,
                                LIMIT,
                                LIMIT,
                                null,
                                TelemetryTracer.disabled(),
                                new LlmChatGuardrails(),
                                new LlmExactChatCache(null),
                                null,
                                SecurityAuditService.disabled(),
                                LlmCacheHeaders.configured("true"),
                                true,
                                false)
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String generate = "/v1beta/models/gemini-alias:generateContent";
                    var anonymous = gateway.post(generate, null, PROMPT);
                    assertThat(anonymous.statusCode()).isEqualTo(401);
                    assertThat(anonymous.body()).contains("UNAUTHENTICATED");
                    var denied = gateway.post("/v1/models/chat-alias:generateContent", token, PROMPT);
                    assertThat(denied.statusCode()).isEqualTo(403);
                    assertThat(denied.body()).contains("PERMISSION_DENIED");
                    String publisher = "/v1beta1/projects/fixture-project/locations/global/publishers/google/models/";
                    for (String generic : List.of("gemini-alias", "studio-alias")) {
                        var unavailable = gateway.post(publisher + generic + ":generateContent", token, PROMPT);
                        assertThat(unavailable.statusCode()).isEqualTo(403);
                        assertThat(unavailable.body()).contains("PERMISSION_DENIED");
                    }
                    assertThat(nativePaths).isEmpty();
                    assertThat(gateway.post(
                                            "/v1/chat/completions",
                                            token,
                                            """
                            {"model":"gemini-alias","messages":[{"role":"user","content":"hello"}]}
                            """)
                                    .statusCode())
                            .isEqualTo(403);
                    assertThat(outbound).hasValue(0);

                    var generated = gateway.post(generate, null, PROMPT, Map.of("x-goog-api-key", List.of(token)));
                    assertThat(generated.statusCode()).isEqualTo(200);
                    var result = JSON.readTree(generated.body());
                    assertThat(result.at("/candidates/0/content/parts/0/text").stringValue(null))
                            .isEqualTo("你好, 日本");
                    assertThat(result.at("/usageMetadata/totalTokenCount").intValue())
                            .isEqualTo(5);
                    assertThat(providerAuth.get()).isEqualTo("Bearer provider-secret");
                    assertThat(googleHeader.get()).isNull();
                    assertThat(providerBody.get().path("model").stringValue(null))
                            .isEqualTo("native-chat");
                    var receipt = generated
                            .headers()
                            .firstValue("x-clever-request-id")
                            .orElseThrow();
                    assertThat(usage.diagnostics(team, receipt)).singleElement().satisfies(attempt -> {
                        assertThat(attempt.alias()).isEqualTo("gemini-alias");
                        assertThat(attempt.totalTokens()).isEqualTo(5);
                    });

                    var stream = gateway.post("/v1/models/gemini-alias:streamGenerateContent?alt=sse", token, PROMPT);
                    assertThat(stream.statusCode()).isEqualTo(200);
                    assertThat(stream.headers().firstValue("content-type").orElseThrow())
                            .startsWith("text/event-stream");
                    assertThat(stream.body())
                            .contains("你好", "STOP", "\"totalTokenCount\":5")
                            .doesNotContain("[DONE]");
                    assertThat(providerBody
                                    .get()
                                    .at("/stream_options/include_usage")
                                    .booleanValue())
                            .isTrue();
                    assertThat(outbound).hasValue(2);

                    String direct = "/v1/models/studio-alias:generateContent";
                    String directStream = "/v1beta/models/studio-alias:streamGenerateContent?alt=sse";
                    assertThat(gateway.post("/v1beta/models/ungranted-studio:generateContent", token, PROMPT)
                                    .statusCode())
                            .isEqualTo(403);
                    assertThat(gateway.post(direct, null, PROMPT, Map.of("x-goog-api-key", List.of(token, token)))
                                    .statusCode())
                            .isEqualTo(401);
                    assertThat(gateway.post(direct + "?key=untrusted", token, PROMPT)
                                    .statusCode())
                            .isEqualTo(400);
                    assertThat(gateway.post(
                                            direct,
                                            token,
                                            NATIVE_INPUT.replace("\"contents\"", "\"model\":\"other\",\"contents\""))
                                    .statusCode())
                            .isEqualTo(400);
                    assertThat(nativePaths).isEmpty();
                    var nativeResult =
                            gateway.post(direct, null, NATIVE_INPUT, Map.of("x-goog-api-key", List.of(token)));
                    assertThat(nativeResult.statusCode()).isEqualTo(200);
                    var nativeResponse = JSON.readTree(nativeResult.body());
                    assertThat(nativeResponse.get("candidates"))
                            .isEqualTo(JSON.readTree(NATIVE_CANDIDATES).get("candidates"));
                    assertThat(nativeResponse.get("usageMetadata"))
                            .isEqualTo(JSON.readTree(NATIVE_USAGE).get("usageMetadata"));
                    assertThat(nativeBody.get()).isEqualTo(NATIVE_INPUT);
                    assertThat(nativeAuth.get()).isNull();
                    assertThat(nativeKey.get()).isEqualTo("google-provider-key");
                    assertUsage(
                            usage,
                            team,
                            nativeResult
                                    .headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow());

                    var nativeStream = gateway.postStream(directStream, token, NATIVE_INPUT, Map.of());
                    try (var reader =
                            new BufferedReader(new InputStreamReader(nativeStream.body(), StandardCharsets.UTF_8))) {
                        try {
                            assertThat(nativeStream.statusCode()).isEqualTo(200);
                            assertThat(reader.readLine()).isEqualTo("data: " + compact(NATIVE_CANDIDATES));
                            assertThat(reader.readLine()).isEmpty();
                        } finally {
                            releaseUsage.countDown();
                        }
                        assertThat(reader.readLine()).isEqualTo("data: " + compact(NATIVE_USAGE));
                        assertThat(reader.readLine()).isEmpty();
                        assertThat(reader.readLine()).isNull();
                    }
                    assertUsage(
                            usage,
                            team,
                            nativeStream
                                    .headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow());
                    var truncated =
                            gateway.post(directStream, token, NATIVE_INPUT.replace("Open the file", "truncate"));
                    assertThat(truncated.statusCode()).isEqualTo(200);
                    assertThat(truncated.body()).contains("UNAVAILABLE").doesNotContain("[DONE]");
                    assertThat(nativePaths)
                            .containsExactly(
                                    "/v1beta/models/gemini-direct:generateContent",
                                    "/v1beta/models/gemini-direct:streamGenerateContent?alt=sse",
                                    "/v1beta/models/gemini-direct:streamGenerateContent?alt=sse");
                    registry.replaceChatPolicy(team, googleModel.id(), new LlmRegistry.ChatPolicy(0, null, 5));
                    assertThat(gateway.post(direct, token, NATIVE_INPUT).statusCode())
                            .isEqualTo(400);
                    assertThat(nativePaths).hasSize(3);

                    // A fallback that cannot serve the request must not divide the key of a text-block reply.
                    registry.replaceFallbacks(
                            team,
                            gemini.id(),
                            new LlmRegistry.Fallbacks(
                                    0, List.of(new LlmRegistry.Target(google.id(), "gemini-direct"))));
                    registry.replaceChatPolicy(
                            team,
                            gemini.id(),
                            new LlmRegistry.ChatPolicy(
                                    registry.chatPolicy(team, gemini.id()).version(), null, 60));
                    int outboundBefore = outbound.get();
                    var cachedFirst = gateway.post(generate, token, PROMPT);
                    var cachedSecond = gateway.post(generate, token, PROMPT);
                    assertThat(cachedFirst.statusCode()).as(cachedFirst.body()).isEqualTo(200);
                    assertThat(cachedSecond.statusCode())
                            .as(cachedSecond.body())
                            .isEqualTo(200);
                    // A replay keeps the answer but must carry a new response identity.
                    var cachedBody = JSON.readTree(cachedFirst.body());
                    var replayedBody = JSON.readTree(cachedSecond.body());
                    for (String field : List.of("candidates", "usageMetadata", "modelVersion")) {
                        assertThat(replayedBody.get(field))
                                .as(field)
                                .isNotNull()
                                .isEqualTo(cachedBody.get(field));
                    }
                    assertThat(cachedBody.path("responseId").stringValue(null)).isNotEmpty();
                    assertThat(replayedBody.path("responseId").stringValue(null))
                            .isNotEmpty();
                    assertThat(replayedBody.path("responseId").stringValue(null))
                            .isNotEqualTo(cachedBody.path("responseId").stringValue(null));
                    assertThat(outbound.get() - outboundBefore).isOne();
                    assertThat(nativePaths).hasSize(3);

                    String embeddings = "/v1/embeddings";
                    String embeddingRequest =
                            """
                            {"model":"studio-embedding","input":%s}
                            """;
                    assertThat(gateway.post(embeddings, null, embeddingRequest.formatted("\"one\""))
                                    .statusCode())
                            .isEqualTo(401);
                    assertThat(gateway.post(embeddings, token, embeddingRequest.formatted("[1,2]"))
                                    .statusCode())
                            .isEqualTo(400);
                    assertThat(embeddingCalls).hasValue(0);
                    var batch = gateway.post(embeddings, token, embeddingRequest.formatted("[\"one\",\"two\"]"));
                    assertThat(batch.statusCode()).as(batch.body()).isEqualTo(200);
                    var batchBody = JSON.readTree(batch.body());
                    assertThat(batchBody.path("model").asText()).isEqualTo("studio-embedding");
                    assertThat(batchBody.at("/data/0/index").intValue()).isZero();
                    assertThat(batchBody.at("/data/1/index").intValue()).isOne();
                    assertThat(batchBody.at("/usage/prompt_tokens").longValue()).isEqualTo(2);
                    assertThat(embeddingAuth).hasValue("Bearer google-provider-key");
                    assertThat(embeddingBody.get())
                            .isEqualTo(
                                    JSON.readTree(
                                            """
                            {"model":"gemini-embedding-001","input":["one","two"]}
                            """));
                    var batchReceipt =
                            batch.headers().firstValue("x-clever-request-id").orElseThrow();
                    assertThat(usage.diagnostics(team, batchReceipt))
                            .singleElement()
                            .satisfies(attempt -> {
                                assertThat(attempt.alias()).isEqualTo("studio-embedding");
                                assertThat(attempt.inputTokens()).isEqualTo(2);
                                assertThat(attempt.totalTokens()).isEqualTo(2);
                            });
                    var reported = gateway.post(embeddings, token, embeddingRequest.formatted("\"reported\""));
                    assertThat(reported.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(reported.body())
                                    .at("/usage/total_tokens")
                                    .longValue())
                            .isEqualTo(17);
                    assertThat(gateway.post(
                                            embeddings,
                                            token,
                                            embeddingRequest.formatted("[\"one\",\"duplicate-zero\"]"))
                                    .statusCode())
                            .isEqualTo(502);
                    assertThat(embeddingCalls).hasValue(3);
                    var usageTotals = usage.aggregate(team, null, embedding.id());
                    assertThat(usageTotals.reported()).isOne();
                    assertThat(usageTotals.estimates().attempts()).isOne();
                    assertThat(usageTotals.estimates().input()).isEqualByComparingTo("2");
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static String compact(String json) {
        return JSON.writeValueAsString(JSON.readTree(json));
    }

    private static void assertUsage(JdbcLlmUsageStore usage, String team, String receipt) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        var rows = usage.diagnostics(team, receipt);
        while ((rows.isEmpty() || rows.getFirst().totalTokens() == null) && System.nanoTime() < deadline) {
            Thread.sleep(Duration.ofMillis(25));
            rows = usage.diagnostics(team, receipt);
        }
        assertThat(rows).singleElement().satisfies(attempt -> {
            assertThat(attempt.alias()).isEqualTo("studio-alias");
            assertThat(attempt.inputTokens()).isEqualTo(12);
            assertThat(attempt.outputTokens()).isEqualTo(10);
            assertThat(attempt.totalTokens()).isEqualTo(22);
        });
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
