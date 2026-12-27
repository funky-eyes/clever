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
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.StreamUsageAssertions.settled;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiMultiChoiceStreamTest {
    private static final String PATH = "/v1/chat/completions";
    private static final String REQUEST =
            """
            {"model":"%s","n":%d,"stream":true,"stream_options":{"include_usage":%s},
             "messages":[{"role":"user","content":"Answer independently."}]}
            """;

    @Test
    void maintainsSeparateToolCallSlotsPerChoiceIncludingWhenChoicesArriveOutOfOrder() {
        var chunks = chunks(new OpenAiTools.Selection(Set.of("lookup"), 1));
        var second = choice(1, null, null);
        var first = choice(0, null, null);
        addCall(second, "id_second", "{");
        addCall(first, "id_first", "[");
        var started = chunks.transform(chunk(second, first));
        assertThat(started.at("/choices/0/index").intValue()).isOne();
        assertThat(started.at("/choices/1/delta/tool_calls/0/id").textValue()).isEqualTo("id_first");
        var lastSecond = choice(1, "tool_calls", null);
        continueCall(lastSecond, "}");
        chunks.transform(chunk(lastSecond));
        assertThatThrownBy(() -> chunks.project(bytes("[DONE]"))).isInstanceOf(OpenAiApi.Failure.class);
        var lastFirst = choice(0, "tool_calls", null);
        continueCall(lastFirst, "]");
        var terminal = chunk(lastFirst);
        terminal.set("usage", usage(7, 4));
        assertThat(chunks.transform(terminal).at("/usage/total_tokens").longValue())
                .isEqualTo(11);
        assertThat(chunks.counts().output()).isEqualTo(4);
        assertThat(chunks.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
    }

    @Test
    void assignsImplicitIndicesWithinEachChoiceAndKeepsExplicitFragmentsInOtherChoices() {
        var chunks = chunks(new OpenAiTools.Selection(Set.of("lookup"), 2).withCompleteDeltas());
        var whole = choice(1, null, null);
        var explicit = choice(0, null, null);
        addCall(whole, "shared", "{}");
        ((ObjectNode) whole.at("/delta/tool_calls/0")).remove("index");
        addCall(explicit, "shared", "{");
        var first = chunks.transform(chunk(whole, explicit));
        assertThat(first.at("/choices/0/delta/tool_calls/0/index").asInt(-1)).isZero();
        assertThat(first.at("/choices/1/delta/tool_calls/0/index").asInt(-1)).isZero();
        assertThat(whole.at("/delta/tool_calls/0").has("index")).isFalse();

        var next = choice(1, "stop", null);
        addCall(next, "other", "{\"city\":\"京都\"}");
        ((ObjectNode) next.at("/delta/tool_calls/0")).remove("index");
        var end = choice(0, "tool_calls", null);
        continueCall(end, "}");
        var finished = chunks.transform(chunk(end, next));
        assertThat(finished.at("/choices/0/delta/tool_calls/0/index").asInt(-1)).isZero();
        assertThat(finished.at("/choices/1/delta/tool_calls/0/index").asInt(-1)).isOne();
        assertThat(finished.at("/choices/1/finish_reason").stringValue(null)).isEqualTo("tool_calls");
        assertThat(chunks.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
    }

    @Test
    void rejectsDuplicatesForeignIndicesAndInvalidAggregateUsage() {
        for (var invalid : List.of(
                chunk(choice(0, null, "one"), choice(0, null, "duplicate")),
                chunk(choice(2, null, "unexpected")),
                chunk(choice(-1, null, "negative")),
                chunk(choice(1, null, "open")).set("usage", usage(2, 2)),
                chunk())) {
            assertThatThrownBy(() -> chunks(OpenAiTools.Selection.NONE).transform(invalid))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var firstFinished = chunks(OpenAiTools.Selection.NONE);
        firstFinished.transform(chunk(choice(0, "stop", "one")));
        assertThatThrownBy(() -> firstFinished.transform(chunk(choice(0, null, "too late"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        firstFinished.transform(chunk(choice(1, "stop", "two")));
        var badTotal = usage(2, 2).put("total_tokens", 99);
        assertThatThrownBy(() -> firstFinished.transform(chunk().set("usage", badTotal)))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(firstFinished.counts()).isNull();
        firstFinished.transform(chunk().set("usage", usage(2, 2)));
        assertThatThrownBy(() -> firstFinished.transform(chunk().set("usage", usage(5, 5))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void servesOrdinaryChatOnlyAndSettlesAllAcceptedChoicesThroughTheGateway() throws Exception {
        var seen = new AtomicReference<ObjectNode>();
        var reply = new AtomicReference<String>();
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                seen.set(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                byte[] wire = bytes(reply.get());
                exchange.getResponseHeaders()
                        .set(
                                "Content-Type",
                                seen.get().path("stream").asBoolean(false) ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, wire.length);
                exchange.getResponseBody().write(wire);
            }
        });
        upstream.start();
        var timeout = Duration.ofSeconds(5);
        try (var db = new HikariDataSource(database());
                var transport = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(
                        transport,
                        timeout,
                        65536,
                        65536,
                        PlatformRuntimeMetrics.disabled(),
                        new JdbcLlmUsageStore(db))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identity = new JdbcIdentityStore(db);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("multi-choice-user", null, null, "hash", false, List.of());
            String team = identity.createTeam("multi-choice", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            var plain = model(registry, team, "plain", "openai", origin);
            var guarded = model(registry, team, "guarded", "openai", origin);
            var bindings = LlmGuardrailBindings.parse(
                    """
                {"definitions":[{"id":"guard","local":{"mode":"enforce",
                    "rules":[{"direction":"both","action":"block","literal":"blocked"}]}}],
                 "bindings":[{"guardrail_id":"guard","scope":"model","scope_id":"%s"}]}
                """
                            .formatted(guarded.id()));
            var cached = model(registry, team, "cached", "openai", origin);
            var translated = model(registry, team, "translated", "anthropic", origin);
            registry.replaceChatPolicy(cached, new LlmRegistry.ChatPolicy(0, null, 60, null, null, null, null, null));
            var jwt = new LocalJwtService(Optional.of("multi-choice-fixture-signing-key-longer-than-32"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identity,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner.id(), "multi-choice", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(token, Set.of(plain.id(), cached.id(), translated.id(), guarded.id()));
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
            var usage = adapter.usageStore();
            var bearer = jwt.issueApiToken(token);
            try (var gateway = new NettyHttp1TestServer(router)) {
                for (String blocked : List.of("cached", "translated", "guarded")) {
                    var response = gateway.post(PATH, bearer, REQUEST.formatted(blocked, 2, false));
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
                    assertThat(JSON.readTree(response.body()).at("/error/param").textValue())
                            .isEqualTo("n");
                }
                assertThat(calls).hasValue(0);

                reply.set(
                        """
                        {"object":"chat.completion","id":"safe","created":1,"model":"private",
                         "choices":[{"index":0,"finish_reason":"stop",
                          "message":{"role":"assistant","content":"safe"}}]}
                        """);
                var blockedHistory = gateway.post(
                        PATH,
                        bearer,
                        """
                        {"model":"guarded","messages":[{"role":"user","content":"hello"},
                         {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                          "function":{"name":"lookup","arguments":"{\\\"q\\\":\\\"blocked\\\"}"}}]},
                         {"role":"tool","tool_call_id":"call_1","content":"done"}]}
                        """);
                assertThat(blockedHistory.statusCode())
                        .as(blockedHistory.body())
                        .isEqualTo(422);
                assertThat(blockedHistory.body()).contains("guardrail_blocked").doesNotContain("tool_calls");
                assertThat(calls).hasValue(0);

                String toolRequest =
                        """
                        {"model":"guarded","stream":%s,"messages":[{"role":"user","content":"lookup"}],
                         "tools":[{"type":"function","function":{"name":"lookup"}}]}
                        """;
                var completion = JSON.createObjectNode()
                        .put("id", "vendor-id")
                        .put("object", "chat.completion")
                        .put("created", 1)
                        .put("model", "private");
                var message = completion
                        .putArray("choices")
                        .addObject()
                        .put("index", 0)
                        .put("finish_reason", "tool_calls")
                        .putObject("message")
                        .put("role", "assistant")
                        .putNull("content");
                message.putArray("tool_calls")
                        .addObject()
                        .put("id", "call_1")
                        .put("type", "function")
                        .putObject("function")
                        .put("name", "lookup")
                        .put("arguments", "{\"q\":\"blocked\"}");
                reply.set(completion.toString());
                var blockedTool = gateway.post(PATH, bearer, toolRequest.formatted(false));
                assertThat(blockedTool.statusCode()).as(blockedTool.body()).isEqualTo(422);
                assertThat(blockedTool.body()).contains("guardrail_blocked").doesNotContain("tool_calls", "\\\"q\\\"");
                assertThat(calls).hasValue(1);

                var startTool = choice(0, null, null);
                addCall(startTool, "call_1", "{\"q\":\"blo");
                var finishTool = choice(0, "tool_calls", null);
                continueCall(finishTool, "cked\"}");
                reply.set(sse(chunk(startTool), chunk(finishTool)) + "data: [DONE]\n\n");
                var blockedStream = gateway.post(PATH, bearer, toolRequest.formatted(true));
                assertThat(blockedStream.body())
                        .contains("guardrail_blocked")
                        .doesNotContain("tool_calls", "[DONE]", "\\\"q\\\"");
                assertThat(calls).hasValue(2);
                calls.set(0);

                for (int n = 2; n <= 4; n++) {
                    var data = chunk();
                    var finishes = chunk();
                    for (int index = n - 1; index >= 0; index--) {
                        data.withArrayProperty("choices").add(choice(index, null, "word-" + index));
                        finishes.withArrayProperty("choices").add(choice(index, "stop", null));
                    }
                    reply.set(sse(data, finishes, chunk().set("usage", usage(5, 12))) + "data: [DONE]\n\n");
                    var response = gateway.post(PATH, bearer, REQUEST.formatted("plain", n, n == 4));
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                    assertThat(response.body())
                            .contains("data: [DONE]", "word-" + (n - 1))
                            .doesNotContain("error");
                    assertThat(response.body().contains("\"total_tokens\":17")).isEqualTo(n == 4);
                    assertThat(seen.get().path("n").intValue()).isEqualTo(n);
                    assertThat(seen.get().at("/stream_options/include_usage").booleanValue())
                            .isTrue();
                    var settled = settled(
                            usage,
                            team,
                            response.headers().firstValue("x-clever-request-id").orElseThrow());
                    assertThat(settled.outcome()).isEqualTo("SUCCESS");
                    assertThat(settled.outputTokens()).isEqualTo(12L);
                    assertThat(settled.usageState()).isEqualTo("provider_reported");
                }

                var initial = chunk(choice(1, null, "abcd"), choice(0, null, "efgh"));
                reply.set(sse(initial, chunk(choice(0, "stop", null), choice(1, "stop", null))) + "data: [DONE]\n\n");
                var estimated = gateway.post(PATH, bearer, REQUEST.formatted("plain", 2, true));
                assertThat(estimated.statusCode()).isEqualTo(200);
                assertThat(estimated.body()).contains("data: [DONE]").doesNotContain("total_tokens");
                var finished = settled(
                        usage,
                        team,
                        estimated.headers().firstValue("x-clever-request-id").orElseThrow());
                assertThat(finished.outcome()).isEqualTo("SUCCESS");
                assertThat(finished.usageState()).isEqualTo("estimated");
                assertThat(finished.outputTokens()).isEqualTo(2L);

                var duplicate = chunk(choice(0, null, "unaccepted-one"), choice(0, null, "unaccepted-two"));
                reply.set(sse(duplicate));
                assertThat(gateway.post(PATH, bearer, REQUEST.formatted("plain", 2, false))
                                .statusCode())
                        .isEqualTo(502);
                reply.set(sse(initial, chunk(choice(0, "stop", null))) + "data: [DONE]\n\n");
                var response = gateway.post(PATH, bearer, REQUEST.formatted("plain", 2, false));
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body())
                        .contains("abcd", "efgh", "upstream_error")
                        .doesNotContain("[DONE]");
                var partial = settled(
                        usage,
                        team,
                        response.headers().firstValue("x-clever-request-id").orElseThrow());
                assertThat(partial.outcome()).isEqualTo("UPSTREAM_ERROR");
                assertThat(partial.usageState()).isEqualTo("estimated_incomplete");
                assertThat(partial.outputTokens()).isEqualTo(2L);
                assertThat(calls).hasValue(6);

                var buffered =
                        """
                        {"model":"plain","n":2,"messages":[{"role":"user","content":"Two answers"}]}
                        """;
                var result = bufferedChoices();
                reply.set(result.toString());
                var answers = gateway.post(PATH, bearer, buffered);
                assertThat(answers.statusCode()).as(answers.body()).isEqualTo(200);
                assertThat(JSON.readTree(answers.body())
                                .at("/choices/1/message/content")
                                .asText())
                        .isEqualTo("efgh");
                var estimate = settled(
                        usage,
                        team,
                        answers.headers().firstValue("x-clever-request-id").orElseThrow());
                assertThat(estimate.usageState()).isEqualTo("estimated");
                assertThat(estimate.outputTokens()).isEqualTo(2);
                result.set("usage", usage(5, 12));
                reply.set(result.toString());
                var reported = gateway.post(PATH, bearer, buffered);
                assertThat(reported.statusCode()).as(reported.body()).isEqualTo(200);
                assertThat(settled(
                                        usage,
                                        team,
                                        reported.headers()
                                                .firstValue("x-clever-request-id")
                                                .orElseThrow())
                                .outputTokens())
                        .isEqualTo(12);
                assertThat(calls).hasValue(8);

                var price = new LlmSpendStore.Price(
                        LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.TEN, BigDecimal.ONE);
                usage.spend().replacePricing(plain.providerId(), plain.providerModel(), 0, price);
                var split = usage(100, 20).put("total_tokens", 150);
                split.putObject("completion_tokens_details").put("reasoning_tokens", 30);
                var pricedStream = sse(
                        initial, chunk(choice(0, "stop", null), choice(1, "stop", null)), chunk().set("usage", split));
                reply.set(pricedStream + "data: [DONE]\n\n");
                var responseWithReasoning = gateway.post(PATH, bearer, REQUEST.formatted("plain", 2, true));
                assertThat(responseWithReasoning.body())
                        .contains("data: [DONE]", "\"completion_tokens\":20", "\"reasoning_tokens\":30");
                var metered = settled(
                        usage,
                        team,
                        responseWithReasoning
                                .headers()
                                .firstValue("x-clever-request-id")
                                .orElseThrow());
                assertThat(metered.outputTokens()).isEqualTo(50L);
                assertThat(metered.totalTokens()).isEqualTo(150L);
                assertThat(usage.spend().totals(team, null, plain.id(), plain.providerId()))
                        .singleElement()
                        .satisfies(totals -> assertThat(totals.estimated()).isEqualByComparingTo("0.0006"));

                // The provider sent authoritative usage but disconnected before [DONE].
                reply.set(pricedStream);
                var interrupted = gateway.post(PATH, bearer, REQUEST.formatted("plain", 2, false));
                assertThat(interrupted.body()).contains("upstream_error").doesNotContain("total_tokens", "[DONE]");
                var interruptedId =
                        interrupted.headers().firstValue("x-clever-request-id").orElseThrow();
                assertThat(settled(usage, team, interruptedId).usageState()).isEqualTo("incomplete");
                var report = usage.identityUsage(team, 0, 0, interruptedId, LlmUsageStore.AttributionGroup.USER, 1)
                        .getFirst();
                assertThat(report.reported()).isOne();
                assertThat(report.estimated()).isZero();
                assertThat(report.output()).isEqualByComparingTo("50");
                assertThat(report.total()).isEqualByComparingTo("150");
                assertThat(usage.spend().totals(team, null, plain.id(), plain.providerId()))
                        .singleElement()
                        .satisfies(totals -> assertThat(totals.estimated()).isEqualByComparingTo("0.0012"));

                reply.set(
                        """
                        {"object":"chat.completion","id":"legacy-null","created":1,"model":"private",
                         "choices":[{"index":0,"finish_reason":"stop",
                          "message":{"role":"assistant","content":"safe"}}]}
                        """);
                String nullLegacy =
                        """
                        {"model":"guarded","functions":null,"function_call":null,
                         "messages":[{"role":"user","content":"%s"},
                          {"role":"assistant","content":"hello","function_call":null,"tool_calls":null}]}
                        """;
                int beforeLegacy = calls.get();
                var acceptedNull = gateway.post(PATH, bearer, nullLegacy.formatted("hello"));
                assertThat(acceptedNull.statusCode()).as(acceptedNull.body()).isEqualTo(200);
                assertThat(calls).hasValue(beforeLegacy + 1);
                assertThat(seen.get().has("functions")).isFalse();
                assertThat(seen.get().has("function_call")).isFalse();
                assertThat(seen.get().at("/messages/1/function_call").isMissingNode())
                        .isTrue();
                var deniedNull = gateway.post(PATH, bearer, nullLegacy.formatted("blocked"));
                assertThat(deniedNull.statusCode()).as(deniedNull.body()).isEqualTo(422);
                assertThat(calls).hasValue(beforeLegacy + 1);
                var deniedLegacy = gateway.post(
                        PATH, bearer, nullLegacy.formatted("hello").replace("\"functions\":null", "\"functions\":[]"));
                assertThat(deniedLegacy.statusCode()).as(deniedLegacy.body()).isEqualTo(400);
                assertThat(calls).hasValue(beforeLegacy + 1);

                reply.set(
                        """
                        {"type":"message","id":"msg_1","role":"assistant","model":"private",
                         "stop_reason":"end_turn","content":[{"type":"text","text":"safe"}],
                         "usage":{"input_tokens":5,"output_tokens":2}}
                        """);
                var translatedNull = gateway.post(
                        PATH, bearer, nullLegacy.formatted("hello").replace("\"guarded\"", "\"translated\""));
                assertThat(translatedNull.statusCode())
                        .as(translatedNull.body())
                        .isEqualTo(200);
                assertThat(calls).hasValue(beforeLegacy + 2);
                assertThat(seen.get().has("functions")).isFalse();
                assertThat(seen.get().has("function_call")).isFalse();
                assertThat(seen.get().has("tools")).isFalse();
                assertThat(seen.get().at("/messages/1/content/0/text").textValue())
                        .isEqualTo("hello");
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static ObjectNode bufferedChoices() {
        var result = chunk().put("object", "chat.completion");
        for (int i = 0; i < 2; i++) {
            result.withArrayProperty("choices")
                    .addObject()
                    .put("index", i)
                    .put("finish_reason", "stop")
                    .putObject("message")
                    .put("role", "assistant")
                    .put("content", i == 0 ? "abcd" : "efgh");
        }
        return result;
    }

    @Test
    void rejectsMalformedBufferedAlternativesAndInconsistentTotals() {
        for (var index : List.of("-1", "2", "1.1", "null", "4294967297")) {
            var reply = bufferedChoices();
            ((ObjectNode) reply.at("/choices/1")).set("index", JSON.readTree(index));
            assertThatThrownBy(
                            () -> OpenAiChatJson.response(reply, "plain", OpenAiTools.Selection.NONE, null, false, 2))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var badRole = bufferedChoices();
        ((ObjectNode) badRole.at("/choices/1/message")).put("role", "user");
        var badFinish = bufferedChoices();
        ((ObjectNode) badFinish.at("/choices/1")).put("finish_reason", "invalid");
        var inconsistent = bufferedChoices();
        inconsistent.set("usage", usage(7, 4).put("total_tokens", 10));
        for (var reply : List.of(badRole, badFinish, inconsistent)) {
            assertThatThrownBy(
                            () -> OpenAiChatJson.response(reply, "plain", OpenAiTools.Selection.NONE, null, false, 2))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsAudioAndInvalidChoiceCountsBeforeDispatch() {
        var request = OpenAiChatJson.object(bytes(REQUEST.formatted("plain", 2, false)));
        request.putArray("modalities").add("audio");
        request.putObject("audio").put("voice", "alloy").put("format", "pcm16");
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(request.toString())))
                .isInstanceOf(OpenAiApi.Failure.class);
        for (var count : List.of("1.5", "true", "null", "18446744073709551617")) {
            assertThatThrownBy(() -> OpenAiChatJson.request(
                            bytes(REQUEST.formatted("plain", 2, false).replace("\"n\":2", "\"n\":" + count))))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        for (int count : List.of(0, 5)) {
            assertThatThrownBy(() -> new OpenAiStreamChunks(
                            "plain", true, null, OpenAiTools.Selection.NONE, false, null, false, count))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() ->
                        new OpenAiStreamChunks("plain", true, null, OpenAiTools.Selection.NONE, true, null, false, 2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsInvalidDeltasAndImpossibleToolFinishesIndependently() {
        var invalidRole = choice(1, null, null);
        invalidRole.withObjectProperty("delta").put("role", "user");
        var invalidText = choice(1, null, null);
        invalidText.withObjectProperty("delta").put("content", false);
        var legacy = choice(1, null, null);
        legacy.withObjectProperty("delta").putObject("function_call");
        for (var invalid : List.of(
                invalidRole,
                invalidText,
                legacy,
                choice(1, "tool_calls", null),
                choice(1, "invalid", null),
                choice(1, null, null).put("delta", "bad"),
                choice(1, null, null).put("finish_reason", true))) {
            assertThatThrownBy(
                            () -> chunks(OpenAiTools.Selection.NONE).transform(chunk(choice(0, null, "ok"), invalid)))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var selection = new OpenAiTools.Selection(Set.of("lookup"), 1);
        var badStop = choice(0, "stop", null);
        addCall(badStop, "call", "{}");
        assertThatThrownBy(() -> chunks(selection).transform(chunk(badStop))).isInstanceOf(OpenAiApi.Failure.class);
    }

    private static OpenAiStreamChunks chunks(OpenAiTools.Selection selection) {
        return new OpenAiStreamChunks("public", true, null, selection, false, null, false, 2);
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry, String team, String alias, String adapter, String origin) throws SQLException {
        var provider = new LlmRegistry.Provider(id(), team, alias, origin, adapter, true, true, 0);
        registry.createProvider(provider, "fixture-key");
        var model = new LlmRegistry.Model(id(), team, alias, provider.id(), "gpt-fixture", true, 0);
        registry.createModel(model);
        return model;
    }

    private static ObjectNode chunk(ObjectNode... choices) {
        var body = JSON.createObjectNode()
                .put("id", "vendor-id")
                .put("object", "chat.completion.chunk")
                .put("created", 1)
                .put("model", "private");
        body.putArray("choices").addAll(List.of(choices));
        return body;
    }

    private static ObjectNode choice(int index, String finish, String content) {
        var item = JSON.createObjectNode().put("index", index).put("finish_reason", finish);
        var delta = item.putObject("delta");
        if (content != null) delta.put("content", content);
        return item;
    }

    private static void addCall(ObjectNode choice, String id, String fragment) {
        choice.withObjectProperty("delta")
                .putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .put("id", id)
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", fragment);
    }

    private static void continueCall(ObjectNode choice, String fragment) {
        choice.withObjectProperty("delta")
                .putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .putObject("function")
                .put("arguments", fragment);
    }

    private static ObjectNode usage(long in, long out) {
        return JSON.createObjectNode()
                .put("prompt_tokens", in)
                .put("completion_tokens", out)
                .put("total_tokens", in + out);
    }

    private static String sse(ObjectNode... values) {
        var events = new StringBuilder();
        for (var value : values) events.append("data: ").append(value).append("\n\n");
        return events.toString();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static HikariConfig database() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return config;
    }
}
