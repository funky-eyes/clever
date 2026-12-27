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
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmRegistry.Capability.CHAT;
import static icu.funkye.clever.llm.LlmRegistry.Capability.EMBEDDINGS;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.StreamUsageAssertions.settled;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VertexLlmTest {
    @Test
    void restrictsPublisherIngressToTheRegisteredGoogleProjectAndLocation() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var fixture = new Fixture();
                var db = new HikariDataSource(config);
                var http = new ApacheLlmTransport(2, BUDGET)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("publisher-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("publisher", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "vertex", fixture.base() + "/", "vertex", true, true, 0);
            registry.createProvider(provider, fixture.secret("publisher-key"));
            var other = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "other",
                    fixture.base().toString().replace("fixture-project", "another-project"),
                    "vertex",
                    true,
                    true,
                    0);
            registry.createProvider(other, fixture.secret("other-key"));
            var alias = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "public-gemini",
                    provider.id(),
                    CHAT_MODEL,
                    true,
                    0,
                    LlmRegistry.Capability.GEMINI_GENERATE);
            registry.createModel(alias);
            registry.replaceFallbacks(
                    team,
                    alias.id(),
                    new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(other.id(), CHAT_MODEL))));
            registry.replaceChatPolicy(
                    team,
                    alias.id(),
                    new LlmRegistry.ChatPolicy(
                            registry.chatPolicy(team, alias.id()).version(), null, 60));
            var claude = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "private-claude",
                    provider.id(),
                    CLAUDE_MODEL,
                    true,
                    0,
                    LlmRegistry.Capability.GEMINI_GENERATE);
            registry.createModel(claude);
            var jwt = new LocalJwtService(Optional.of("vertex-publisher-test-signing-key-32"));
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
                    "publisher-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(token, Set.of(alias.id(), claude.id()));
            var usage = new JdbcLlmUsageStore(db);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            try (var adapter = new OpenAiChatAdapter(
                            http, BUDGET, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage);
                    var gateway = new NettyHttp1TestServer(router)) {
                new OpenAiApi(
                                new LlmCallerAccess(auth, registry, targets),
                                adapter,
                                65536,
                                65536,
                                null,
                                TelemetryTracer.disabled(),
                                new LlmChatGuardrails(),
                                new LlmExactChatCache(null),
                                null,
                                icu.funkye.clever.audit.SecurityAuditService.disabled(),
                                LlmCacheHeaders.configured("true"),
                                true,
                                false)
                        .register(router);
                String bearer = jwt.issueApiToken(token);
                String path = MODEL_PATH.replace("/v1/", "/v1beta1/") + "public-gemini:generateContent";
                String prompt =
                        """
                        {"contents":[{"role":"user","parts":[{"text":"hello"}]}]}
                        """;
                assertThat(gateway.post(path, null, prompt).statusCode()).isEqualTo(401);
                for (String incompatible : List.of(
                        path.replace("fixture-project", "denied-project"),
                        path.replace("us-central1", "global"),
                        path.replace("public-gemini", "private-claude"))) {
                    var rejected = gateway.post(incompatible, bearer, prompt);
                    assertThat(rejected.statusCode()).as(incompatible).isEqualTo(403);
                    assertThat(rejected.body())
                            .contains("PERMISSION_DENIED")
                            .doesNotContain("fixture-project", "another-project");
                }
                assertThat(gateway.post(path.replace("fixture-project", "bad"), bearer, prompt)
                                .statusCode())
                        .isEqualTo(400);
                assertThat(gateway.post(path + "?key=wrong", bearer, prompt).statusCode())
                        .isEqualTo(400);
                assertThat(fixture.calls).isEmpty();
                assertThat(usage.aggregate(team, null, alias.id()).attempts()).isZero();
                for (int i = 0; i < 2; i++) {
                    var ok = gateway.post(path, bearer, prompt);
                    assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
                    assertThat(ok.body()).contains("你好").doesNotContain("private thought", "fixture-token");
                }
                assertThat(fixture.calls)
                        .extracting(Call::path)
                        .containsExactly("/token", MODEL_PATH + CHAT_MODEL + ":generateContent");
                assertThat(fixture.lastCall().authorization()).isEqualTo("Bearer fixture-token-1");
                assertThat(fixture.lastCall().body()).contains("hello").doesNotContain(bearer, "private_key");
                var otherReply = gateway.post(path.replace("fixture-project", "another-project"), bearer, prompt);
                assertThat(otherReply.statusCode()).as(otherReply.body()).isEqualTo(200);
                assertThat(fixture.lastCall().path())
                        .isEqualTo(MODEL_PATH.replace("fixture-project", "another-project") + CHAT_MODEL
                                + ":generateContent");
                var streamed = gateway.post(
                        path.replace(":generateContent", ":streamGenerateContent?alt=sse"),
                        null,
                        prompt,
                        Map.of("x-goog-api-key", List.of(bearer)));
                assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
                assertThat(streamed.body())
                        .contains("data:", "你好", "usageMetadata")
                        .doesNotContain("[DONE]", "fixture-token");
                assertThat(fixture.lastCall().path())
                        .isEqualTo(MODEL_PATH + CHAT_MODEL + ":streamGenerateContent?alt=sse");
                assertThat(fixture.calls.stream().filter(call -> !call.path().equals("/token")))
                        .hasSize(3);
                // The final SSE write can reach the client before the usage transaction commits.
                long deadline = System.nanoTime() + BUDGET.toNanos();
                var billed = usage.aggregate(team, null, alias.id());
                while (billed.succeeded() < 3 && System.nanoTime() < deadline) {
                    Thread.sleep(Duration.ofMillis(10));
                    billed = usage.aggregate(team, null, alias.id());
                }
                assertThat(billed.attempts()).isEqualTo(3);
                assertThat(billed.succeeded()).isEqualTo(3);
                assertThat(billed.total()).isEqualByComparingTo("27");
            }
        }
    }

    private static final String CHAT_MODEL = "gemini-3.5-flash";
    private static final String TOOL_MODEL = "gemini-2.5-flash";
    private static final String EMBEDDING_MODEL = "gemini-embedding-001";
    private static final String CLAUDE_MODEL = "claude-sonnet-4-6@default";
    private static final String ANTHROPIC_PATH = "/publishers/anthropic/models/";
    private static final String CLAUDE_BODY =
            """
            {"model":"claude","stream":%b,"max_tokens":2048,"thinking":{"type":"enabled","budget_tokens":1024},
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
    private static final String CLAUDE_STREAM =
            """
            event: message_start
            data: {"type":"message_start","message":{"type":"message","id":"msg_fixture","role":"assistant","model":"private-claude","content":[],"stop_reason":null,"usage":{"input_tokens":10,"output_tokens":0}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Fixture thought."}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"new-signature"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":0}

            event: content_block_start
            data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_new","name":"lookup","input":{}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"id\\":3}"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":1}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":3}}

            event: message_stop
            data: {"type":"message_stop"}

            """;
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
    void rejectsMixedGoogleTokenErrorsBeforeVertexDispatch() throws Exception {
        var adapter = new VertexLlm();
        try (var fixture = new Fixture();
                var http = new ApacheLlmTransport(2, BUDGET)) {
            var model = newModel("mixed-error", CHAT_MODEL, CHAT);
            fixture.mixedTokenError = true;
            assertThatThrownBy(() -> invokeChat(adapter, fixture, http, model, fixture.secret("key-one"), () -> {}))
                    .isInstanceOf(OpenAiApi.Failure.class)
                    .hasMessageNotContaining("fixture-token")
                    .hasMessageNotContaining("private-denial");
            assertThat(fixture.calls).extracting(Call::path).containsExactly("/token");
            fixture.mixedTokenError = false;
            invokeChat(adapter, fixture, http, model, fixture.secret("key-one"), () -> {});
            assertThat(fixture.calls)
                    .extracting(Call::path)
                    .containsExactly("/token", "/token", MODEL_PATH + CHAT_MODEL + ":generateContent");
            assertThat(fixture.lastCall().authorization()).isEqualTo("Bearer fixture-token-2");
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

    @Test
    void servesNativeClaudeMessagesAndCountWithSeparateQuotaAndUsage() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var fixture = new Fixture();
                var db = new HikariDataSource(config);
                var http = new ApacheLlmTransport(2, BUDGET)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("vertex-claude-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("vertex-claude", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "vertex", fixture.base().toString(), "vertex", true, true, 0);
            registry.createProvider(provider, fixture.secret("native-claude-key"));
            var model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "claude", provider.id(), CLAUDE_MODEL, true, 0, CHAT);
            registry.createModel(model);
            var jwt = new LocalJwtService(Optional.of("vertex-claude-test-signing-key-32"));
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
                    "vertex-claude-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(token, Set.of(model.id()));
            var usage = new JdbcLlmUsageStore(db);
            var quotas = new JdbcLlmQuotaStore(db);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            try (var adapter =
                    new OpenAiChatAdapter(http, BUDGET, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, 65536).register(router);
                String bearer = jwt.issueApiToken(token);
                var headers = Map.of("anthropic-beta", List.of("interleaved-thinking-2025-05-14,unknown-2025-01-01"));
                String messages = "/v1/messages";
                String counts = messages + "/count_tokens";
                try (var gateway = new NettyHttp1TestServer(router);
                        var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                    var unsupported = gateway.post(
                            messages,
                            bearer,
                            """
                            {"model":"claude","max_tokens":100,"messages":[{"role":"user","content":[
                             {"type":"image","source":{"type":"url","url":"https://example.invalid/image.png"}}]}]}
                            """);
                    assertThat(unsupported.statusCode()).isEqualTo(403);
                    assertThat(fixture.calls).isEmpty();

                    var buffered = gateway.post(messages, bearer, CLAUDE_BODY.formatted(false), headers);
                    assertThat(buffered.statusCode()).as(buffered.body()).isEqualTo(200);
                    var reply = json(buffered.body());
                    assertThat(reply.path("model").textValue()).isEqualTo("claude");
                    assertThat(reply.at("/content/0/signature").textValue()).isEqualTo("new-signature");
                    assertThat(reply.at("/content/1/id").textValue()).isEqualTo("toolu_new");
                    assertThat(reply.at("/content/1/input/id").intValue()).isEqualTo(3);
                    assertAssertion(fixture.calls.element(), fixture, "native-claude-key");
                    assertClaudeRequest(fixture.lastCall(), false);
                    var requestId =
                            buffered.headers().firstValue("x-clever-request-id").orElseThrow();
                    assertThat(usage.diagnostics(team, requestId).getFirst().totalTokens())
                            .isEqualTo(13);

                    var streamed = gateway.post(messages, bearer, CLAUDE_BODY.formatted(true), headers);
                    assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
                    assertThat(streamed.body())
                            .contains(
                                    "event: message_stop",
                                    "Fixture thought.",
                                    "new-signature",
                                    "toolu_new",
                                    "input_json_delta",
                                    "\"model\":\"claude\"")
                            .doesNotContain("private-claude", "event: error");
                    assertClaudeRequest(fixture.lastCall(), true);

                    String id = "\"id\":\"msg_fixture\"";
                    String conflict = id + ",\"error\":{\"type\":\"api_error\",\"message\":\"private-vertex-error\"}";
                    fixture.claudeReply = CLAUDE_REPLY.replace(id, conflict);
                    fixture.claudeStream = CLAUDE_STREAM.replace(id, conflict);
                    for (boolean stream : List.of(false, true)) {
                        int before = fixture.calls.size();
                        var failed = gateway.post(messages, bearer, CLAUDE_BODY.formatted(stream), headers);
                        assertThat(failed.statusCode())
                                .as("Vertex Claude stream=%s", stream)
                                .isEqualTo(502);
                        assertThat(failed.body())
                                .doesNotContain(
                                        "private-vertex-error",
                                        "private-claude",
                                        "msg_fixture",
                                        "new-signature",
                                        "message_start",
                                        "input_tokens");
                        assertThat(fixture.calls.stream().skip(before).filter(call -> !call.path()
                                        .equals("/token")))
                                .singleElement()
                                .satisfies(call -> assertClaudeRequest(call, stream));
                        var failedId = failed.headers()
                                .firstValue("x-clever-request-id")
                                .orElseThrow();
                        var attempt = settled(usage, team, failedId);
                        assertThat(attempt.streaming()).isEqualTo(stream);
                        assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
                        assertThat(attempt.inputTokens()).isNull();
                        assertThat(attempt.outputTokens()).isNull();
                        assertThat(attempt.totalTokens()).isNull();
                    }

                    var countBody =
                            """
                            {"model":"claude","messages":[{"role":"user","content":"count only"}]}
                            """;
                    quotas.replace(
                            team, LlmQuotaStore.Scope.MODEL, model.id(), 0, new LlmQuotaStore.Limits(null, 1L, 1L, 1L));
                    fixture.countBlock = new CountDownLatch(1);
                    var running = callers.submit(() -> gateway.post(counts, bearer, countBody, headers));
                    try {
                        assertThat(fixture.countEntered.await(3, TimeUnit.SECONDS))
                                .isTrue();
                        long callsBefore = fixture.calls.size();
                        assertThat(gateway.post(counts, bearer, countBody, headers)
                                        .statusCode())
                                .isEqualTo(429);
                        assertThat(fixture.calls).hasSize((int) callsBefore);
                    } finally {
                        fixture.countBlock.countDown();
                    }
                    var counted = running.get(3, TimeUnit.SECONDS);
                    assertThat(counted.statusCode()).as(counted.body()).isEqualTo(200);
                    assertThat(json(counted.body()).path("input_tokens").intValue())
                            .isEqualTo(37);
                    var countWire = fixture.lastCall();
                    assertThat(countWire.path()).endsWith(ANTHROPIC_PATH + "count-tokens:rawPredict");
                    assertThat(countWire.beta()).isNull();
                    assertThat(json(countWire.body()).path("model").textValue()).isEqualTo("claude-sonnet-4-6");
                    assertThat(json(countWire.body()).has("anthropic_version")).isFalse();
                    var countedId =
                            counted.headers().firstValue("x-clever-request-id").orElseThrow();
                    var estimate = usage.diagnostics(team, countedId).getFirst();
                    assertThat(estimate.operation()).isEqualTo("COUNT");
                    assertThat(estimate.outcome()).isEqualTo("SUCCESS");
                    assertThat(estimate.totalTokens()).isNull();
                    assertThat(estimate.inputTokens()).isNull();
                }
            }
        }
    }

    @Test
    void servesLegacyFunctionCallsThroughRealChatCompletions() throws Exception {
        exerciseLegacyCalls(TOOL_MODEL, false);
    }

    @Test
    void servesClaudeLegacyCallsThroughRealChatCompletions() throws Exception {
        exerciseLegacyCalls(CLAUDE_MODEL, false);
    }

    @Test
    void guardsClaudeLegacyFunctionArgumentsAndTruncatedStreams() throws Exception {
        exerciseLegacyCalls(CLAUDE_MODEL, true);
    }

    @Test
    void translatesStructuredOutputOnBothChatTransportsAndRejectsUnsupportedOptionsBeforeOAuth() throws Exception {
        withChatGateway(TOOL_MODEL, ChatMode.DEFAULT, (fixture, gateway, bearer, usage, team) -> {
            String path = "/v1/chat/completions";
            String request =
                    """
                    {"model":"tools","messages":[{"role":"user","content":"Return JSON"}],
                     "response_format":{"type":"json_schema","json_schema":{"name":"answer","strict":true,
                      "schema":{"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}}}}
                    """;
            for (String extra : List.of("\"logprobs\":true", "\"reasoning_effort\":\"low\"")) {
                var denied = gateway.post(path, bearer, request.replace("\"messages\"", extra + ",\"messages\""));
                assertThat(denied.statusCode()).as(denied.body()).isEqualTo(400);
            }
            assertThat(fixture.calls).isEmpty();
            fixture.toolBuffered =
                    """
                    {"candidates":[{"content":{"role":"model","parts":[{"text":"{\\"value\\":\\"東京\\"}"}]},"finishReason":"STOP"}],
                     "usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}
                    """;
            fixture.toolStream =
                    """
                    data: {"candidates":[{"content":{"role":"model","parts":[{"text":"{\\"value\\":\\"東京\\"}"}]}}]}

                    data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}

                    """;
            for (boolean stream : List.of(false, true)) {
                var outbound = json(request).put("stream", stream);
                if (stream) outbound.putObject("stream_options").put("include_usage", true);
                var result = gateway.post(path, bearer, outbound.toString());
                assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                assertThat(result.body()).contains("東京").doesNotContain("private_key", "fixture-token");
                if (stream) assertThat(result.body()).contains("data: [DONE]", "\"total_tokens\":5");
                else
                    assertThat(json(result.body())
                                    .at("/choices/0/message/content")
                                    .textValue())
                            .isEqualTo("{\"value\":\"東京\"}");
                var sent = fixture.lastCall();
                assertThat(sent.path())
                        .isEqualTo(MODEL_PATH
                                + TOOL_MODEL
                                + (stream ? ":streamGenerateContent?alt=sse" : ":generateContent"));
                assertThat(sent.authorization()).startsWith("Bearer fixture-token-");
                var body = json(sent.body());
                assertThat(body.at("/generationConfig/responseMimeType").textValue())
                        .isEqualTo("application/json");
                assertThat(body.at("/generationConfig/responseJsonSchema"))
                        .isEqualTo(outbound.at("/response_format/json_schema/schema"));
                assertThat(body.has("response_format")).isFalse();
                assertThat(settled(
                                        usage,
                                        team,
                                        result.headers()
                                                .firstValue("x-clever-request-id")
                                                .orElseThrow())
                                .totalTokens())
                        .isEqualTo(5L);
            }
            assertThat(fixture.calls.stream().filter(sent -> !sent.path().equals("/token")))
                    .hasSize(2);
        });
    }

    @Test
    void jsonObjectReplayUsesOnlyCompatibleTargetsAndRechecksTheSameVertexKey() throws Exception {
        withChatGateway(TOOL_MODEL, ChatMode.JSON_CACHE, (fixture, gateway, bearer, usage, team) -> {
            String body =
                    """
                    {"model":"tools","messages":[{"role":"user","content":"Return JSON"}],
                     "response_format":{"type":"json_object"}}
                    """;
            fixture.toolBuffered =
                    """
                    {"candidates":[{"content":{"role":"model","parts":[{"text":"{\\"value\\":\\"東京\\"}"}]},"finishReason":"STOP"}],
                     "usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}
                    """;
            for (String expected : List.of("miss", "hit")) {
                var result = gateway.post("/v1/chat/completions", bearer, body);
                assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                assertThat(result.body()).contains("東京");
                assertThat(result.headers().firstValue("x-clever-cache")).contains(expected);
                var sent = json(fixture.lastCall().body());
                assertThat(sent.at("/generationConfig/responseMimeType").textValue())
                        .isEqualTo("application/json");
                assertThat(sent.path("generationConfig").has("responseJsonSchema"))
                        .isFalse();
                assertThat(fixture.calls.stream().filter(call -> !call.path().equals("/token")))
                        .hasSize(1);
            }
        });
    }

    private enum ChatMode {
        DEFAULT,
        GUARDED,
        JSON_CACHE
    }

    @FunctionalInterface
    private interface ChatScenario {
        void run(Fixture fixture, NettyHttp1TestServer gateway, String bearer, JdbcLlmUsageStore usage, String team)
                throws Exception;
    }

    private void withChatGateway(String targetModel, ChatMode mode, ChatScenario scenario) throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var fixture = new Fixture();
                var db = new HikariDataSource(config);
                var http = new ApacheLlmTransport(2, BUDGET)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("vertex-tools-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("vertex-tools", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "vertex", fixture.base().toString(), "vertex", true, true, 0);
            registry.createProvider(provider, fixture.secret("native-tools-key"));
            var model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "tools", provider.id(), targetModel, true, 0, CHAT);
            registry.createModel(model);
            if (mode == ChatMode.JSON_CACHE) {
                var other = new LlmRegistry.Provider(
                        UUID.randomUUID().toString(),
                        team,
                        "messages",
                        fixture.origin() + "/v1",
                        "anthropic",
                        true,
                        true,
                        0);
                registry.createProvider(other, "messages-only-key");
                registry.replaceFallbacks(
                        team,
                        model.id(),
                        new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(other.id(), "claude-3-5-sonnet"))));
                registry.replaceChatPolicy(
                        team,
                        model.id(),
                        new LlmRegistry.ChatPolicy(
                                registry.chatPolicy(team, model.id()).version(), null, 60));
            }
            if (CLAUDE_MODEL.equals(targetModel)) {
                registry.replaceFallbacks(
                        team,
                        model.id(),
                        new LlmRegistry.Fallbacks(
                                0,
                                List.of(),
                                LlmRegistry.RoutingStrategy.FAILOVER,
                                1,
                                new LlmRetryPolicy(0, 1, 0, Set.of(429), 0)));
            }
            var jwt = new LocalJwtService(Optional.of("vertex-tools-test-signing-key-32"));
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
                    "vertex-tools-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(token, Set.of(model.id()));
            var usage = new JdbcLlmUsageStore(db);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            try (var adapter = new OpenAiChatAdapter(
                            http, BUDGET, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage);
                    var gateway = new NettyHttp1TestServer(router)) {
                var access = new LlmCallerAccess(auth, registry, targets);
                if (mode == ChatMode.JSON_CACHE) {
                    new OpenAiApi(
                                    access,
                                    adapter,
                                    65536,
                                    65536,
                                    null,
                                    TelemetryTracer.disabled(),
                                    new LlmChatGuardrails(),
                                    new LlmExactChatCache(null),
                                    null,
                                    icu.funkye.clever.audit.SecurityAuditService.disabled(),
                                    LlmCacheHeaders.configured("true"),
                                    true,
                                    true)
                            .register(router);
                } else if (mode == ChatMode.GUARDED) {
                    var bindings = LlmGuardrailBindings.parse(
                            """
                            {"definitions":[{"id":"guard","local":{"mode":"enforce",
                              "rules":[{"direction":"both","action":"block","literal":"blocked"}]}}],
                             "bindings":[{"guardrail_id":"guard","scope":"model","scope_id":"%s"}]}
                            """
                                    .formatted(model.id()));
                    new OpenAiApi(
                                    access,
                                    adapter,
                                    65536,
                                    65536,
                                    cipher,
                                    TelemetryTracer.disabled(),
                                    new LlmChatGuardrails(null, bindings))
                            .register(router);
                } else {
                    new OpenAiApi(access, adapter, 65536).register(router);
                }
                scenario.run(fixture, gateway, jwt.issueApiToken(token), usage, team);
            }
        }
    }

    private void exerciseLegacyCalls(String targetModel, boolean guarded) throws Exception {
        withChatGateway(
                targetModel, guarded ? ChatMode.GUARDED : ChatMode.DEFAULT, (fixture, gateway, bearer, usage, team) -> {
                    String completions = "/v1/chat/completions";
                    String declaration =
                            """
                        {"name":"lookup","description":"Find a record",
                         "parameters":{"type":"object","properties":{"id":{"type":"integer"}},"required":["id"]}}
                        """;
                    String history =
                            """
                        {"role":"assistant","content":null,"function_call":{"name":"lookup","arguments":"{\\"id\\":1}"}},
                         {"role":"function","name":"lookup","content":"record 1"}
                        """;
                    String valid =
                            """
                        {"model":"tools","stream":%b,"messages":[
                          {"role":"user","content":"look up record 3"},%s],
                         "functions":[%s],"function_call":"auto"}
                        """
                                    .formatted(false, history, declaration);
                    String mismatch =
                            """
                        {"model":"tools","stream":false,"messages":[
                          {"role":"user","content":"look up record 3"},
                          {"role":"assistant","content":null,"function_call":{"name":"lookup","arguments":"{\\"id\\":1}"}},
                          {"role":"function","name":"other","content":"record 1"}],
                         "functions":[%s],"function_call":"auto"}
                        """
                                    .formatted(declaration);

                    var invalid = gateway.post(completions, bearer, mismatch);
                    assertThat(invalid.statusCode()).as(invalid.body()).isEqualTo(400);
                    assertThat(fixture.calls).isEmpty();
                    assertThat(json(invalid.body()).path("error").has("message"))
                            .isTrue();

                    String strictLegacy = valid.replace(
                            "\"description\":\"Find a record\"", "\"description\":\"Find a record\",\"strict\":true");
                    var strictRejected = gateway.post(completions, bearer, strictLegacy);
                    assertThat(strictRejected.statusCode())
                            .as(strictRejected.body())
                            .isEqualTo(400);
                    assertThat(fixture.calls).isEmpty();

                    if (CLAUDE_MODEL.equals(targetModel)) {
                        verifyLegacyClaude(fixture, gateway, bearer, usage, team, valid, guarded);
                        return;
                    }

                    var buffered = gateway.post(completions, bearer, valid);
                    assertThat(buffered.statusCode()).as(buffered.body()).isEqualTo(200);
                    var reply = json(buffered.body());
                    assertThat(reply.path("model").textValue()).isEqualTo("tools");
                    assertThat(reply.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
                    var call = reply.at("/choices/0/message/function_call");
                    assertThat(call.path("name").textValue()).isEqualTo("lookup");
                    assertThat(json(call.path("arguments").textValue())
                                    .path("id")
                                    .intValue())
                            .isEqualTo(3);
                    assertThat(reply.at("/choices/0/message").has("tool_calls")).isFalse();
                    assertThat(reply.at("/choices/0/message/content").isNull()).isTrue();
                    assertToolRequest(fixture.lastCall(), false);
                    var requestId =
                            buffered.headers().firstValue("x-clever-request-id").orElseThrow();
                    assertThat(usage.diagnostics(team, requestId)).hasSize(1);
                    assertThat(usage.diagnostics(team, requestId).getFirst().totalTokens())
                            .isEqualTo(5L);

                    String streaming =
                            """
                        {"model":"tools","stream":true,"stream_options":{"include_usage":true},"messages":[
                          {"role":"user","content":"look up record 3"},%s],
                         "functions":[%s],"function_call":"auto"}
                        """
                                    .formatted(history, declaration);
                    var streamed = gateway.post(completions, bearer, streaming);
                    assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
                    var events = new java.util.ArrayList<ObjectNode>();
                    for (String line : streamed.body().split("\\R")) {
                        if (line.startsWith("data:") && !line.contains("[DONE]")) {
                            events.add(json(line.substring("data:".length()).trim()));
                        }
                    }
                    assertThat(events).isNotEmpty();
                    assertThat(events.stream()
                                    .flatMap(event -> java.util.stream.StreamSupport.stream(
                                            event.path("choices").spliterator(), false)))
                            .anySatisfy(choice -> {
                                assertThat(choice.path("finish_reason").textValue())
                                        .isEqualTo("function_call");
                                assertThat(choice.at("/delta/function_call/name")
                                                .textValue())
                                        .isEqualTo("lookup");
                                assertThat(json(choice.at("/delta/function_call/arguments")
                                                        .textValue())
                                                .path("id")
                                                .intValue())
                                        .isEqualTo(3);
                                assertThat(choice.path("delta").has("tool_calls"))
                                        .isFalse();
                            });
                    assertThat(streamed.body()).contains("data: [DONE]").doesNotContain("\"content\":\"你好\"");
                    assertThat(events.stream()
                                    .filter(event -> event.path("usage").isObject())
                                    .map(event -> event.path("usage")
                                            .path("total_tokens")
                                            .intValue()))
                            .containsExactly(5);
                    var streamedRequestId =
                            streamed.headers().firstValue("x-clever-request-id").orElseThrow();
                    assertThat(settled(usage, team, streamedRequestId).totalTokens())
                            .isEqualTo(5L);
                    assertToolRequest(fixture.lastCall(), true);
                    assertThat(fixture.calls.stream()
                                    .filter(sent -> !"/token".equals(sent.path()))
                                    .map(Call::path))
                            .containsExactly(
                                    MODEL_PATH + TOOL_MODEL + ":generateContent",
                                    MODEL_PATH + TOOL_MODEL + ":streamGenerateContent?alt=sse");

                    String undeclared = valid.replace("lookup", "notDeclaredByModel");
                    var undeclaredReply = gateway.post(completions, bearer, undeclared);
                    assertThat(undeclaredReply.statusCode())
                            .as(undeclaredReply.body())
                            .isEqualTo(502);
                    assertThat(undeclaredReply.body()).doesNotContain("lookup").doesNotContain("{\"id\":3}");

                    // A buffered partialArgs fragment must not be projected as a legacy call.
                    fixture.toolBuffered =
                            """
                        {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"lookup","partialArgs":[{"stringValue":"PRIVATE-GEMINI-FRAGMENT"}]}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}
                        """;
                    var partial = gateway.post(completions, bearer, valid);
                    fixture.toolBuffered = null;

                    // A streamed functionCall marked willContinue is a fragment, not a complete call.
                    fixture.toolStream =
                            """
                        data: {"candidates":[{"content":{"role":"model","parts":[{"text":"ordinary visible text"}]}}]}

                        data: {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"lookup","args":{"secret":"PRIVATE-GEMINI-STREAM"},"willContinue":true}}]}}]}

                        data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}

                        """;
                    long beforeStream = fixture.calls.stream()
                            .filter(sent -> !"/token".equals(sent.path()))
                            .count();
                    var fragmented = gateway.post(completions, bearer, streaming);
                    assertThat(fragmented.statusCode()).as(fragmented.body()).isEqualTo(200);
                    assertThat(fragmented.body())
                            .contains("ordinary visible text", "upstream_error")
                            .doesNotContain("lookup", "arguments", "PRIVATE-GEMINI-STREAM", "[DONE]");
                    assertThat(fixture.calls.stream()
                                    .filter(sent -> !"/token".equals(sent.path()))
                                    .count())
                            .isEqualTo(beforeStream + 1);
                    var fragmentedAttempt = settled(
                            usage,
                            team,
                            fragmented
                                    .headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow());
                    assertThat(fragmentedAttempt.outcome()).isEqualTo("UPSTREAM_ERROR");
                    assertThat(fragmentedAttempt.usageState()).isEqualTo("incomplete");
                    fixture.toolStream = null;

                    assertThat(partial.statusCode()).as(partial.body()).isEqualTo(502);
                    assertThat(partial.body()).doesNotContain("lookup").doesNotContain("PRIVATE-GEMINI-FRAGMENT");
                });
    }

    private static void verifyLegacyClaude(
            Fixture fixture,
            NettyHttp1TestServer gateway,
            String bearer,
            JdbcLlmUsageStore usage,
            String team,
            String valid,
            boolean guarded)
            throws Exception {
        String path = "/v1/chat/completions";
        var remote = json(valid);
        ((ObjectNode) remote.at("/messages/0"))
                .putArray("content")
                .addObject()
                .put("type", "image_url")
                .putObject("image_url")
                .put("url", "https://example.org/pic.png");
        for (String invalid : List.of(
                remote.toString(),
                json(valid).put("n", 2).toString(),
                json(valid).put("temperature", 1.2).toString(),
                json(valid).put("parallel_tool_calls", false).toString())) {
            assertThat(gateway.post(path, bearer, invalid).statusCode()).isEqualTo(400);
        }
        if (guarded) {
            var blockedHistory = json(valid);
            ((ObjectNode) blockedHistory.at("/messages/1/function_call"))
                    .put("arguments", "{\"id\":\"\\u0062locked\"}");
            var refused = gateway.post(path, bearer, blockedHistory.toString());
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
            assertThat(refused.body()).contains("guardrail_blocked").doesNotContain("62locked");
        }
        assertThat(fixture.calls).isEmpty();

        fixture.claudeReply =
                """
                {"type":"message","id":"msg1","role":"assistant","model":"private-claude","stop_reason":"tool_use",
                 "content":[{"type":"tool_use","id":"toolu_new","name":"lookup","input":{"id":3}}],
                 "usage":{"input_tokens":10,"output_tokens":3}}
                """;
        var named = json(valid);
        named.putObject("function_call").put("name", "lookup");
        var response = gateway.post(path, bearer, named.toString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        var result = json(response.body());
        assertThat(result.path("model").textValue()).isEqualTo("tools");
        assertThat(result.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
        assertThat(result.at("/choices/0/message/function_call/name").textValue())
                .isEqualTo("lookup");
        assertThat(result.at("/choices/0/message/function_call/arguments").textValue())
                .isEqualTo("{\"id\":3}");
        assertThat(result.at("/choices/0/message").has("tool_calls")).isFalse();
        assertLegacyClaudeWire(fixture.lastCall());
        var attempts = usage.diagnostics(
                team, response.headers().firstValue("x-clever-request-id").orElseThrow());
        assertThat(attempts).hasSize(1);
        assertThat(attempts.getFirst().totalTokens()).isEqualTo(13L);

        if (!guarded) {
            fixture.retryClaude.set(true);
            var retried = gateway.post(path, bearer, valid);
            assertThat(retried.statusCode()).as(retried.body()).isEqualTo(200);
            assertThat(json(retried.body())
                            .at("/choices/0/message/function_call/name")
                            .textValue())
                    .isEqualTo("lookup");
            var retries = usage.diagnostics(
                    team, retried.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(retries).hasSize(2);
            assertThat(retries.stream().filter(a -> "SUCCESS".equals(a.outcome())))
                    .hasSize(1);
        }

        fixture.claudeStream =
                """
                data: {"type":"message_start","message":{"type":"message","id":"msg1","role":"assistant","model":"private-claude","content":[],"usage":{"input_tokens":10,"output_tokens":0}}}

                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"new","name":"lookup","input":{}}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"id\\":"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"3}"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":3}}

                data: {"type":"message_stop"}

                """;
        var stream = json(valid).put("stream", true);
        stream.putObject("stream_options").put("include_usage", true);
        var streamed = gateway.post(path, bearer, stream.toString());
        assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
        assertThat(streamed.body())
                .contains(
                        "data: [DONE]",
                        "\"finish_reason\":\"function_call\"",
                        "\"arguments\":\"{\\\"id\\\":3}\"",
                        "\"total_tokens\":13",
                        "\"name\":\"lookup\"")
                .doesNotContain("private-claude", "tool_calls", "input_json_delta", "\"error\"");
        assertThat(fixture.lastCall().path())
                .isEqualTo(BASE_PATH + ANTHROPIC_PATH + CLAUDE_MODEL + ":streamRawPredict");
        var upstream = json(fixture.lastCall().body());
        assertThat(upstream.path("stream").booleanValue()).isTrue();
        assertThat(upstream.has("stream_options")).isFalse();
        assertThat(upstream.at("/tool_choice/type").textValue()).isEqualTo("auto");
        var streamUsage = settled(
                usage,
                team,
                streamed.headers().firstValue("x-clever-request-id").orElseThrow());
        assertThat(streamUsage.totalTokens()).isEqualTo(13L);

        var undeclared = gateway.post(path, bearer, valid.replace("lookup", "other"));
        assertThat(undeclared.statusCode()).isEqualTo(502);
        assertThat(undeclared.body()).doesNotContain("lookup", "private-claude");
        var multiple = json(fixture.claudeReply);
        multiple.withArray("content")
                .addObject()
                .put("type", "tool_use")
                .put("name", "lookup")
                .put("id", "second")
                .putObject("input")
                .put("id", 4);
        String original = fixture.claudeReply;
        fixture.claudeReply = multiple.toString();
        var ambiguous = gateway.post(path, bearer, valid);
        assertThat(ambiguous.statusCode()).as(ambiguous.body()).isEqualTo(502);
        assertThat(ambiguous.body()).doesNotContain("lookup", "second");

        String fullStream = fixture.claudeStream;
        if (guarded) {
            fixture.claudeReply = original.replace("\"id\":3", "\"id\":\"blocked\"");
            var blocked = gateway.post(path, bearer, valid);
            assertThat(blocked.statusCode()).as(blocked.body()).isEqualTo(422);
            assertThat(blocked.body()).contains("guardrail_blocked").doesNotContain("arguments");
            fixture.claudeStream = fullStream.replace("3}\"}}", "\\\"blocked\\\"}\"}}");
            var blockedStream = gateway.post(path, bearer, stream.toString());
            assertThat(blockedStream.statusCode()).isEqualTo(200);
            assertThat(blockedStream.body()).contains("guardrail_blocked").doesNotContain("arguments", "[DONE]");
        }
        fixture.claudeStream = fullStream.substring(0, fullStream.indexOf("data: {\"type\":\"content_block_stop\""));
        var truncated = gateway.post(path, bearer, stream.toString());
        assertThat(truncated.statusCode()).isEqualTo(200);
        assertThat(truncated.body())
                .contains(guarded ? "guardrail_unavailable" : "upstream_error")
                .doesNotContain("lookup", "arguments", "function_call", "[DONE]");
        var failed = settled(
                usage,
                team,
                truncated.headers().firstValue("x-clever-request-id").orElseThrow());
        assertThat(failed.outcome()).isEqualTo("UPSTREAM_ERROR");
        assertThat(fixture.calls.stream().filter(c -> !"/token".equals(c.path())))
                .hasSize(7);
    }

    private static void assertLegacyClaudeWire(Call sent) {
        assertThat(sent.path()).isEqualTo(BASE_PATH + ANTHROPIC_PATH + CLAUDE_MODEL + ":rawPredict");
        assertThat(sent.authorization()).startsWith("Bearer fixture-token-");
        assertThat(sent.beta()).isNull();
        var body = json(sent.body());
        assertThat(body.path("anthropic_version").textValue()).isEqualTo("vertex-2023-10-16");
        assertThat(body.propertyNames()).doesNotContain("model", "functions", "function_call", "parallel_tool_calls");
        assertThat(body.at("/tools/0/name").textValue()).isEqualTo("lookup");
        assertThat(body.at("/tools/0/input_schema/properties/id/type").textValue())
                .isEqualTo("integer");
        assertThat(body.at("/tool_choice/type").textValue()).isEqualTo("tool");
        assertThat(body.at("/tool_choice/name").textValue()).isEqualTo("lookup");
        assertThat(body.at("/tool_choice/disable_parallel_tool_use").booleanValue())
                .isTrue();
        var call = body.at("/messages/1/content/0");
        assertThat(call.path("type").textValue()).isEqualTo("tool_use");
        assertThat(call.path("id").textValue()).isNotBlank();
        assertThat(call.at("/input/id").intValue()).isEqualTo(1);
        var toolResult = body.at("/messages/2/content/0");
        assertThat(toolResult.path("type").textValue()).isEqualTo("tool_result");
        assertThat(toolResult.path("tool_use_id")).isEqualTo(call.get("id"));
        assertThat(toolResult.at("/content/0/text").textValue()).isEqualTo("record 1");
    }

    private static void assertToolRequest(Call call, boolean stream) {
        assertThat(call.path())
                .contains(TOOL_MODEL)
                .endsWith(stream ? ":streamGenerateContent?alt=sse" : ":generateContent");
        assertThat(call.authorization()).startsWith("Bearer fixture-token-");
        assertThat(call.beta()).isNull();
        var wire = json(call.body());
        assertThat(wire.has("anthropic_version")).isFalse();
        var declarations = wire.at("/tools/0/functionDeclarations");
        assertThat(declarations.isArray()).isTrue();
        assertThat(declarations.size()).isEqualTo(1);
        assertThat(declarations.at("/0/name").textValue()).isEqualTo("lookup");
        assertThat(declarations.at("/0/parametersJsonSchema/properties/id/type").textValue())
                .isEqualTo("integer");
        var contents = wire.path("contents");
        assertThat(contents.isArray()).isTrue();
        assertThat(contents.size()).isEqualTo(3);
        assertThat(contents.at("/0/role").textValue()).isEqualTo("user");
        assertThat(contents.at("/0/parts/0/text").textValue()).isEqualTo("look up record 3");
        assertThat(contents.at("/1/role").textValue()).isEqualTo("model");
        assertThat(contents.at("/1/parts/0/functionCall/name").textValue()).isEqualTo("lookup");
        assertThat(contents.at("/1/parts/0/functionCall/args/id").intValue()).isEqualTo(1);
        assertThat(contents.at("/2/role").textValue()).isEqualTo("user");
        var response = contents.at("/2/parts/0/functionResponse");
        assertThat(response.path("name").textValue()).isEqualTo("lookup");
        assertThat(contents.at("/2/parts/0/functionResponse/response/output").textValue())
                .isEqualTo("record 1");
        assertThat(wire.has("stream")).isFalse();
        assertThat(wire.has("stream_options")).isFalse();
        assertThat(wire.path("generationConfig").has("streamOptions")).isFalse();
    }

    private static void assertClaudeRequest(Call call, boolean stream) {
        assertThat(call.path())
                .endsWith(ANTHROPIC_PATH + CLAUDE_MODEL + (stream ? ":streamRawPredict" : ":rawPredict"));
        assertThat(call.authorization()).startsWith("Bearer fixture-token-");
        assertThat(call.beta()).isEqualTo("interleaved-thinking-2025-05-14");
        var wire = json(call.body());
        assertThat(wire.path("anthropic_version").textValue()).isEqualTo("vertex-2023-10-16");
        assertThat(wire.path("stream").booleanValue()).isEqualTo(stream);
        assertThat(wire.has("model")).isFalse();
        assertThat(wire.at("/thinking/budget_tokens").intValue()).isEqualTo(1024);
        assertThat(wire.at("/messages/1/content/0/signature").textValue()).isEqualTo("previous-signature");
        assertThat(wire.at("/messages/2/content/0/tool_use_id").textValue()).isEqualTo("toolu_before");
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

    private record Call(String path, String authorization, String beta, String body) {}

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger tokens = new AtomicInteger();
        private volatile boolean mixedTokenError;
        final ConcurrentLinkedQueue<Call> calls = new ConcurrentLinkedQueue<>();
        final CountDownLatch countEntered = new CountDownLatch(1);
        volatile CountDownLatch countBlock;
        final AtomicBoolean retryClaude = new AtomicBoolean();
        volatile String claudeReply = CLAUDE_REPLY;
        volatile String claudeStream = CLAUDE_STREAM;
        volatile String toolBuffered;
        volatile String toolStream;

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
                        exchange.getRequestHeaders().getFirst("anthropic-beta"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                if ("/token".equals(target)) {
                    int attempt = tokens.incrementAndGet();
                    var token = JSON.createObjectNode()
                            .put("access_token", "fixture-token-" + attempt)
                            .put("token_type", "Bearer")
                            .put("expires_in", attempt == 1 ? 1 : 90);
                    if (mixedTokenError) token.put("error", "private-denial");
                    reply(exchange, "application/json; charset=utf-8", token.toString());
                } else if (target.endsWith(ANTHROPIC_PATH + "count-tokens:rawPredict")) {
                    countEntered.countDown();
                    if (countBlock != null) {
                        try {
                            if (!countBlock.await(3, TimeUnit.SECONDS))
                                throw new IOException("Count fixture timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                    }
                    reply(exchange, "application/json", "{\"input_tokens\":37}");
                } else if (target.endsWith(":streamRawPredict")) {
                    reply(exchange, "text/event-stream", claudeStream);
                } else if (target.endsWith(":rawPredict")) {
                    if (retryClaude.getAndSet(false)) {
                        exchange.sendResponseHeaders(429, -1);
                        return;
                    }
                    reply(exchange, "application/json", claudeReply);
                } else if (target.endsWith(":predict")) {
                    reply(
                            exchange,
                            "application/json",
                            """
                            {"predictions":[{"embeddings":{"statistics":{"truncated":false,"token_count":2},"values":[1,2]}}]}
                            """);
                } else if (target.contains(TOOL_MODEL) && target.endsWith(":streamGenerateContent?alt=sse")) {
                    reply(
                            exchange,
                            "text/event-stream",
                            toolStream != null
                                    ? toolStream
                                    : """
                            data: {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"lookup","args":{"id":3}}}]}}]}

                            data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}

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
                            toolBuffered != null
                                    ? toolBuffered
                                    : """
                            {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"lookup","args":{"id":3}}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}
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
