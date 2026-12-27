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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static icu.funkye.clever.llm.LlmRegistry.Capability.CHAT;
import static icu.funkye.clever.llm.LlmRegistry.Capability.COMPLETIONS;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class LlmProtocolMatrixHttpTest {
    private static final String COUNT = "/v1/messages/count_tokens";
    private static final String LEGACY = "/v1/completions";
    private static final String CHOICES =
            """
            {"id":"cmpl-test","object":"text_completion","created":7,"model":"vendor-text",
             "choices":[{"index":1,"text":"second","finish_reason":"length"},
                        {"index":0,"text":"first","finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
            """;
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    @Test
    void checksTheRequestedAliasBeforeTokenCountingOrGeneration() throws Exception {
        try (var fixture = new LlmScreeningWireTest.Fixture()) {
            fixture.reply = sent -> "claude".equals(sent.json().path("model").textValue())
                            || "text".equals(sent.json().path("model").textValue())
                    ? "{\"decision\":\"block\"}"
                    : "{\"decision\":\"allow\"}";
            var bindings = protocolBindings("enforce", false);
            exercise(
                    new LlmChatGuardrails(fixture.inspector, LlmGuardrailBindings.parse(bindings)),
                    (gateway, token, usage, team) -> {
                        for (String path : List.of(COUNT, "/v1/messages", LEGACY)) {
                            String body = path.equals(LEGACY)
                                    ? "{\"model\":\"text\",\"prompt\":\"private input\"}"
                                    : "{\"model\":\"claude\",\"messages\":[{\"role\":\"user\",\"content\":\"private input\"}]"
                                            + (path.equals(COUNT) ? "}" : ",\"max_tokens\":32}");
                            assertThat(gateway.post(path, null, body).statusCode())
                                    .isEqualTo(401);
                            var denied = gateway.post(path, token, body);
                            assertThat(denied.statusCode())
                                    .as("%s %s", path, denied.body())
                                    .isEqualTo(422);
                            assertThat(denied.body())
                                    .doesNotContain("private input", "service-credential", "key-anthropic");
                        }
                        assertThat(calls).isEmpty();
                        assertThat(fixture.sent).hasSize(3);
                        var approved = gateway.post(
                                COUNT,
                                token,
                                "{\"model\":\"open\",\"messages\":[{\"role\":\"user\",\"content\":\"private input\"}]}");
                        assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
                        assertThat(calls).hasSize(1);
                        assertThat(calls.getFirst().body().path("model").asText())
                                .isEqualTo("vendor-claude");
                        assertThat(fixture.sent).hasSize(4).allSatisfy(call -> {
                            assertThat(call.json().path("direction").asText()).isEqualTo("input");
                            assertThat(call.auth()).isEqualTo("Bearer service-credential");
                            assertThat(call.body())
                                    .doesNotContain("vendor-claude", "key-anthropic", "vendor-text", token);
                        });
                        assertThat(fixture.sent.getLast().json().path("model").asText())
                                .isEqualTo("open");
                    });
        }
    }

    private static String protocolBindings(String mode, boolean outputFailOpen) {
        var external = LlmScreeningServiceTest.policy("custom")
                .put("include_model", true)
                .put("mode", mode)
                .put("fail_open", false)
                .put("output_fail_open", outputFailOpen)
                .put("credential", "service-credential");
        var catalog = JSON.createObjectNode();
        catalog.putArray("definitions").addObject().put("id", "external").set("external", external);
        var bindings = catalog.putArray("bindings");
        for (String surface : List.of("messages", "responses", "completions"))
            bindings.addObject()
                    .put("guardrail_id", "external")
                    .put("scope", "deployment")
                    .put("surface", surface);
        return catalog.toString();
    }

    @Test
    @Timeout(60)
    void provesWholeStreamJudgmentOnNativeAndBridgedEndpoints() throws Exception {
        for (var policy : List.of("enforce", "monitor", "output-open")) {
            try (var fixture = new LlmScreeningWireTest.Fixture()) {
                var next = new java.util.concurrent.atomic.AtomicReference<>("allow");
                fixture.reply =
                        sent -> "input".equals(sent.json().path("direction").asText())
                                ? "{\"decision\":\"allow\"}"
                                : "{\"decision\":\"" + next.get() + "\"}";
                boolean monitor = "monitor".equals(policy);
                var bindings = LlmGuardrailBindings.parse(
                        protocolBindings(monitor ? "monitor" : "enforce", "output-open".equals(policy)));
                exercise(new LlmChatGuardrails(fixture.inspector, bindings), (gateway, token, usage, team) -> {
                    for (String alias : List.of("claude", "chat", "native", "bridge")) {
                        boolean messages = alias.equals("claude") || alias.equals("chat");
                        String path = messages ? "/v1/messages" : "/v1/responses";
                        String body = messages
                                ? "{\"model\":\"" + alias
                                        + "\",\"stream\":true,\"max_tokens\":32,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}"
                                : "{\"model\":\"" + alias + "\",\"stream\":true,\"input\":\"hello\"}";
                        for (String decision : List.of("allow", "block", "unknown")) {
                            calls.clear();
                            fixture.sent.clear();
                            next.set(decision);
                            var reply = gateway.post(path, token, body);
                            String detail = policy + " " + alias + " " + decision;
                            assertThat(calls).as(detail).hasSize(1);
                            if (monitor) {
                                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
                                while (fixture.sent.size() < 2 && System.nanoTime() < deadline) Thread.sleep(5);
                            }
                            assertThat(fixture.sent)
                                    .as(detail + " " + reply.body())
                                    .hasSize(2);
                            var review = fixture.sent.getLast().json();
                            assertThat(review.path("model").asText()).as(detail).isEqualTo(alias);
                            assertThat(review.path("direction").asText()).isEqualTo("output");
                            assertThat(review.path("segments").toString())
                                    .as(detail)
                                    .contains("streamed answer");
                            if (monitor
                                    || decision.equals("allow")
                                    || decision.equals("unknown") && policy.equals("output-open")) {
                                assertThat(reply.statusCode())
                                        .as(detail + " " + reply.body())
                                        .isEqualTo(200);
                                assertThat(reply.body())
                                        .as(detail)
                                        .contains(messages ? "message_stop" : "response.completed");
                            } else {
                                boolean blocked = decision.equals("block");
                                assertThat(reply.statusCode())
                                        .as(detail + " " + reply.body())
                                        .isEqualTo(blocked ? 422 : 502);
                                assertThat(reply.body())
                                        .as(detail)
                                        .doesNotContain(
                                                "streamed",
                                                "answer",
                                                "service-credential",
                                                "message_stop",
                                                "response.completed",
                                                "[DONE]")
                                        .contains(
                                                messages
                                                        ? (blocked
                                                                ? "guardrail rejected"
                                                                : "guardrail could not inspect")
                                                        : (blocked ? "guardrail_blocked" : "guardrail_unavailable"));
                            }
                        }
                    }
                });
            }
        }
    }

    @Test
    void rotationDuringProtocolInspectionStopsDispatchOrDelivery() throws Exception {
        for (String phase : List.of("input", "output")) {
            try (var fixture = new LlmScreeningWireTest.Fixture()) {
                var bindings = LlmGuardrailBindings.parse(protocolBindings("enforce", true));
                exercise(new LlmChatGuardrails(fixture.inspector, bindings), (gateway, token, usage, team) -> {
                    calls.clear();
                    String body =
                            """
                            {"model":"native","input":"inspect this","stream":true}
                            """;
                    var once = new java.util.concurrent.atomic.AtomicBoolean();
                    fixture.reply = sent -> {
                        if (phase.equals(sent.json().path("direction").textValue()) && once.compareAndSet(false, true))
                            rotateOpenAi.run();
                        return "{\"decision\":\"allow\"}";
                    };
                    var rejected = gateway.post("/v1/responses", token, body);
                    assertThat(rejected.statusCode())
                            .as(phase + " " + rejected.body())
                            .isEqualTo(403);
                    assertThat(rejected.body())
                            .contains("model_access_denied")
                            .doesNotContain(
                                    "streamed",
                                    "answer",
                                    "response.completed",
                                    "key-openai",
                                    "rotated-secret",
                                    "service-credential");
                    assertThat(calls).hasSize(phase.equals("input") ? 0 : 1);
                    assertThat(fixture.sent).hasSize(phase.equals("input") ? 1 : 2);
                    var approved = gateway.post("/v1/responses", token, body);
                    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
                    assertThat(approved.body()).contains("response.completed");
                    assertThat(calls.getLast().authorization()).isEqualTo("Bearer rotated-secret");
                });
            }
        }
    }

    @Test
    void distinguishesChatAndLegacyChoicesOnJsonAndSse() throws Exception {
        exercise((gateway, token, usage, team) -> {
            for (boolean stream : List.of(false, true)) {
                var denied = gateway.post(
                        "/v1/chat/completions",
                        token,
                        """
                        {"model":"chat","n":5,"stream":%s,"messages":[{"role":"user","content":"hello"}]}
                        """
                                .formatted(stream));
                assertThat(denied.statusCode()).as(denied.body()).isEqualTo(400);
                assertThat(JSON.readTree(denied.body()).at("/error/param").asText())
                        .isEqualTo("n");
            }
            assertThat(calls).isEmpty();
            var buffered = gateway.post(
                    LEGACY,
                    token,
                    """
                    {"model":"text","prompt":[10,20],"n":2}
                    """);
            assertThat(buffered.statusCode()).as(buffered.body()).isEqualTo(200);
            var body = JSON.readTree(buffered.body());
            assertThat(body.path("model").asText()).isEqualTo("text");
            assertThat(body.at("/choices/0/text").asText()).isEqualTo("first");
            assertThat(body.at("/choices/1/text").asText()).isEqualTo("second");
            assertThat(body.at("/choices/1/finish_reason").asText()).isEqualTo("length");
            assertUsage(usage, team, buffered);

            var streamed = gateway.post(
                    LEGACY,
                    token,
                    """
                    {"model":"text","prompt":"hello","n":2,"stream":true,"stream_options":{"include_usage":true}}
                    """);
            assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
            assertThat(streamed.headers().firstValue("content-type").orElseThrow())
                    .startsWith("text/event-stream");
            var frames = streamed.body()
                    .lines()
                    .filter(line -> line.startsWith("data: "))
                    .toList();
            assertThat(frames).hasSize(4);
            assertThat(frames.getLast()).isEqualTo("data: [DONE]");
            var first = JSON.readTree(frames.get(0).substring(6));
            var second = JSON.readTree(frames.get(1).substring(6));
            assertThat(first.at("/choices/0/index").intValue()).isOne();
            assertThat(first.at("/choices/0/text").asText()).isEqualTo("second");
            assertThat(second.at("/choices/0/index").intValue()).isZero();
            assertThat(second.at("/choices/0/text").asText()).isEqualTo("first");
            assertThat(JSON.readTree(frames.get(2).substring(6))
                            .at("/usage/total_tokens")
                            .intValue())
                    .isEqualTo(5);
            assertThat(streamed.body()).doesNotContain("vendor-text");
            assertUsage(usage, team, streamed);
            assertThat(calls).hasSize(2).allSatisfy(call -> {
                assertThat(call.path()).isEqualTo(LEGACY);
                assertThat(call.authorization()).isEqualTo("Bearer key-openai");
                assertThat(call.body().path("model").asText()).isEqualTo("vendor-text");
                assertThat(call.body().path("n").intValue()).isEqualTo(2);
            });
            assertThat(calls.getFirst().body().path("prompt")).isEqualTo(JSON.readTree("[10,20]"));
        });
    }

    @Test
    void countsNativeBetaHistoryButRejectsItOnStableAndChatRoutes() throws Exception {
        exercise((gateway, token, usage, team) -> {
            String history =
                    """
                    {"model":"claude","messages":[{"role":"user","content":"look up"},
                      {"role":"assistant","content":[{"type":"thinking","thinking":"plan","signature":"fixture-sig"},
                        {"type":"tool_use","id":"tool_1","name":"lookup","input":{"q":"東京"}}]},
                      {"role":"user","content":[{"type":"tool_result","tool_use_id":"tool_1","content":"ok"}]}]}
                    """;
            var stable = gateway.post(COUNT, token, history);
            assertThat(stable.statusCode()).as(stable.body()).isEqualTo(400);
            var bridged = gateway.post(COUNT + "?beta=true", token, history.replace("claude", "chat"));
            assertThat(bridged.statusCode()).as(bridged.body()).isEqualTo(403);
            assertThat(JSON.readTree(bridged.body()).at("/error/type").asText()).isEqualTo("permission_error");
            assertThat(calls).isEmpty();

            var nativeCount = gateway.post(COUNT + "?beta=true", token, history);
            assertThat(nativeCount.statusCode()).as(nativeCount.body()).isEqualTo(200);
            assertThat(JSON.readTree(nativeCount.body())).isEqualTo(JSON.readTree("{\"input_tokens\":17}"));
            String receipt =
                    nativeCount.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(usage.diagnostics(team, receipt)).singleElement().satisfies(attempt -> {
                assertThat(attempt.operation()).isEqualTo("COUNT");
                assertThat(attempt.outcome()).isEqualTo("SUCCESS");
                assertThat(attempt.inputTokens()).isNull();
                assertThat(attempt.totalTokens()).isNull();
            });
            assertThat(calls).singleElement().satisfies(call -> {
                assertThat(call.path()).isEqualTo(COUNT + "?beta=true");
                assertThat(call.apiKey()).isEqualTo("key-anthropic");
                assertThat(call.authorization()).isNull();
                assertThat(call.body().path("model").asText()).isEqualTo("vendor-claude");
                assertThat(call.body().path("messages"))
                        .isEqualTo(JSON.readTree(history).path("messages"));
            });
        });
    }

    @Test
    void mixedCountResponseFailsWithoutReportingTokensOrProviderDetails() throws Exception {
        exercise((gateway, token, usage, team) -> {
            countReply =
                    "{\"input_tokens\":17,\"error\":{\"type\":\"api_error\",\"message\":\"private-count-detail\"}}";
            var failed = gateway.post(
                    COUNT,
                    token,
                    """
                    {"model":"claude","messages":[{"role":"user","content":"count this"}]}
                    """);
            assertThat(calls).singleElement().satisfies(call -> assertThat(call.path())
                    .isEqualTo(COUNT));
            assertThat(failed.statusCode()).as(failed.body()).isEqualTo(502);
            assertThat(failed.body()).doesNotContain("private-count-detail", "vendor-claude", "input_tokens");
            var receipt = failed.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(usage.diagnostics(team, receipt)).singleElement().satisfies(attempt -> {
                assertThat(attempt.operation()).isEqualTo("COUNT");
                assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
                assertThat(attempt.inputTokens()).isNull();
                assertThat(attempt.totalTokens()).isNull();
            });
        });
    }

    private static void assertUsage(JdbcLlmUsageStore usage, String team, HttpResponse<?> response) throws Exception {
        var receipt = response.headers().firstValue("x-clever-request-id").orElseThrow();
        assertThat(usage.diagnostics(team, receipt)).singleElement().satisfies(attempt -> {
            assertThat(attempt.alias()).isEqualTo("text");
            assertThat(attempt.totalTokens()).isEqualTo(5);
        });
    }

    private record Call(String path, String authorization, String apiKey, JsonNode body) {}

    private volatile Runnable rotateOpenAi;
    private volatile String countReply = "{\"input_tokens\":17,\"provider_only\":true}";

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            var headers = exchange.getRequestHeaders();
            calls.add(new Call(
                    exchange.getRequestURI().toString(),
                    headers.getFirst("Authorization"),
                    headers.getFirst("x-api-key"),
                    request));
            boolean stream = request.path("stream").asBoolean(false);
            String reply =
                    switch (exchange.getRequestURI().getPath()) {
                        case COUNT -> countReply;
                        case "/v1/messages", "/v1/chat/completions", "/v1/responses" ->
                            splitStream(exchange.getRequestURI().getPath());
                        case LEGACY -> stream ? choiceStream() : CHOICES;
                        default -> "{}";
                    };
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String splitStream(String path) {
        var original = LlmHeadroomContinuationHttpTest.providerStream(path);
        var split = new StringBuilder();
        boolean sent = false;
        for (String event : original.split("\n\n")) {
            if (!sent && event.contains("streamed answer")) {
                split.append(event.replace("streamed answer", "streamed ")).append("\n\n");
                event = event.replace("streamed answer", "answer").replace("\"role\":\"assistant\",", "");
                sent = true;
            }
            if (sent && event.contains("\"sequence_number\"")) {
                var frame = OpenAiChatJson.requestObject(
                        event.substring("data: ".length()).getBytes(StandardCharsets.UTF_8));
                frame.put("sequence_number", frame.path("sequence_number").intValue() + 1);
                event = "data: " + frame;
            }
            split.append(event).append("\n\n");
        }
        return split.toString();
    }

    private static String choiceStream() {
        var body = OpenAiChatJson.object(CHOICES.getBytes(StandardCharsets.UTF_8));
        var choices = body.remove("choices");
        var usage = body.remove("usage");
        var frames = new StringBuilder();
        for (var choice : choices) {
            body.putArray("choices").add(choice);
            frames.append("data: ").append(body).append("\n\n");
        }
        body.putArray("choices");
        body.set("usage", usage);
        return frames.append("data: ")
                .append(body)
                .append("\n\ndata: [DONE]\n\n")
                .toString();
    }

    private interface Check {
        void run(NettyHttp1TestServer gateway, String token, JdbcLlmUsageStore usage, String team) throws Exception;
    }

    private void exercise(Check check) throws Exception {
        exercise(new LlmChatGuardrails(), check);
    }

    private void exercise(LlmChatGuardrails rules, Check check) throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/", this::respond);
        fixture.start();
        try (var db = new HikariDataSource(config);
                var http = new ApacheLlmTransport(2, timeout)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var user = identities.createUser("matrix-owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("matrix", "", user.id(), List.of()).id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String base = "http://127.0.0.1:" + fixture.getAddress().getPort() + "/v1";
            var openai = new LlmRegistry.Provider(id(), team, "compatible", base, "openai", true, true, 0);
            var anthropic = new LlmRegistry.Provider(id(), team, "native", base, "anthropic", true, true, 0);
            registry.createProvider(openai, "key-openai");
            registry.createProvider(anthropic, "key-anthropic");
            rotateOpenAi = () -> {
                try {
                    registry.updateProvider(openai, true, "rotated-secret");
                } catch (java.sql.SQLException e) {
                    throw new AssertionError(e);
                }
            };
            var chat = new LlmRegistry.Model(id(), team, "chat", openai.id(), "vendor-chat", true, 0, CHAT);
            var text = new LlmRegistry.Model(id(), team, "text", openai.id(), "vendor-text", true, 0, COMPLETIONS);
            var claude = new LlmRegistry.Model(id(), team, "claude", anthropic.id(), "vendor-claude", true, 0, CHAT);
            var open = new LlmRegistry.Model(id(), team, "open", anthropic.id(), "vendor-claude", true, 0, CHAT);
            var nativeModel = new LlmRegistry.Model(
                    id(), team, "native", openai.id(), "vendor-native", true, 0, LlmRegistry.Capability.RESPONSES);
            var bridge = new LlmRegistry.Model(
                    id(),
                    team,
                    "bridge",
                    openai.id(),
                    "vendor-bridge",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_BRIDGE);
            for (var model : List.of(chat, text, claude, open, nativeModel, bridge)) registry.createModel(model);
            var jwt = new LocalJwtService(Optional.of("test-protocol-matrix-only-signing-key"));
            long now = Instant.now().getEpochSecond();
            var caller = new ApiTokenRecord(
                    id(), user.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(caller, Set.of(chat.id(), text.id(), claude.id(), open.id(), nativeModel.id(), bridge.id()));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var usage = new JdbcLlmUsageStore(db);
            try (var adapter =
                    new OpenAiChatAdapter(http, timeout, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                var router = new Router();
                new OpenAiApi(
                                new LlmCallerAccess(
                                        auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                                adapter,
                                65536,
                                65536,
                                cipher,
                                icu.funkye.clever.observability.TelemetryTracer.disabled(),
                                rules)
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    check.run(gateway, jwt.issueApiToken(caller), usage, team);
                }
            }
        } finally {
            fixture.stop(0);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
