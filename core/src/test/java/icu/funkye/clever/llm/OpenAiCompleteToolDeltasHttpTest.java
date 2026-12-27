package icu.funkye.clever.llm;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.StreamUsageAssertions.settled;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class OpenAiCompleteToolDeltasHttpTest {
    private static final String KEY = "CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS";
    private static final String CHAT = "/v1/chat/completions";
    private static final String REQUEST =
            """
            {"model":"plain","stream":true,"stream_options":{"include_usage":true},
             "messages":[{"role":"user","content":"look up two cities"}],
             "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]}
            """;

    @Test
    void projectsTwoWholeCallsAsTwoOrderedSlotsAndChargesOnce() throws Exception {
        try (var f = new Fixture()) {
            f.reply.set(stream("Kyoto", "Lyon", "stop"));
            var wire = f.post(CHAT, REQUEST, "SUCCESS");
            assertThat(wire)
                    .contains("\"model\":\"plain\"", "\"finish_reason\":\"tool_calls\"", "[DONE]")
                    .doesNotContain("upstream_error", "gpt-private", "\"finish_reason\":\"stop\"");
            var slots = new TreeMap<Integer, String>();
            for (String line : wire.split("\n")) {
                if (!line.startsWith("data: ") || line.endsWith("[DONE]")) continue;
                for (var call : JSON.readTree(line.substring(6)).at("/choices/0/delta/tool_calls")) {
                    int index = call.path("index").asInt(-1);
                    assertThat(call.path("id").asText()).isEqualTo("call_" + index);
                    assertThat(call.at("/function/name").asText()).isEqualTo("lookup");
                    assertThat(slots.put(index, call.at("/function/arguments").asText()))
                            .isNull();
                }
            }
            assertThat(slots)
                    .containsExactly(Map.entry(0, "{\"city\":\"Kyoto\"}"), Map.entry(1, "{\"city\":\"Lyon\"}"));
            assertThat(f.calls).hasValue(1);
        }
    }

    @Test
    void leavesStrictModeOnUnlessStartupExplicitlyEnablesCompleteDeltas() throws Exception {
        assertThat(OpenAiChatAdapter.completeToolDeltas(Map.of())).isFalse();
        assertThat(OpenAiChatAdapter.completeToolDeltas(Map.of(KEY, " "))).isFalse();
        assertThat(OpenAiChatAdapter.completeToolDeltas(Map.of(KEY, "FALSE"))).isFalse();
        assertThat(OpenAiChatAdapter.completeToolDeltas(Map.of(KEY, "TRUE"))).isTrue();
        assertThatThrownBy(() -> OpenAiChatAdapter.completeToolDeltas(Map.of(KEY, "private-setting")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(KEY + " must be true or false")
                .hasNoCause();
        try (var f = new Fixture(Map.of())) {
            f.reply.set(stream("Kyoto", "Lyon", "tool_calls"));
            var wire = f.post(CHAT, REQUEST, "UPSTREAM_ERROR", 502);
            assertThat(wire).contains("upstream_error").doesNotContain("call_0", "Kyoto");
            f.reply.set(indexed("tool_calls"));
            assertThat(f.post(CHAT, REQUEST, "SUCCESS")).contains("call_0", "call_1", "[DONE]");
            assertThat(f.calls).hasValue(2);
        }
    }

    @Test
    void leavesAzureAndLegacyCallsStrictWhenCompleteDeltasAreEnabled() throws Exception {
        try (var f = new Fixture()) {
            f.reply.set(stream("Kyoto", "Lyon", "tool_calls"));
            assertThat(f.post(CHAT, REQUEST.replace("\"plain\"", "\"azure\""), "UPSTREAM_ERROR", 502))
                    .contains("upstream_error")
                    .doesNotContain("Kyoto", "call_0");
            assertThat(f.azureCalls).hasValue(1);
            String legacy =
                    """
                    {"model":"plain","stream":true,"messages":[{"role":"user","content":"lookup"}],
                     "functions":[{"name":"lookup","parameters":{"type":"object"}}]}
                    """;
            assertThat(f.post(CHAT, legacy, "UPSTREAM_ERROR", 502))
                    .contains("upstream_error")
                    .doesNotContain("Kyoto", "call_0");
            f.reply.set(indexed("tool_calls"));
            assertThat(f.post(CHAT, REQUEST.replace("\"plain\"", "\"azure\""), "SUCCESS"))
                    .contains("call_0", "call_1", "[DONE]");
            assertThat(f.azureCalls).hasValue(2);
            assertThat(f.calls).hasValue(3);
        }
    }

    @Test
    void keepsIndexedAndUnindexedModeDistinctAndDoesNotReplayBrokenStreams() throws Exception {
        try (var f = new Fixture()) {
            f.reply.set(indexed("tool_calls"));
            assertThat(f.post(CHAT, REQUEST, "SUCCESS")).contains("call_0", "call_1", "[DONE]");
            f.reply.set(indexed("stop"));
            assertThat(f.post(CHAT, REQUEST, "UPSTREAM_ERROR"))
                    .contains("upstream_error")
                    .doesNotContain("[DONE]");
            f.reply.set(stream("Kyoto", "Lyon", "stop").replace("\"id\":\"call_1\"", "\"index\":1,\"id\":\"call_1\""));
            assertThat(f.post(CHAT, REQUEST, "UPSTREAM_ERROR"))
                    .contains("call_0", "upstream_error")
                    .doesNotContain("call_1", "Lyon", "[DONE]");
            f.reply.set(stream("Kyoto", "Lyon", "tool_calls").replace("call_1", "call_0"));
            assertThat(f.post(CHAT, REQUEST, "UPSTREAM_ERROR"))
                    .contains("call_0", "upstream_error")
                    .doesNotContain("Lyon", "[DONE]");
            f.reply.set(stream("Kyoto", "Lyon", "tool_calls"));
            assertThat(f.post(
                            CHAT,
                            REQUEST.replace("\"stream\":true", "\"stream\":true,\"parallel_tool_calls\":false"),
                            "UPSTREAM_ERROR"))
                    .contains("call_0", "upstream_error")
                    .doesNotContain("call_1", "Lyon", "[DONE]");
            assertThat(f.calls).hasValue(5);
        }
    }

    @Test
    void checksEscapedOutputBeforeReleasingEitherCallWithoutReplayingOrChargingTwice() throws Exception {
        try (var f = new Fixture()) {
            f.reply.set(stream("Kyoto", "\\u0062locked", "stop"));
            String wire = f.post(CHAT, REQUEST.replace("\"plain\"", "\"checked\""), "SUCCESS");
            assertThat(wire)
                    .contains("guardrail_blocked")
                    .doesNotContain("call_0", "call_1", "Kyoto", "62locked", "tool_calls", "[DONE]");
            assertThat(f.calls).hasValue(1);
        }
    }

    @Test
    void translatesTheSameTwoCallsIntoMessagesResponsesAndGemini() throws Exception {
        try (var f = new Fixture()) {
            f.reply.set(stream("Kyoto", "Lyon", "stop"));
            String messages = f.post(
                    "/v1/messages",
                    """
                    {"model":"plain","max_tokens":120,"stream":true,
                     "messages":[{"role":"user","content":"look up two cities"}],
                     "tools":[{"name":"lookup","input_schema":{"type":"object"}}]}
                    """,
                    "SUCCESS");
            var starts = events(messages, "content_block_start");
            assertThat(starts)
                    .extracting(item -> item.at("/content_block/id").stringValue(null))
                    .containsExactly("call_0", "call_1");
            assertThat(events(messages, "content_block_delta"))
                    .extracting(item -> item.at("/delta/partial_json").stringValue(null))
                    .containsExactly("{\"city\":\"Kyoto\"}", "{\"city\":\"Lyon\"}");
            assertThat(events(messages, "message_delta")
                            .getFirst()
                            .at("/delta/stop_reason")
                            .stringValue(null))
                    .isEqualTo("tool_use");
            assertThat(events(messages, "message_stop")).hasSize(1);
            String responses = f.post(
                    "/v1/responses",
                    """
                    {"model":"responses","store":false,"input":"look up two cities","stream":true,
                     "tools":[{"type":"function","name":"lookup","parameters":{"type":"object"}}]}
                    """,
                    "SUCCESS");
            var done = events(responses, "response.output_item.done");
            assertThat(done)
                    .extracting(item -> item.at("/item/call_id").stringValue(null))
                    .containsExactly("call_0", "call_1");
            assertThat(done)
                    .extracting(item -> item.at("/item/arguments").stringValue(null))
                    .containsExactly("{\"city\":\"Kyoto\"}", "{\"city\":\"Lyon\"}");
            assertThat(events(responses, "response.completed")
                            .getFirst()
                            .at("/response/output")
                            .size())
                    .isEqualTo(2);
            String gemini = f.post(
                    "/v1beta/models/gemini:streamGenerateContent?alt=sse",
                    """
                    {"contents":[{"role":"user","parts":[{"text":"look up two cities"}]}],
                     "tools":[{"functionDeclarations":[{"name":"lookup","parametersJsonSchema":{"type":"object"}}]}]}
                    """,
                    "SUCCESS");
            var candidate = events(gemini, null).stream()
                    .filter(event -> event.has("candidates"))
                    .findFirst()
                    .orElseThrow()
                    .at("/candidates/0");
            assertThat(candidate.path("finishReason").stringValue(null)).isEqualTo("STOP");
            var parts = candidate.at("/content/parts");
            for (int i = 0; i < 2; i++) {
                var call = parts.get(i).path("functionCall");
                assertThat(call.path("id").stringValue(null)).isEqualTo("call_" + i);
                assertThat(call.at("/args/city").stringValue(null)).isEqualTo(i == 0 ? "Kyoto" : "Lyon");
            }
            assertThat(f.calls).hasValue(3);
        }
    }

    private static List<JsonNode> events(String wire, String type) {
        return wire.lines()
                .filter(line -> line.startsWith("data: ") && !line.endsWith("[DONE]"))
                .map(line -> JSON.readTree(line.substring(6)))
                .filter(item -> type == null || type.equals(item.path("type").stringValue(null)))
                .toList();
    }

    private static String indexed(String terminal) {
        return stream("Kyoto", "Lyon", terminal)
                .replace("\"id\":\"call_0\"", "\"index\":0,\"id\":\"call_0\"")
                .replace("\"id\":\"call_1\"", "\"index\":1,\"id\":\"call_1\"");
    }

    private static String stream(String a, String b, String terminal) {
        StringBuilder frames = new StringBuilder();
        int index = 0;
        for (String city : List.of(a, b)) {
            var delta = JSON.createObjectNode();
            delta.putArray("tool_calls")
                    .addObject()
                    .put("id", "call_" + index++)
                    .put("type", "function")
                    .putObject("function")
                    .put("name", "lookup")
                    .put("arguments", "{\"city\":\"" + city + "\"}");
            frames.append(chunk(delta, null));
        }
        return frames + chunk(JSON.createObjectNode(), terminal)
                + """
                data: {"object":"chat.completion.chunk","model":"gpt-private","created":4,"id":"chatcmpl-1","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":5,"total_tokens":8}}

                data: [DONE]

                """;
    }

    private static String chunk(ObjectNode delta, String finish) {
        var frame = JSON.createObjectNode()
                .put("object", "chat.completion.chunk")
                .put("model", "gpt-private")
                .put("created", 4)
                .put("id", "chatcmpl-1");
        frame.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", finish)
                .set("delta", delta);
        return "data: " + frame + "\n\n";
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer provider;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger azureCalls = new AtomicInteger();
        final AtomicReference<String> reply = new AtomicReference<>();
        final HikariDataSource db;
        final ApacheLlmTransport transport;
        final OpenAiChatAdapter adapter;
        final NettyHttp1TestServer gateway;
        final String team;
        final String token;

        Fixture() throws Exception {
            this(Map.of(KEY, "true"));
        }

        Fixture(Map<String, String> settings) throws Exception {
            provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            provider.createContext("/", exchange -> {
                try (exchange) {
                    calls.incrementAndGet();
                    var body = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                    String path = exchange.getRequestURI().getPath();
                    boolean azure = "/openai/v1/chat/completions".equals(path);
                    boolean authorized = azure
                            ? "fixture-key".equals(exchange.getRequestHeaders().getFirst("api-key"))
                            : "/v1/chat/completions".equals(path)
                                    && "Bearer fixture-key"
                                            .equals(exchange.getRequestHeaders().getFirst("Authorization"));
                    if (!authorized
                            || !"gpt-private".equals(body.path("model").stringValue(null))
                            || !body.path("stream").asBoolean(false)) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    if (azure) azureCalls.incrementAndGet();
                    var data = reply.get().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                }
            });
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setMaximumPoolSize(4);
            db = new HikariDataSource(config);
            var timeout = Duration.ofSeconds(5);
            transport = new ApacheLlmTransport(2, timeout);
            adapter = new OpenAiChatAdapter(
                    transport,
                    timeout,
                    65536,
                    65536,
                    PlatformRuntimeMetrics.disabled(),
                    new JdbcLlmUsageStore(db),
                    new AzureOpenAi(transport),
                    settings);
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("tool-owner", null, null, "hash", false, List.of());
            team = identities.createTeam("tool-team", "", owner.id(), List.of()).id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var origin = "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
            var upstream = new LlmRegistry.Provider(id(), team, "test", origin, "openai", true, true, 0);
            registry.createProvider(upstream, "fixture-key");
            var plain = model(registry, upstream, "plain", LlmRegistry.Capability.CHAT);
            var checked = model(registry, upstream, "checked", LlmRegistry.Capability.CHAT);
            var gemini = model(registry, upstream, "gemini", LlmRegistry.Capability.GEMINI_GENERATE);
            var responses = model(registry, upstream, "responses", LlmRegistry.Capability.RESPONSES_BRIDGE);
            var azure = new LlmRegistry.Provider(
                    id(),
                    team,
                    "azure-provider",
                    "http://127.0.0.1:" + provider.getAddress().getPort() + "?api-version=v1",
                    AzureOpenAi.ADAPTER,
                    true,
                    true,
                    0);
            registry.createProvider(azure, "fixture-key");
            var deployment = model(registry, azure, "azure", LlmRegistry.Capability.CHAT);
            var bindings = LlmGuardrailBindings.parse(
                    """
                    {"definitions":[{"id":"check","local":{"mode":"enforce",
                      "rules":[{"direction":"output","action":"block","literal":"blocked"}]}}],
                     "bindings":[{"guardrail_id":"check","scope":"model","scope_id":"%s"}]}
                    """
                            .formatted(checked.id()));
            var jwt = new LocalJwtService(Optional.of("complete-tools-loopback-signing-key-long-enough"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            long now = Instant.now().getEpochSecond();
            var bearer = new ApiTokenRecord(
                    id(), owner.id(), "client", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(bearer, Set.of(plain.id(), checked.id(), gemini.id(), responses.id(), deployment.id()));
            token = jwt.issueApiToken(bearer);
            var router = new Router();
            new OpenAiApi(
                            new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                            adapter,
                            65536,
                            65536,
                            cipher,
                            TelemetryTracer.disabled(),
                            new LlmChatGuardrails(null, bindings))
                    .register(router);
            gateway = new NettyHttp1TestServer(router);
            provider.start();
        }

        private LlmRegistry.Model model(
                JdbcLlmRegistry registry,
                LlmRegistry.Provider upstream,
                String alias,
                LlmRegistry.Capability capability)
                throws SQLException {
            var model = new LlmRegistry.Model(id(), team, alias, upstream.id(), "gpt-private", true, 0, capability);
            registry.createModel(model);
            return model;
        }

        String post(String path, String body, String outcome) throws Exception {
            return post(path, body, outcome, 200);
        }

        String post(String path, String body, String outcome, int status) throws Exception {
            var response = gateway.post(path, token, body);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
            var usage = settled(
                    adapter.usageStore(),
                    team,
                    response.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(usage.outcome()).as(response.body()).isEqualTo(outcome);
            if ("SUCCESS".equals(outcome)) {
                assertThat(usage.inputTokens()).isEqualTo(3L);
                assertThat(usage.outputTokens()).isEqualTo(5L);
                assertThat(usage.usageState()).isEqualTo("provider_reported");
            }
            return response.body();
        }

        @Override
        public void close() throws Exception {
            try (db;
                    transport;
                    adapter;
                    gateway) {
                provider.stop(0);
            }
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
