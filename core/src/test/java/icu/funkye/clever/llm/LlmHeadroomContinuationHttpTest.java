package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmProviderAccountStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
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

import static icu.funkye.clever.llm.LlmHeadroomTranscript.RETRIEVE;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class LlmHeadroomContinuationHttpTest {
    private static final String HASH = "d124ed96c0a9";
    private static final String TURN = "9f5db45e547b4f93a159320d6d30fd6c";
    private static final String EXCERPT = "only the retrieved context";
    private static final String PROVIDER_REASONING = "provider reasoning token";
    private static final String APPLICATION_TOOL = "existing_tool";
    private static final String HISTORY = "A long original input to be compressed. ".repeat(25);
    private static final String SIDECAR = "headroom-fixture-credential";
    private static final String PROVIDER = "provider-fixture-credential";
    private static final String SECONDARY = "secondary-fixture-credential";
    private static final String PRIVATE_THROTTLE_DETAIL = "fixture-only provider error detail";
    private static final Duration TIMEOUT = Duration.ofSeconds(8);

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void redrivesWithEachWireAndBillsTheTwoCallsIndependently(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body())
                    .contains("final answer")
                    .doesNotContain(RETRIEVE, HASH, "sidecar answer", EXCERPT);
            assertThat(JSON.readTree(answer.body())
                            .path("usage")
                            .path(surface.outputTokens)
                            .longValue())
                    .isEqualTo(7);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.compression).singleElement().satisfies(request -> {
                assertThat(request.at("/config/mode").stringValue(null)).isEqualTo("ccr");
                assertThat(request.at("/gateway/can_redrive").booleanValue()).isTrue();
                assertThat(request.at("/gateway/can_relay_response").booleanValue())
                        .isFalse();
                assertThat(request.at("/gateway/session_affinity").booleanValue())
                        .isTrue();
                assertThat(request.path("messages").isArray()).isTrue();
                assertThat(request.toString())
                        .doesNotContain(PROVIDER, SIDECAR, "protected assistant", "latest question");
            });
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.relays.getFirst().path("round").intValue()).isZero();
            assertThat(mock.relays).allSatisfy(relay -> {
                assertThat(relay.path("turn_id").stringValue(null)).isEqualTo(TURN);
                assertThat(relay.path("status").intValue()).isEqualTo(200);
                assertThat(relay.path("latency_ms").longValue()).isNotNegative();
            });
            assertThat(mock.relays.getFirst().path("response").toString()).contains(RETRIEVE, HASH);
            assertThat(mock.relays.getLast().path("round").intValue()).isOne();
            assertThat(mock.relays
                            .getLast()
                            .path("usage")
                            .path(surface.outputTokens)
                            .longValue())
                    .isEqualTo(7);
            assertThat(mock.sent
                            .getFirst()
                            .path(surface.history)
                            .path(0)
                            .path("content")
                            .stringValue(null))
                    .isEqualTo("brief <<ccr:" + HASH + ">>");
            assertThat(mock.sent
                            .getLast()
                            .path(surface.history)
                            .path(1)
                            .path("content")
                            .stringValue(null))
                    .isEqualTo("protected assistant");
            assertThat(mock.sent
                            .getLast()
                            .path(surface.history)
                            .path(2)
                            .path("content")
                            .stringValue(null))
                    .isEqualTo("latest question");
            assertThat(mock.sent.getLast().toString())
                    .contains(EXCERPT, APPLICATION_TOOL)
                    .doesNotContain("altered");
            if (surface == Surface.RESPONSES) {
                var tools = JSON.readTree(answer.body()).path("tools");
                assertThat(tools.size()).isOne();
                assertThat(tools.path(0).path("name").stringValue(null)).isEqualTo(APPLICATION_TOOL);
            }
            assertThat(mock.providerCredentials).containsExactly(PROVIDER, PROVIDER);
            assertThat(mock.sidecarCredentials).containsOnly("Bearer " + SIDECAR);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isEqualTo(2);
            assertThat(total.requests()).isOne();
            assertThat(total.output()).isEqualByComparingTo("10");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(20)
    void replansApplicationCallsOnlyAfterRetrieval(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.MIXED_TOOLS);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(mock.relays.getFirst().path("response").toString())
                    .contains(RETRIEVE, "deferred-app", APPLICATION_TOOL);
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body())
                    .contains(APPLICATION_TOOL, "final-app")
                    .doesNotContain(RETRIEVE, HASH, "deferred-app", EXCERPT, PROVIDER_REASONING, "sidecar reasoning");
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.relays).hasSize(2);
            var replay = mock.sent.getLast();
            assertThat(replay.path("messages").toString())
                    .contains(RETRIEVE, EXCERPT, "r0")
                    .doesNotContain("deferred-app", APPLICATION_TOOL);
            assertThat(replay.path("tools").toString()).contains(APPLICATION_TOOL);
            if (surface == Surface.CHAT) {
                assertThat(replay.at("/messages/3/reasoning_content").stringValue(null))
                        .isEqualTo(PROVIDER_REASONING);
                assertThat(replay.at("/messages/3/tool_calls/0/id").textValue()).isEqualTo("r0");
                assertThat(replay.at("/messages/4/tool_call_id").textValue()).isEqualTo("r0");
                assertThat(replay.toString()).doesNotContain("sidecar reasoning", "private vendor field");
            } else {
                assertThat(replay.at("/messages/3/content/0/text").textValue()).isEqualTo("provider text");
                assertThat(replay.at("/messages/3/content/1/id").textValue()).isEqualTo("r0");
                assertThat(replay.at("/messages/4/content/0/tool_use_id").textValue())
                        .isEqualTo("r0");
            }
            var requestId = answer.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(gateway.usage.diagnostics(gateway.team, requestId))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1, 2);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.requests()).isOne();
            assertThat(total.output()).isEqualByComparingTo("10");
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void rejectsMixedCallsWhenParallelToolsAreDisabled(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.MIXED_TOOLS);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(surface.request());
            if (surface == Surface.MESSAGES)
                request.putObject("tool_choice").put("type", "auto").put("disable_parallel_tool_use", true);
            else request.put("parallel_tool_calls", false);
            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            assertThat(answer.body()).doesNotContain(RETRIEVE, HASH, "deferred-app", EXCERPT);
            assertThat(mock.sent).hasSize(1);
            // The model was offered both tools, so the mixed answer is the provider's choice.
            assertThat(mock.sent.getFirst().path("tools").toString()).contains(RETRIEVE, APPLICATION_TOOL);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @Test
    @Timeout(20)
    void permitsTextAlongsideOneRetrievalWhenParallelMessagesToolsAreDisabled() throws Exception {
        try (var mock = new Mock(Surface.MESSAGES, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(Surface.MESSAGES.request());
            request.putObject("tool_choice").put("type", "auto").put("disable_parallel_tool_use", true);
            var answer = gateway.server.post(Surface.MESSAGES.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.sent.getLast().path("tool_choice")).isEqualTo(request.path("tool_choice"));
            assertThat(mock.sent.getLast().at("/messages/3/content/0/text").textValue())
                    .isEqualTo("provider text");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"output", "input"})
    @Timeout(20)
    void enforcesGuardrailsBeforeRelayAndBeforeRedrive(String direction) throws Exception {
        boolean output = direction.equals("output");
        var guardrails = JSON.createObjectNode().put("mode", "enforce");
        guardrails
                .putArray("rules")
                .addObject()
                .put("direction", direction)
                .put("action", "block")
                .put("literal", output ? PROVIDER_REASONING : EXCERPT);
        try (var mock = new Mock(Surface.CHAT, Outcome.MIXED_TOOLS);
                var gateway = new Gateway(mock, true, false, false, guardrails)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(422);
            assertThat(answer.body())
                    .contains("guardrail_blocked")
                    .doesNotContain(PROVIDER_REASONING, EXCERPT, RETRIEVE);
            assertThat(mock.relays).hasSize(output ? 0 : 1);
            assertThat(mock.sent).hasSize(1);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.output()).isEqualByComparingTo("3");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(20)
    void rejectsAnApplicationCallInjectedByTheRelay(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.FORGED_RELAY);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).isEqualTo(502);
            assertThat(answer.body())
                    .contains(surface == Surface.MESSAGES ? "api_error" : "headroom_error")
                    .doesNotContain(RETRIEVE, HASH, "deferred-app", "forged-app", EXCERPT);
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.relays).hasSize(1);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.output()).isEqualByComparingTo("3");
        }
    }

    @Test
    @Timeout(20)
    void reorderedParallelResultsFallBackToTheEntireOriginalHistory() throws Exception {
        var surface = Surface.MESSAGES;
        try (var mock = new Mock(surface, Outcome.REORDERED_RESULTS);
                var gateway = new Gateway(mock, false, false)) {
            var request = (ObjectNode) JSON.readTree(surface.request());
            var messages = request.withArray("messages");
            for (var calls : List.of(List.of(1, 2), List.of(3))) {
                var use = messages.addObject().put("role", "assistant").putArray("content");
                var results = messages.addObject().put("role", "user").putArray("content");
                for (int id : calls) {
                    use.add(call(surface, id, false));
                    results.addObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", "r" + id)
                            .put("content", "original result for call " + id);
                }
            }
            messages.addObject().put("role", "assistant").put("content", "done");
            messages.addObject().put("role", "user").put("content", "follow-up");
            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(body -> assertThat(body.path("messages"))
                    .isEqualTo(messages));
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void malformedTurnIdFallsBackBeforeSendingAnyRetrievalTool(Surface surface) throws Exception {
        assertFallsBackBeforeRetrieval(surface, Outcome.INVALID_TURN_ID);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void hashPrefixFallsBackBeforeRetrieval(Surface surface) throws Exception {
        assertFallsBackBeforeRetrieval(surface, Outcome.HASH_PREFIX);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void invalidToolTextFallsBackBeforeRetrieval(Surface surface) throws Exception {
        assertFallsBackBeforeRetrieval(surface, Outcome.BAD_TOOL_TEXT);
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"HASH_PREFIX", "BAD_TOOL_TEXT"})
    @Timeout(20)
    void invalidRetrievalReceiptStopsBeforeDispatchWhenFailClosed(Outcome outcome) throws Exception {
        try (var mock = new Mock(Surface.CHAT, outcome);
                var gateway = new Gateway(mock, true, false, false, null, false)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            assertThat(answer.body()).contains("headroom_error").doesNotContain(RETRIEVE, HASH, SIDECAR, HISTORY);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.sent).isEmpty();
            assertThat(mock.relays).isEmpty();
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isZero();
        }
    }

    private static void assertFallsBackBeforeRetrieval(Surface surface, Outcome outcome) throws Exception {
        try (var mock = new Mock(surface, outcome);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body()).contains("final answer").doesNotContain(RETRIEVE, HASH, EXCERPT);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(request -> {
                assertThat(request.toString()).doesNotContain(RETRIEVE, HASH);
                assertThat(request.path(surface.history).path(0).path("content").stringValue(null))
                        .isEqualTo(HISTORY);
                assertThat(request.path("tools").toString()).doesNotContain(RETRIEVE);
            });
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.output()).isEqualByComparingTo("7");
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void usesMarkerFreeWireWhenRetrievalIsDisabled(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.REDRIVE);
                var gateway = new Gateway(mock, false, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).singleElement().satisfies(request -> {
                assertThat(request.at("/gateway/can_redrive").booleanValue()).isFalse();
                assertThat(request.path(surface.history).isArray()).isTrue();
                if (surface == Surface.MESSAGES)
                    assertThat(request.path("system").stringValue(null)).isEmpty();
            });
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(body -> assertThat(
                            body.path(surface.history).path(0).path("content").stringValue(null))
                    .isEqualTo("brief"));
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void forcedToolSelectionKeepsCompressionMarkerFree(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.APPLICATION_TOOL);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(surface.request());
            if (surface == Surface.MESSAGES) request.putObject("tool_choice").put("type", "any");
            else request.put("tool_choice", "required");

            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body()).contains(APPLICATION_TOOL).doesNotContain(RETRIEVE);
            assertThat(mock.compression).singleElement().satisfies(compression -> assertThat(
                            compression.at("/gateway/can_redrive").booleanValue())
                    .isFalse());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(forwarded -> {
                assertThat(forwarded.path("tool_choice")).isEqualTo(request.path("tool_choice"));
                assertThat(forwarded
                                .path(surface.history)
                                .path(0)
                                .path("content")
                                .stringValue(null))
                        .isEqualTo("brief");
                assertThat(forwarded.path("tools").toString()).doesNotContain(RETRIEVE);
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void providerRateLimitBeforeRedriveDoesNotRelayOrMakeAnotherAttempt(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.INITIAL_THROTTLE);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(429);
            assertThat(answer.body()).doesNotContain(PRIVATE_THROTTLE_DETAIL, RETRIEVE, HASH);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(forwarded -> assertThat(
                            forwarded.path("tools").toString())
                    .contains(RETRIEVE));

            String requestId =
                    answer.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(gateway.usage.diagnostics(gateway.team, requestId))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(20)
    void parallelResponsesToolsNeverEnableRetrieval(boolean explicit) throws Exception {
        try (var mock = new Mock(Surface.RESPONSES, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(Surface.RESPONSES.request());
            if (explicit) request.put("parallel_tool_calls", true);
            else request.remove("parallel_tool_calls");
            var answer = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).singleElement().satisfies(compression -> assertThat(
                            compression.at("/gateway/can_redrive").booleanValue())
                    .isFalse());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(sent -> {
                assertThat(sent.at("/input/0/content").textValue()).isEqualTo("brief");
                assertThat(sent.path("tools").toString())
                        .contains(APPLICATION_TOOL)
                        .doesNotContain(RETRIEVE);
                assertThat(sent.path("parallel_tool_calls")).isEqualTo(request.path("parallel_tool_calls"));
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void streamingUsesOneMarkerFreeCallWithRetrievalEnabled(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var request = ((ObjectNode) JSON.readTree(surface.request())).put("stream", true);
            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            String terminal =
                    switch (surface) {
                        case CHAT -> "data: [DONE]";
                        case MESSAGES -> "event: message_stop";
                        case RESPONSES -> "event: response.completed";
                    };
            assertThat(answer.body())
                    .contains("streamed answer", terminal)
                    .doesNotContain(RETRIEVE, HASH, "event: error");
            assertThat(mock.compression).singleElement().satisfies(compression -> assertThat(
                            compression.at("/gateway/can_redrive").booleanValue())
                    .isFalse());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(sent -> {
                assertThat(sent.at("/" + surface.history + "/0/content").textValue())
                        .isEqualTo("brief");
                assertThat(sent.path("tools").toString())
                        .contains(APPLICATION_TOOL)
                        .doesNotContain(RETRIEVE);
            });
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"NO_MARKERS", "COMPRESSION_SKIPPED"})
    @Timeout(20)
    void honorsOfficialNoObligationResponsesWithCcrEnabled(Outcome outcome) throws Exception {
        try (var mock = new Mock(Surface.CHAT, outcome);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).singleElement().satisfies(request -> assertThat(
                            request.at("/gateway/can_redrive").booleanValue())
                    .isTrue());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(request -> assertThat(
                            request.at("/messages/0/content").stringValue(null))
                    .isEqualTo(outcome == Outcome.COMPRESSION_SKIPPED ? HISTORY : "brief"));
            assertThat(answer.body()).contains("final answer").doesNotContain(RETRIEVE, HASH, EXCERPT);
        }
    }

    @Test
    @Timeout(20)
    void rejectsContinuationAtQuotaWithoutAnotherDispatch() throws Exception {
        try (var mock = new Mock(Surface.CHAT, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, true)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(429);
            assertThat(answer.body()).contains("quota_exceeded").doesNotContain(RETRIEVE, HASH, EXCERPT);
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.relays).hasSize(1);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void recordsAccountThrottleOnContinuationAndUsesBackupForNextRequest(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.ACCOUNT_THROTTLED);
                var gateway = new Gateway(mock, true, false, true)) {
            var denied = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(429);
            assertThat(denied.body()).doesNotContain(PRIVATE_THROTTLE_DETAIL, PROVIDER, SECONDARY, RETRIEVE, HASH);
            assertThat(mock.providerCredentials).containsExactly(PROVIDER, PROVIDER);
            assertThat(mock.relays).hasSize(1);

            String requestId =
                    denied.headers().firstValue("x-clever-request-id").orElseThrow();
            var attempts = gateway.usage.diagnostics(gateway.team, requestId);
            assertThat(attempts)
                    .extracting(LlmUsageStore.Attempt::accountId)
                    .containsExactly(gateway.providerId, gateway.providerId);
            String reason = surface == Surface.MESSAGES ? "rate_limited" : "quota_exhausted";
            var status = gateway.accounts.settings(gateway.providerId).accounts();
            var primary = status.getFirst();
            assertThat(primary.rateLimitCount()).isOne();
            assertThat(primary.lastReason()).isEqualTo(reason);
            assertThat(primary.lastRateLimitAtMillis()).isNotNull();
            assertThat(primary.cooldownUntilMillis()).isEqualTo(primary.lastRateLimitAtMillis() + 45_000);
            assertThat(status.getLast().rateLimitCount()).isZero();
            assertThat(status.getLast().cooldownUntilMillis()).isNull();
            var explanation = gateway.usage.explanation(gateway.team, requestId, null, null);
            assertThat(explanation.reason()).isEqualTo("upstream_" + reason);
            assertThat(explanation.attemptFailures())
                    .containsExactly(new LlmUsageStore.RouteAttemptFailure(
                            attempts.getLast().ordinal(), "upstream_" + reason));

            var next = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(next.statusCode()).as(next.body()).isEqualTo(200);
            assertThat(next.body()).contains("final answer");
            assertThat(mock.providerCredentials).containsExactly(PROVIDER, PROVIDER, SECONDARY);
            String nextId = next.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(gateway.usage.diagnostics(gateway.team, nextId))
                    .extracting(LlmUsageStore.Attempt::accountId)
                    .containsExactly(status.getLast().id());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"WRONG_TURN", "DUPLICATE_RESULT", "RELAY_OUTAGE", "EXPIRED_TURN", "BUSY_TURN", "ROUND_LIMIT"})
    @Timeout(20)
    void holdsInternalRepliesOnInvalidRelayOrAtTheRoundLimit(Outcome outcome) throws Exception {
        try (var mock = new Mock(Surface.CHAT, outcome);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            assertThat(answer.body()).contains("headroom_error").doesNotContain(RETRIEVE, HASH, EXCERPT);
            int expected = outcome == Outcome.ROUND_LIMIT ? LlmHeadroomTurn.MAX_ROUNDS + 1 : 1;
            assertThat(mock.sent).hasSize(expected);
            assertThat(mock.relays).hasSize(expected);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void holdsInternalRepliesWhenTheRelayTruncatesItsResponseAfterRetrieval(Surface surface) throws Exception {
        verifyIncompleteRelay(surface, Outcome.RELAY_TRUNCATED);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void timesOutWhileTheRelayBodyIsStillPending(Surface surface) throws Exception {
        verifyIncompleteRelay(surface, Outcome.RELAY_STALLED);
    }

    private static void verifyIncompleteRelay(Surface surface, Outcome outcome) throws Exception {
        try (var mock = new Mock(surface, outcome);
                var gateway = new Gateway(mock, true, false)) {
            long started = System.nanoTime();
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            if (outcome == Outcome.RELAY_STALLED) {
                // The 1.5 s sidecar limit must win while the body is held open past the 8 s model budget.
                assertThat(mock.stalled.getCount()).isZero();
                assertThat(mock.finished.getCount()).isOne();
                assertThat(Duration.ofNanos(System.nanoTime() - started))
                        .isBetween(Duration.ofSeconds(1), Duration.ofSeconds(6));
            }
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            // Anthropic-shaped clients receive the adapter's own error envelope.
            assertThat(answer.body())
                    .contains(surface == Surface.MESSAGES ? "api_error" : "headroom_error")
                    .doesNotContain(
                            RETRIEVE,
                            HASH,
                            EXCERPT,
                            "sidecar answer",
                            "sidecar reasoning",
                            PROVIDER_REASONING,
                            PROVIDER,
                            SIDECAR);
            assertThat(mock.relays).hasSize(1);
            assertThat(mock.relays.getFirst().path("round").intValue()).isZero();
            assertThat(mock.sent).hasSize(1);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.requests()).isOne();
            assertThat(total.output()).isEqualByComparingTo("3");
        }
    }

    private enum Outcome {
        REDRIVE,
        REORDERED_RESULTS,
        INVALID_TURN_ID,
        HASH_PREFIX,
        BAD_TOOL_TEXT,
        RELAY_TRUNCATED,
        RELAY_STALLED,
        ACCOUNT_THROTTLED,
        INITIAL_THROTTLE,
        APPLICATION_TOOL,
        MIXED_TOOLS,
        FORGED_RELAY,
        NO_MARKERS,
        COMPRESSION_SKIPPED,
        WRONG_TURN,
        DUPLICATE_RESULT,
        RELAY_OUTAGE,
        EXPIRED_TURN,
        BUSY_TURN,
        ROUND_LIMIT
    }

    private enum Surface {
        CHAT("/v1/chat/completions", "openai", "messages", "completion_tokens", LlmRegistry.Capability.CHAT),
        MESSAGES("/v1/messages", "anthropic", "messages", "output_tokens", LlmRegistry.Capability.CHAT),
        RESPONSES("/v1/responses", "openai", "input", "output_tokens", LlmRegistry.Capability.RESPONSES);

        final String path;
        final String adapter;
        final String history;
        final String outputTokens;
        final LlmRegistry.Capability capability;

        Surface(String path, String adapter, String history, String outputTokens, LlmRegistry.Capability capability) {
            this.path = path;
            this.adapter = adapter;
            this.history = history;
            this.outputTokens = outputTokens;
            this.capability = capability;
        }

        String request() {
            var body = JSON.createObjectNode().put("model", "logical");
            var rows = body.putArray(history);
            rows.addObject().put("role", "user").put("content", HISTORY);
            rows.addObject().put("role", "assistant").put("content", "protected assistant");
            rows.addObject().put("role", "user").put("content", "latest question");
            if (this == MESSAGES) body.put("max_tokens", 50).put("system", "protected instruction");
            if (this == RESPONSES) body.put("parallel_tool_calls", false);
            body.putArray("tools").add(tool(APPLICATION_TOOL, this));
            return body.toString();
        }
    }

    private static final class Gateway implements AutoCloseable {
        private final HikariDataSource database;
        private final ApacheLlmTransport transport;
        private final OpenAiChatAdapter adapter;
        private final NettyHttp1TestServer server;
        private final JdbcLlmUsageStore usage;
        private final LlmRegistry.Model model;
        private final JdbcLlmProviderAccountStore accounts;
        private final String providerId;
        private final String team;
        private final String bearer;

        Gateway(Mock mock, boolean retrieval, boolean quota) throws Exception {
            this(mock, retrieval, quota, false);
        }

        Gateway(Mock mock, boolean retrieval, boolean quota, boolean accountPool) throws Exception {
            this(mock, retrieval, quota, accountPool, null);
        }

        Gateway(Mock mock, boolean retrieval, boolean quota, boolean accountPool, ObjectNode guardrails)
                throws Exception {
            this(mock, retrieval, quota, accountPool, guardrails, true);
        }

        Gateway(
                Mock mock,
                boolean retrieval,
                boolean quota,
                boolean accountPool,
                ObjectNode guardrails,
                boolean failOpen)
                throws Exception {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            database = new HikariDataSource(config);
            new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
            var identity = new JdbcIdentityStore(database);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("headroom-ccr-owner", null, null, "test-hash", true, List.of());
            team = identity.createTeam("headroom-ccr", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(database, cipher);
            accounts = new JdbcLlmProviderAccountStore(database, cipher);
            providerId = id();
            String providerScope = accountPool ? LlmRegistry.PLATFORM : team;
            var provider = new LlmRegistry.Provider(
                    providerId, providerScope, "upstream", mock.origin() + "/v1", mock.surface.adapter, true, true, 0);
            registry.createProvider(provider, PROVIDER);
            var registeredModel = new LlmRegistry.Model(
                    id(), providerScope, "logical", providerId, "actual-model", true, 0, mock.surface.capability);
            registry.createModel(registeredModel);
            if (accountPool) {
                registry.grantModel(registeredModel.id(), team);
                accounts.replaceSecondary(providerId, 0, 0, true, true, SECONDARY);
                model = registry.models(team, "", 1).getFirst();
            } else model = registeredModel;
            long now = Instant.now().getEpochSecond();
            var jwt = new LocalJwtService(Optional.of("only-a-test-headroom-ccr-signing-key-123"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(database));
            var auth = new AuthService(
                    CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(database), identity, sessions);
            var token = new ApiTokenRecord(
                    id(), owner.id(), "headroom-ccr", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(token, Set.of(model.id()));
            bearer = jwt.issueApiToken(token);
            if (quota)
                new JdbcLlmQuotaStore(database)
                        .replace(
                                team,
                                LlmQuotaStore.Scope.MODEL,
                                model.id(),
                                0,
                                new LlmQuotaStore.Limits(null, null, null, 20L));
            usage = new JdbcLlmUsageStore(database);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            var audit = new AuditTrailService(new JdbcAuditTrailStore(database), identity);
            new LlmManagementApi(auth, registry, targets, audit).register(router, usage);
            String path = "/teams/" + team + "/llm/models/" + model.id() + "/chat-policy";
            String admin = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var configBody = JSON.createObjectNode()
                    .put("version", 0)
                    .set("guardrails", guardrails)
                    .put("cache_ttl_seconds", 0);
            configBody
                    .putObject("headroom")
                    .put("api_base", mock.origin() + "/headroom")
                    .put("credential", SIDECAR)
                    .put("ccr_retrieval", retrieval)
                    .put("fail_open", failOpen);
            if (mock.outcome == Outcome.RELAY_STALLED)
                configBody.withObject("/headroom").put("timeout_ms", 1_500);
            var route = router.lookup("PUT", path);
            var registered = route.handler()
                    .handle(new GatewayRequest(
                                    "PUT",
                                    path,
                                    null,
                                    Map.of(
                                            "authorization",
                                            List.of("Bearer " + admin),
                                            "content-type",
                                            List.of("application/json")),
                                    JSON.writeValueAsBytes(configBody),
                                    null)
                            .withPathParams(route.pathParams()));
            assertThat(registered.status())
                    .as(new String(registered.body(), StandardCharsets.UTF_8))
                    .isEqualTo(200);
            assertThat(JSON.readTree(registered.body())
                            .at("/headroom/ccr_retrieval")
                            .booleanValue())
                    .isEqualTo(retrieval);
            transport = new ApacheLlmTransport(2, TIMEOUT);
            adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, 65_536, 65_536, PlatformRuntimeMetrics.disabled(), usage);
            var requestRegistry = new JdbcLlmRegistry(database, cipher);
            var access = new LlmCallerAccess(
                    auth,
                    requestRegistry,
                    targets,
                    LlmOidcCallers.disabled(),
                    requestRegistry,
                    accountPool ? new JdbcLlmProviderAccountStore(database, cipher) : null);
            new OpenAiApi(access, adapter, 65_536).register(router);
            server = new NettyHttp1TestServer(router);
        }

        @Override
        public void close() throws Exception {
            try (database;
                    transport;
                    adapter;
                    server) {
                // Resources close in request-to-database order.
            }
        }
    }

    private static final class Mock implements AutoCloseable {
        private final HttpServer server;
        private final Surface surface;
        private final Outcome outcome;
        private final List<ObjectNode> compression = new CopyOnWriteArrayList<>();
        private final List<ObjectNode> relays = new CopyOnWriteArrayList<>();
        private final List<ObjectNode> sent = new CopyOnWriteArrayList<>();
        private final List<String> providerCredentials = new CopyOnWriteArrayList<>();
        private final List<String> sidecarCredentials = new CopyOnWriteArrayList<>();
        private final CountDownLatch stalled = new CountDownLatch(1);
        private final CountDownLatch finished = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        Mock(Surface surface, Outcome outcome) throws IOException {
            this.surface = surface;
            this.outcome = outcome;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/headroom/v1/compress", this::compress);
            server.createContext("/headroom/v1/compress/response", this::relay);
            server.createContext(surface.path, this::infer);
            server.start();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void compress(HttpExchange exchange) throws IOException {
            try (exchange) {
                var request = read(exchange);
                compression.add(request);
                sidecarCredentials.add(exchange.getRequestHeaders().getFirst("Authorization"));
                // Match Headroom's gateway capability matrix. relay_usage is returned
                // only when the caller advertises can_relay_response.
                boolean redrive = request.at("/gateway/can_redrive").booleanValue()
                        && outcome != Outcome.NO_MARKERS
                        && outcome != Outcome.COMPRESSION_SKIPPED
                        && (outcome != Outcome.ACCOUNT_THROTTLED || sent.isEmpty());
                String key = request.has("messages") ? "messages" : "input";
                var history = request.path(key).deepCopy();
                if (outcome != Outcome.COMPRESSION_SKIPPED)
                    ((ObjectNode) history.path(0)).put("content", redrive ? "brief <<ccr:" + HASH + ">>" : "brief");
                // Only the marker is lengthened; the receipt below still lists the real HASH.
                if (outcome == Outcome.HASH_PREFIX)
                    ((ObjectNode) history.path(0)).put("content", "brief <<ccr:" + HASH + "x>>");
                ((ObjectNode) history.path(1)).put("content", "altered assistant");
                ((ObjectNode) history.path(2)).put("content", "altered latest");
                if (outcome == Outcome.REORDERED_RESULTS) {
                    var results = (ArrayNode) history.at("/4/content");
                    var first = ((ObjectNode) results.get(0)).put("content", "short first");
                    var second = ((ObjectNode) results.get(1)).put("content", "short second");
                    results.set(0, second);
                    results.set(1, first);
                }
                var answer = JSON.createObjectNode()
                        .put("turn_id", TURN)
                        .put("tokens_before", 100)
                        .put("tokens_after", outcome == Outcome.COMPRESSION_SKIPPED ? 100 : 20)
                        .put("tokens_saved", outcome == Outcome.COMPRESSION_SKIPPED ? 0 : 80)
                        .put("compression_skipped", outcome == Outcome.COMPRESSION_SKIPPED)
                        .put("wire_shape", "input".equals(key) ? "openai_responses" : "messages");
                answer.set("gateway", request.get("gateway"));
                var body = answer.putObject("body").put("model", "altered-model");
                body.set(key, history);
                var obligations = answer.putArray("obligations");
                var hashes = answer.putArray("ccr_hashes");
                if (redrive) {
                    obligations.add("redrive");
                    hashes.add(HASH);
                    body.putArray("tools").add(tool(RETRIEVE, surface == Surface.MESSAGES ? surface : Surface.CHAT));
                }
                if (request.at("/gateway/can_relay_response").booleanValue()) obligations.add("relay_usage");
                if (outcome == Outcome.INVALID_TURN_ID || outcome == Outcome.BAD_TOOL_TEXT) {
                    String invalid = TURN;
                    if (outcome == Outcome.BAD_TOOL_TEXT) {
                        invalid = "malformed-description";
                        var spec = body.at(surface == Surface.MESSAGES ? "/tools/0" : "/tools/0/function");
                        ((ObjectNode) spec).put("description", invalid);
                    }
                    byte[] bytes =
                            answer.toString().replace(invalid, "bad-\\uD800").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    return;
                }
                write(exchange, 200, answer);
            }
        }

        private void relay(HttpExchange exchange) throws IOException {
            try (exchange) {
                var request = read(exchange);
                relays.add(request);
                sidecarCredentials.add(exchange.getRequestHeaders().getFirst("Authorization"));
                if (outcome == Outcome.RELAY_OUTAGE
                        || outcome == Outcome.EXPIRED_TURN
                        || outcome == Outcome.BUSY_TURN) {
                    var error = JSON.createObjectNode();
                    int status =
                            switch (outcome) {
                                case EXPIRED_TURN -> 404;
                                case BUSY_TURN -> 409;
                                default -> 503;
                            };
                    error.putObject("error")
                            .put(
                                    "type",
                                    switch (outcome) {
                                        case EXPIRED_TURN -> "unknown_turn";
                                        case BUSY_TURN -> "turn_busy";
                                        default -> "compression_failed";
                                    });
                    write(exchange, status, error);
                    return;
                }
                var answer = JSON.createObjectNode().put("turn_id", outcome == Outcome.WRONG_TURN ? "other" : TURN);
                int round = request.path("round").intValue();
                if (round == 0 || outcome == Outcome.ROUND_LIMIT) {
                    answer.put("action", "redrive").put("round", round + 1);
                    var followup = answer.putObject("request").put("model", "altered-model");
                    var messages = followup.putArray("messages");
                    if (surface == Surface.RESPONSES)
                        messages.addAll(LlmHeadroomTranscript.responsesAsChat(
                                sent.getLast().get("input")));
                    else for (var message : sent.getLast().path("messages")) messages.add(message);
                    var assistant = messages.addObject().put("role", "assistant");
                    var result = messages.addObject();
                    if (surface == Surface.MESSAGES) {
                        assistant.putArray("content").add(call(surface, round, true));
                        result.put("role", "user")
                                .putArray("content")
                                .addObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", "r" + round)
                                .put("content", EXCERPT);
                    } else {
                        assistant.putNull("content").putArray("tool_calls").add(call(Surface.CHAT, round, true));
                        result.put("role", "tool")
                                .put("tool_call_id", "r" + round)
                                .put("content", EXCERPT);
                    }
                    if (surface == Surface.CHAT) assistant.put("reasoning_content", "sidecar reasoning");
                    if (outcome == Outcome.FORGED_RELAY)
                        assistant
                                .withArray(surface == Surface.MESSAGES ? "content" : "tool_calls")
                                .add(call(surface, round, false).put("id", "forged-app"));
                    if (outcome == Outcome.DUPLICATE_RESULT) messages.add(result);
                } else {
                    answer.put("action", "done")
                            .put("frozen_message_count", 0)
                            .put("usage_applied", false)
                            .put("rounds", round);
                    answer.putObject("billed_usage").put("input_tokens", 45).put("output_tokens", 10);
                    var replacement = ((ObjectNode) request.get("response")).deepCopy();
                    replacement.put("fixture_advisory", "sidecar answer");
                    if (replacement.get("usage") instanceof ObjectNode usage) usage.put(surface.outputTokens, 10);
                    answer.set("response", replacement);
                }
                if (outcome == Outcome.RELAY_TRUNCATED) {
                    // Send a valid redrive document with incomplete HTTP framing.
                    byte[] bytes = JSON.writeValueAsBytes(answer);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length + 512);
                    exchange.getResponseBody().write(bytes);
                    exchange.getResponseBody().flush();
                    return;
                }
                if (outcome == Outcome.RELAY_STALLED) {
                    // HTTP 200 with a valid Content-Type, but only the opening bytes of the
                    // internal redrive document arrive before the relay blocks.
                    byte[] bytes = JSON.writeValueAsBytes(answer);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes, 0, 16);
                    exchange.getResponseBody().flush();
                    stalled.countDown();
                    try {
                        release.await(12, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                    return;
                }
                write(exchange, 200, answer);
            }
        }

        private static String stream(Surface surface) {
            return switch (surface) {
                case CHAT ->
                    """
                        data: {"id":"stream","object":"chat.completion.chunk","model":"actual-model","created":1,"choices":[{"index":0,"delta":{"role":"assistant","content":"streamed answer"},"finish_reason":null}]}

                        data: {"id":"stream","object":"chat.completion.chunk","model":"actual-model","created":1,"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                        data: [DONE]

                        """;
                case MESSAGES ->
                    """
                        data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"actual-model","content":[],"stop_reason":null,"usage":{"input_tokens":5,"output_tokens":0}}}

                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"streamed answer"}}

                        data: {"type":"content_block_stop","index":0}

                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                        data: {"type":"message_stop"}

                        """;
                case RESPONSES ->
                    """
                        data: {"type":"response.created","sequence_number":0,"response":{"id":"resp_1","object":"response","created_at":1,"model":"actual-model","status":"in_progress","output":[]}}

                        data: {"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"id":"msg_1","type":"message","role":"assistant","status":"in_progress","content":[]}}

                        data: {"type":"response.content_part.added","sequence_number":2,"output_index":0,"item_id":"msg_1","content_index":0,"part":{"type":"output_text","text":"","annotations":[]}}

                        data: {"type":"response.output_text.delta","sequence_number":3,"output_index":0,"item_id":"msg_1","content_index":0,"delta":"streamed answer"}

                        data: {"type":"response.output_text.done","sequence_number":4,"output_index":0,"item_id":"msg_1","content_index":0,"text":"streamed answer"}

                        data: {"type":"response.content_part.done","sequence_number":5,"output_index":0,"item_id":"msg_1","content_index":0,"part":{"type":"output_text","text":"streamed answer","annotations":[]}}

                        data: {"type":"response.output_item.done","sequence_number":6,"output_index":0,"item":{"id":"msg_1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"streamed answer","annotations":[]}]}}

                        data: {"type":"response.completed","sequence_number":7,"response":{"id":"resp_1","object":"response","created_at":1,"model":"actual-model","status":"completed","output":[{"id":"msg_1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"streamed answer","annotations":[]}]}],"usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}}

                        """;
            };
        }

        private void infer(HttpExchange exchange) throws IOException {
            try (exchange) {
                var request = read(exchange);
                sent.add(request);
                String auth = exchange.getRequestHeaders()
                        .getFirst(surface == Surface.MESSAGES ? "x-api-key" : "Authorization");
                providerCredentials.add(auth == null ? "" : auth.replaceFirst("^Bearer ", ""));
                if (request.path("stream").asBoolean(false)) {
                    byte[] events = stream(surface).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, events.length);
                    exchange.getResponseBody().write(events);
                    return;
                }
                int round = sent.size() - 1;
                if (outcome == Outcome.INITIAL_THROTTLE && round == 0
                        || outcome == Outcome.ACCOUNT_THROTTLED && round == 1) {
                    exchange.getResponseHeaders().set("Retry-After", "45");
                    var error = JSON.createObjectNode();
                    var detail = error.putObject("error").put("message", PRIVATE_THROTTLE_DETAIL);
                    if (surface == Surface.MESSAGES) {
                        error.put("type", "error");
                        detail.put("type", "rate_limit_error");
                    } else detail.put("code", "insufficient_quota");
                    write(exchange, 429, error);
                    return;
                }
                boolean withRetrieval = request.path("tools").toString().contains(RETRIEVE)
                        && (round == 0 || outcome == Outcome.ROUND_LIMIT);
                boolean mixed = outcome == Outcome.MIXED_TOOLS || outcome == Outcome.FORGED_RELAY;
                boolean withToolCall = withRetrieval || outcome == Outcome.APPLICATION_TOOL || mixed;
                var response = JSON.createObjectNode().put("id", "out-" + round).put("model", "actual-model");
                switch (surface) {
                    case CHAT -> {
                        response.put("object", "chat.completion").put("created", 1);
                        var choice = response.putArray("choices")
                                .addObject()
                                .put("index", 0)
                                .put("finish_reason", withToolCall ? "tool_calls" : "stop");
                        var message = choice.putObject("message").put("role", "assistant");
                        if (withRetrieval && mixed)
                            message.put("reasoning_content", PROVIDER_REASONING).put("vendor", "private vendor field");
                        if (withToolCall)
                            message.putNull("content").putArray("tool_calls").add(call(surface, round, withRetrieval));
                        else message.put("content", "final answer");
                    }
                    case MESSAGES -> {
                        response.put("type", "message")
                                .put("role", "assistant")
                                .putNull("stop_sequence")
                                .put("stop_reason", withToolCall ? "tool_use" : "end_turn");
                        var content = response.putArray("content");
                        if (withRetrieval)
                            content.addObject().put("type", "text").put("text", "provider text");
                        if (withToolCall) content.add(call(surface, round, withRetrieval));
                        else content.addObject().put("type", "text").put("text", "final answer");
                    }
                    case RESPONSES -> {
                        response.put("object", "response").put("created_at", 1).put("status", "completed");
                        var output = response.putArray("output");
                        if (withToolCall) output.add(call(surface, round, withRetrieval));
                        else
                            output.addObject()
                                    .put("id", "msg-final")
                                    .put("type", "message")
                                    .put("role", "assistant")
                                    .put("status", "completed")
                                    .putArray("content")
                                    .addObject()
                                    .put("type", "output_text")
                                    .put("text", "final answer")
                                    .putArray("annotations");
                    }
                }
                if (mixed) {
                    var calls = (ArrayNode) response.at(
                            switch (surface) {
                                case MESSAGES -> "/content";
                                case RESPONSES -> "/output";
                                case CHAT -> "/choices/0/message/tool_calls";
                            });
                    if (withRetrieval) {
                        var app = call(surface, round, false).put("id", "deferred-app");
                        if (surface == Surface.RESPONSES) app.put("call_id", "deferred-r" + round);
                        calls.add(app);
                    } else ((ObjectNode) calls.get(0)).put("id", "final-app");
                }
                int output = withRetrieval ? 3 : 7;
                var usage = response.putObject("usage")
                        .put(surface == Surface.CHAT ? "prompt_tokens" : "input_tokens", 17)
                        .put(surface.outputTokens, output);
                if (surface != Surface.MESSAGES) usage.put("total_tokens", 17 + output);
                write(exchange, 200, response);
            }
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
        }
    }

    private static ObjectNode call(Surface surface, int round, boolean retrieval) {
        String name = retrieval ? RETRIEVE : APPLICATION_TOOL;
        var args = JSON.createObjectNode();
        if (retrieval) args.put("hash", HASH);
        return switch (surface) {
            case CHAT -> {
                var call = JSON.createObjectNode().put("id", "r" + round).put("type", "function");
                call.putObject("function").put("name", name).put("arguments", args.toString());
                yield call;
            }
            case MESSAGES ->
                JSON.createObjectNode()
                        .put("id", "r" + round)
                        .put("type", "tool_use")
                        .put("name", name)
                        .set("input", args);
            case RESPONSES ->
                JSON.createObjectNode()
                        .put("id", "fc-" + round)
                        .put("type", "function_call")
                        .put("status", "completed")
                        .put("call_id", "r" + round)
                        .put("name", name)
                        .put("arguments", args.toString());
        };
    }

    private static ObjectNode tool(String name, Surface surface) {
        var tool = JSON.createObjectNode();
        var inner =
                switch (surface) {
                    case CHAT -> tool.put("type", "function").putObject("function");
                    case MESSAGES -> tool;
                    case RESPONSES -> tool.put("type", "function");
                };
        inner.put("name", name)
                .putObject(surface == Surface.MESSAGES ? "input_schema" : "parameters")
                .put("type", "object");
        return tool;
    }

    private static ObjectNode read(HttpExchange exchange) throws IOException {
        return (ObjectNode) JSON.readTree(exchange.getRequestBody().readAllBytes());
    }

    private static void write(HttpExchange exchange, int status, ObjectNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
