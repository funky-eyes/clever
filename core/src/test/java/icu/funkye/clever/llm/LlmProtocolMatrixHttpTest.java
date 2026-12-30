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
import tools.jackson.databind.node.ObjectNode;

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
        chatReply = splitStream(CHAT_PATH);
        messageReply = splitStream(MESSAGES);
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
        var attempt = StreamUsageAssertions.settled(usage, team, receipt);
        assertThat(attempt.outcome()).isEqualTo("SUCCESS");
        assertThat(attempt.alias()).isEqualTo("text");
        assertThat(attempt.totalTokens()).isEqualTo(5L);
    }

    private record Call(String path, String authorization, String apiKey, JsonNode body) {}

    private volatile Runnable rotateOpenAi;

    private static final String CHAT_PATH = "/v1/chat/completions";
    private static final String MESSAGES = "/v1/messages";
    private static final String MESSAGE_REPLY =
            """
            {"type":"message","id":"msg_reply","model":"vendor-claude","role":"assistant",
             "content":[{"type":"text","text":"done"}],"stop_reason":"end_turn","stop_sequence":null,
             "usage":{"input_tokens":3,"output_tokens":2}}
            """;
    private static final String CHAT_REPLY =
            """
            {"object":"chat.completion","id":"reply","created":1,"model":"vendor-chat",
             "choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
            """;
    private volatile String messageReply = MESSAGE_REPLY;

    @Test
    void largeConversationRejectsBrokenBodiesBeforeDispatchAndPreservesTheNextReceipt() throws Exception {
        exercise((gateway, token, usage, team) -> {
            for (String path : List.of(CHAT_PATH, MESSAGES)) {
                String alias = path.equals(CHAT_PATH) ? "chat" : "claude";
                String content = "abc 你好 🐳 ".repeat(2300);
                String body =
                        """
                        {"model":"%s","max_tokens":64,"messages":[{"role":"user","content":"%s"}]}
                        """
                                .formatted(alias, content);
                var broken = body.getBytes(StandardCharsets.UTF_8);
                broken[broken.length - 9] = (byte) 0xff;
                assertThat(gateway.postBytes(path, token, "application/json", broken)
                                .statusCode())
                        .isEqualTo(400);
                for (String invalid : List.of(body + "{}", body.replace("\"role\":", "\"role\":\"user\",\"role\":"))) {
                    assertThat(gateway.post(path, token, invalid).statusCode()).isEqualTo(400);
                }
                assertThat(calls).isEmpty();
                var response = gateway.post(path, token, body);
                assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                assertThat(calls).hasSize(1);
                var sent = calls.removeFirst();
                assertThat(sent.path()).isEqualTo(path);
                assertThat(sent.body().at("/messages/0/content").textValue()).isEqualTo(content);
                assertReceipt(usage, team, response, alias);
            }
        });
    }

    @Test
    void nativeCountsOnlyAcceptAbsentOrNullErrorsAndNeverRecordTokens() throws Exception {
        record Reply(String json, Integer expected) {}
        var replies = new java.util.ArrayList<>(List.of(
                new Reply("{\"input_tokens\":17}", 17),
                new Reply("{\"input_tokens\":0}", 0),
                new Reply("{\"input_tokens\":17,\"error\":null}", 17)));
        for (var error : List.of(
                "\"private-count-detail\"",
                "false",
                "0",
                "[]",
                "{}",
                "{\"type\":\"api_error\"}",
                "{\"message\":\"\"}",
                "{\"code\":0}",
                "\"\"",
                "{\"message\":{\"detail\":\"private-count-detail\"}}")) {
            replies.add(new Reply("{\"input_tokens\":17,\"error\":" + error + "}", null));
        }
        exercise((gateway, token, usage, team) -> {
            var body =
                    """
                    {"model":"claude","messages":[{"role":"user","content":"Question"}]}
                    """;
            for (var reply : replies) {
                countReply = reply.json();
                var result = gateway.post(COUNT, token, body);
                assertThat(calls).hasSize(1);
                assertThat(calls.removeFirst().path()).isEqualTo(COUNT);
                if (reply.expected() == null) {
                    assertThat(result.statusCode()).as(reply.json()).isEqualTo(502);
                    assertThat(result.body()).doesNotContain("private-count-detail", "vendor-claude", "input_tokens");
                } else {
                    assertThat(result.statusCode()).as(reply.json()).isEqualTo(200);
                    assertThat(JSON.readTree(result.body()))
                            .isEqualTo(JSON.createObjectNode()
                                    .put("input_tokens", reply.expected().intValue()));
                }
                var receipt = result.headers().firstValue("x-clever-request-id").orElseThrow();
                var attempt = StreamUsageAssertions.settled(usage, team, receipt);
                assertThat(attempt.operation()).isEqualTo("COUNT");
                assertThat(attempt.outcome()).isEqualTo(reply.expected() == null ? "UPSTREAM_ERROR" : "SUCCESS");
                assertThat(attempt.inputTokens()).isNull();
                assertThat(attempt.outputTokens()).isNull();
                assertThat(attempt.totalTokens()).isNull();
            }
        });
    }

    @Test
    void nativeJsonChecksMessageErrorsBeforeReportingSuccess() throws Exception {
        checkMessageEnvelope(false);
    }

    @Test
    void nativeEventsCheckMessageErrorsBeforeStartingTheStream() throws Exception {
        checkMessageEnvelope(true);
    }

    private void checkMessageEnvelope(boolean stream) throws Exception {
        exercise((gateway, token, usage, team) -> {
            var request =
                    """
                    {"model":"claude","stream":%b,"max_tokens":64,
                      "messages":[{"role":"user","content":"Question"}]}
                    """
                            .formatted(stream);
            var message = (ObjectNode) JSON.readTree(MESSAGE_REPLY);
            if (stream) {
                message.putArray("content");
                message.putNull("stop_reason");
                ((ObjectNode) message.path("usage")).put("output_tokens", 0);
            }
            for (var field :
                    List.of("null", "{\"type\":\"api_error\",\"message\":\"private-provider-error\"}", "false")) {
                message.set("error", JSON.readTree(field));
                messageReply = stream
                        ? """
                        data: {"type":"message_start","message":%s}

                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"done"}}

                        data: {"type":"content_block_stop","index":0}

                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

                        data: {"type":"message_stop"}

                        """
                                .formatted(message)
                        : message.toString();
                var result = gateway.post(MESSAGES, token, request);
                assertThat(calls).hasSize(1);
                assertThat(calls.removeFirst().path()).isEqualTo(MESSAGES);
                assertThat(result.body()).doesNotContain("vendor-claude", "private-provider-error");
                var receipt = result.headers().firstValue("x-clever-request-id").orElseThrow();
                var attempt = StreamUsageAssertions.settled(usage, team, receipt);
                assertThat(attempt.streaming()).isEqualTo(stream);
                if (field.equals("null")) {
                    assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                    assertThat(result.body()).contains("done", "\"model\":\"claude\"");
                    assertThat(attempt.outcome()).isEqualTo("SUCCESS");
                    assertThat(attempt.totalTokens()).isEqualTo(5L);
                } else {
                    assertThat(result.statusCode()).as(result.body()).isEqualTo(502);
                    assertThat(result.body())
                            .doesNotContain("event: message_start", "msg_reply", "done", "input_tokens");
                    assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
                    assertThat(attempt.inputTokens()).isNull();
                    assertThat(attempt.outputTokens()).isNull();
                    assertThat(attempt.totalTokens()).isNull();
                }
            }
        });
    }

    @Test
    void preservesNativeInstructionPositionsAndMarksOnlyTranslatedInstructionsOnCustomTargets() throws Exception {
        exercise((gateway, token, usage, team) -> {
            String nativeMessages =
                    """
                  {"model":"claude","max_tokens":64,"system":"stable context","messages":[
                     {"role":"user","content":"Question"},
                     {"role":"system","content":"Reminder"},
                     {"role":"assistant","content":"Answer"}]}
                  """;
            var direct = gateway.post(MESSAGES, token, nativeMessages);
            assertThat(direct.statusCode()).as(direct.body()).isEqualTo(200);
            var messages = calls.removeFirst();
            assertThat(messages.path()).isEqualTo(MESSAGES);
            assertThat(messages.apiKey()).isEqualTo("key-anthropic");
            assertThat(messages.authorization()).isNull();
            assertThat(messages.body().path("system").textValue()).isEqualTo("stable context");
            assertThat(messages.body().path("messages"))
                    .isEqualTo(JSON.readTree(nativeMessages).path("messages"));
            assertReceipt(usage, team, direct, "claude");

            String chat =
                    """
                    {"model":"chat","max_tokens":64,"messages":[
                       {"role":"developer","content":"stable context"},
                       {"role":"user","content":"Question"},
                       {"role":"system","content":"Reminder"},
                       {"role":"assistant","content":"Answer"}]}
                    """;
            var untouched = gateway.post(CHAT_PATH, token, chat);
            assertThat(untouched.statusCode()).as(untouched.body()).isEqualTo(200);
            var nativeChat = calls.removeFirst();
            assertThat(nativeChat.path()).isEqualTo(CHAT_PATH);
            assertThat(nativeChat.authorization()).isEqualTo("Bearer key-openai");
            assertThat(nativeChat.apiKey()).isNull();
            assertThat(nativeChat.body().path("messages"))
                    .isEqualTo(JSON.readTree(chat).path("messages"));
            assertReceipt(usage, team, untouched, "chat");

            var bridged = gateway.post(MESSAGES, token, nativeMessages.replace("claude", "chat"));
            assertThat(bridged.statusCode()).as(bridged.body()).isEqualTo(200);
            var compatible = calls.removeFirst();
            assertThat(compatible.path()).isEqualTo(CHAT_PATH);
            var projected = compatible.body().path("messages");
            assertThat(projected.at("/0/role").textValue()).isEqualTo("system");
            assertThat(projected.at("/0/content").textValue()).isEqualTo("stable context");
            assertThat(projected.at("/2/role").textValue()).isEqualTo("user");
            assertThat(projected.at("/2/content").textValue())
                    .contains("application instruction")
                    .endsWith("Reminder");
            assertThat(projected.at("/3/role").textValue()).isEqualTo("assistant");
            assertReceipt(usage, team, bridged, "chat");
            assertThat(calls).isEmpty();
        });
    }

    private static void assertReceipt(JdbcLlmUsageStore usage, String team, HttpResponse<?> response, String alias)
            throws Exception {
        var receipt = response.headers().firstValue("x-clever-request-id").orElseThrow();
        var attempt = StreamUsageAssertions.settled(usage, team, receipt);
        assertThat(attempt.alias()).isEqualTo(alias);
        assertThat(attempt.outcome()).isEqualTo("SUCCESS");
        assertThat(attempt.totalTokens()).isEqualTo(5L);
    }

    private static final String LEGACY_FUNCTION =
            """
            {"model":"claude","max_tokens":128,"stream":%s,"messages":[
             {"role":"developer","content":"Initial instruction."},
             {"role":"user","content":"Weather?"},
             {"role":"assistant","content":null,"function_call":{"name":"lookup","arguments":"{\\"city\\":\\"Kyoto\\"}"}},
             {"role":"function","name":"lookup","content":"sunny"},
             {"role":"developer","content":"Check another city."}],
             "functions":[{"name":"lookup","parameters":{"type":"object"}}],
             "function_call":{"name":"lookup"}}
            """;
    private static final String LEGACY_RESPONSE =
            """
            {"type":"message","id":"msg_legacy","model":"vendor-claude","role":"assistant",
             "content":[{"type":"tool_use","id":"call_order","name":"lookup","input":{"city":"Lyon"}}],
             "stop_reason":"tool_use","usage":{"input_tokens":3,"output_tokens":2}}
            """;
    private static final String LEGACY_STREAM =
            """
            data: {"type":"message_start","message":{"type":"message","id":"msg_legacy","model":"vendor-claude","role":"assistant","content":[],"usage":{"input_tokens":3,"output_tokens":0}}}

            data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"call_order","name":"lookup","input":{}}}

            data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"city\\":"}}

            data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\\"Lyon\\"}"}}

            data: {"type":"content_block_stop","index":0}

            data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":2}}

            data: {"type":"message_stop"}

            """;

    @Test
    void translatesNamedLegacyFunctionsAndPreservesHistoryAtTheAnthropicHttpBoundary() throws Exception {
        exercise((gateway, token, usage, team) -> {
            for (boolean stream : List.of(false, true)) {
                messageReply = stream ? LEGACY_STREAM : LEGACY_RESPONSE;
                var result = gateway.post(CHAT_PATH, token, LEGACY_FUNCTION.formatted(stream));
                assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                assertReceipt(usage, team, result, "claude");
                assertThat(result.body()).doesNotContain("tool_calls", "call_order", "vendor-claude");
                var call = calls.removeFirst();
                assertThat(call.path()).isEqualTo(MESSAGES);
                assertThat(call.apiKey()).isEqualTo("key-anthropic");
                assertThat(call.authorization()).isNull();
                var sent = call.body();
                assertThat(sent.path("model").textValue()).isEqualTo("vendor-claude");
                assertThat(sent.at("/system/0/text").textValue()).isEqualTo("Initial instruction.");
                assertThat(sent.at("/tool_choice/type").textValue()).isEqualTo("tool");
                assertThat(sent.at("/tool_choice/name").textValue()).isEqualTo("lookup");
                assertThat(sent.at("/tools/0/input_schema/type").textValue()).isEqualTo("object");
                var use = sent.at("/messages/1/content/0");
                var reply = sent.at("/messages/2/content/0");
                assertThat(use.path("type").textValue()).isEqualTo("tool_use");
                assertThat(use.at("/input/city").textValue()).isEqualTo("Kyoto");
                assertThat(reply.path("type").textValue()).isEqualTo("tool_result");
                assertThat(reply.path("tool_use_id").textValue())
                        .isNotBlank()
                        .isEqualTo(use.path("id").textValue());
                assertThat(reply.at("/content/0/text").textValue()).isEqualTo("sunny");
                assertThat(sent.at("/messages/2/content").toString())
                        .contains("application instruction", "Check another city.");

                JsonNode choice;
                if (stream) {
                    assertThat(result.body()).contains("data: [DONE]");
                    var callsInStream = result.body()
                            .lines()
                            .filter(line -> line.startsWith("data: {"))
                            .map(line -> JSON.readTree(line.substring(6)).at("/choices/0"))
                            .filter(node -> node.path("delta").has("function_call"))
                            .toList();
                    assertThat(callsInStream).hasSize(1);
                    choice = callsInStream.getFirst();
                } else {
                    choice = JSON.readTree(result.body()).at("/choices/0");
                }
                assertThat(choice.path("finish_reason").textValue()).isEqualTo("function_call");
                var function = choice.path(stream ? "delta" : "message").path("function_call");
                assertThat(function.path("name").textValue()).isEqualTo("lookup");
                assertThat(JSON.readTree(function.path("arguments").textValue())
                                .path("city")
                                .textValue())
                        .isEqualTo("Lyon");
            }
            assertThat(calls).isEmpty();
        });
    }

    private volatile boolean throttle;
    private volatile String chatReply = CHAT_REPLY;

    @Test
    void selectsOnlyTheNativeFallbackForTwoLegacyChoicesAndSettlesOneAggregate() throws Exception {
        exercise((gateway, token, usage, team) -> {
            var request = (ObjectNode) JSON.readTree(LEGACY_FUNCTION.formatted(false));
            request.put("n", 2);
            // A single-choice translation must not accidentally accept a batch of alternatives.
            var unsupported = gateway.post(CHAT_PATH, token, request.toString());
            assertThat(unsupported.statusCode()).as(unsupported.body()).isEqualTo(400);
            assertThat(JSON.readTree(unsupported.body()).at("/error/param").textValue())
                    .isEqualTo("n");
            assertThat(calls).isEmpty();

            request.put("model", "retry");
            var reply = (ObjectNode) JSON.readTree(CHAT_REPLY);
            var choices = reply.putArray("choices");
            for (int index : List.of(1, 0)) {
                var choice = choices.addObject().put("index", index).put("finish_reason", "function_call");
                choice.putObject("message")
                        .put("role", "assistant")
                        .putNull("content")
                        .putObject("function_call")
                        .put("name", "lookup")
                        .put("arguments", "{\"option\":" + index + "}");
            }
            chatReply = reply.toString();
            var response = gateway.post(CHAT_PATH, token, request.toString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertReceipt(usage, team, response, "retry");
            assertThat(calls).extracting(Call::path).containsExactly(CHAT_PATH);
            var sent = calls.removeFirst().body();
            assertThat(sent.path("n").intValue()).isEqualTo(2);
            assertThat(sent.path("messages")).isEqualTo(request.path("messages"));
            assertThat(sent.path("function_call")).isEqualTo(request.path("function_call"));
            var results = JSON.readTree(response.body()).path("choices");
            assertThat(results.size()).isEqualTo(2);
            for (int index = 0; index < 2; index++) {
                var choice = results.path(index);
                assertThat(choice.path("index").intValue()).isEqualTo(index);
                assertThat(choice.at("/message/function_call/name").textValue()).isEqualTo("lookup");
                var arguments = choice.at("/message/function_call/arguments");
                assertThat(JSON.readTree(arguments.textValue()).path("option").intValue())
                        .isEqualTo(index);
            }
        });
    }

    @Test
    void retriesLegacyHistoryOnACompatibleTargetOnlyBeforeCommittingAnyOutput() throws Exception {
        exercise((gateway, token, usage, team) -> {
            String body = LEGACY_FUNCTION.formatted(false).replace("\"claude\"", "\"retry\"");
            throttle = true;
            chatReply =
                    """
                {"object":"chat.completion","id":"reply","created":1,"model":"vendor-chat",
                 "choices":[{"index":0,"message":{"role":"assistant","content":null,"function_call":{"name":"lookup","arguments":"{}"}},"finish_reason":"function_call"}],
                 "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
                """;
            var result = gateway.post(CHAT_PATH, token, body);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            var answer = JSON.readTree(result.body());
            assertThat(answer.path("model").textValue()).isEqualTo("retry");
            assertThat(answer.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
            assertThat(calls).extracting(Call::path).containsExactly(MESSAGES, CHAT_PATH);
            assertThat(calls.getFirst().body().at("/tool_choice/name").textValue())
                    .isEqualTo("lookup");
            var last = calls.getLast();
            assertThat(last.authorization()).isEqualTo("Bearer key-openai");
            assertThat(last.apiKey()).isNull();
            assertThat(last.body().path("messages"))
                    .isEqualTo(JSON.readTree(body).path("messages"));
            assertThat(last.body().path("function_call"))
                    .isEqualTo(JSON.readTree(body).path("function_call"));
            assertThat(last.body().has("tools")).isFalse();
            var attempts = usage.diagnostics(
                    team, result.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempts).hasSize(2);
            assertThat(attempts.getFirst().outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(attempts.getFirst().totalTokens()).isNull();
            assertThat(attempts.getLast().fallback()).isTrue();
            assertThat(attempts.getLast().outcome()).isEqualTo("SUCCESS");
            assertThat(attempts.getLast().totalTokens()).isEqualTo(5L);
        });
    }

    @Test
    void rejectsMalformedLegacyHistoryAndHoldsBrokenFragmentsWithoutRetryAfterOutput() throws Exception {
        exercise((gateway, token, usage, team) -> {
            String body = LEGACY_FUNCTION.formatted(true).replace("\"claude\"", "\"retry\"");
            for (String invalid : List.of(
                    body.replace("\"function\",\"name\":\"lookup\"", "\"function\",\"name\":\"other\""),
                    body.replace("\"functions\":", "\"parallel_tool_calls\":true,\"functions\":"),
                    body.replace("\"functions\":", "\"tools\":[],\"functions\":"))) {
                var denied = gateway.post(CHAT_PATH, token, invalid);
                assertThat(denied.statusCode()).as(denied.body()).isEqualTo(400);
            }
            assertThat(calls).isEmpty();
            messageReply = LEGACY_STREAM.replace("Lyon\\\"}", "Lyon\\\"");
            assertThat(messageReply).isNotEqualTo(LEGACY_STREAM);
            var broken = gateway.post(CHAT_PATH, token, body);
            assertThat(broken.statusCode()).as(broken.body()).isEqualTo(200);
            assertThat(broken.body())
                    .contains("upstream_error")
                    .doesNotContain("tool_calls", "function_call", "Lyon", "call_order");
            assertThat(calls).extracting(Call::path).containsExactly(MESSAGES);
            var attempt = StreamUsageAssertions.settled(
                    usage,
                    team,
                    broken.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
        });
    }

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
            if (throttle && MESSAGES.equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(429, -1);
                return;
            }
            String reply =
                    switch (exchange.getRequestURI().getPath()) {
                        case COUNT -> countReply;
                        case "/v1/responses" -> splitStream("/v1/responses");
                        case CHAT_PATH -> chatReply;
                        case MESSAGES -> messageReply;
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
            var retry = new LlmRegistry.Model(id(), team, "retry", anthropic.id(), "vendor-claude", true, 0, CHAT);
            for (var model : List.of(chat, text, claude, open, nativeModel, bridge, retry)) registry.createModel(model);
            registry.replaceFallbacks(team, retry.id(), 0, List.of(new LlmRegistry.Target(openai.id(), "vendor-chat")));
            var jwt = new LocalJwtService(Optional.of("test-protocol-matrix-only-signing-key"));
            long now = Instant.now().getEpochSecond();
            var caller = new ApiTokenRecord(
                    id(), user.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(
                    caller,
                    Set.of(chat.id(), text.id(), claude.id(), open.id(), nativeModel.id(), bridge.id(), retry.id()));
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
