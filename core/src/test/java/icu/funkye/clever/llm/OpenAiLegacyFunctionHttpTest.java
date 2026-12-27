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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.StreamUsageAssertions.settled;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP coverage for caller-facing legacy OpenAI Chat Completions function calling
 * ({@code functions} / {@code function_call}). Exercises request forwarding, buffered and
 * streamed replies, independent interleaved choices, retry settlement, guardrail coverage of
 * JSON-escaped keywords hidden in legacy function arguments (input history and generated output),
 * translated provider streams and truncated streams without replay.
 */
class OpenAiLegacyFunctionHttpTest {
    private static final String PATH = "/v1/chat/completions";

    @Test
    void forwardsLegacyRequestAndServesBufferedAndStreamedFunctionCalls() throws Exception {
        try (var f = fixture()) {
            var request = legacyRequest("plain", false, 1, "{\"q\":\"x\"}");
            f.reply().set(bufferedReply("lookup", "{\"q\":\"x\"}"));

            var buffered = f.server().post(PATH, f.bearer(), request);
            assertThat(buffered.statusCode()).as(buffered.body()).isEqualTo(200);

            var forwarded = f.seen().get();
            assertThat(forwarded.path("function_call").textValue()).isEqualTo("auto");
            assertThat(forwarded.path("functions").get(0).path("name").textValue())
                    .isEqualTo("lookup");
            assertThat(forwarded
                            .path("messages")
                            .get(1)
                            .path("function_call")
                            .path("arguments")
                            .textValue())
                    .isEqualTo("{\"q\":\"x\"}");
            assertThat(forwarded.path("messages").get(2).path("role").textValue())
                    .isEqualTo("function");
            assertThat(forwarded.path("messages").get(2).path("content").textValue())
                    .isEqualTo("sunny");

            var reply = JSON.readTree(buffered.body());
            assertThat(reply.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
            assertThat(reply.at("/choices/0/message/function_call/name").textValue())
                    .isEqualTo("lookup");
            assertThat(reply.at("/choices/0/message/function_call/arguments").textValue())
                    .isEqualTo("{\"q\":\"x\"}");
            var bufferedAttempt = settled(
                    f.usage(),
                    f.team(),
                    buffered.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(bufferedAttempt.outcome()).isEqualTo("SUCCESS");

            var data = chunk(fnChoice(0, null, "lookup", "{\"q\":"));
            var tail = chunk(fnChoice(0, null, null, "\"x\"}"));
            var finish = chunk(fnChoice(0, "function_call", null, null));
            var usage = chunk();
            usage.set("usage", usage(5, 12));
            f.reply().set(sse(data, tail, finish, usage) + "data: [DONE]\n\n");

            var streamed = f.server().post(PATH, f.bearer(), legacyRequest("plain", true));
            assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
            assertThat(streamed.body())
                    .contains("data: [DONE]", "lookup", "function_call")
                    .doesNotContain("error");
            assertThat(streamedFunctions(streamed.body()))
                    .containsEntry(0, new StreamedChoice("lookup", "{\"q\":\"x\"}", "function_call"));
            var streamAttempt = settled(
                    f.usage(),
                    f.team(),
                    streamed.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(streamAttempt.outcome()).isEqualTo("SUCCESS");
            assertThat(streamAttempt.outputTokens()).isEqualTo(12L);
            assertThat(streamAttempt.usageState()).isEqualTo("provider_reported");
        }
    }

    @Test
    void interleavesIndependentChoicesWithoutGuardsAndSettlesUsageOnce() throws Exception {
        try (var f = fixture()) {
            var first = chunk(fnChoice(0, null, "lookup", "{\"q\":"), fnChoice(1, null, "other", "{\"q\":"));
            var second = chunk(fnChoice(1, null, null, "\"y\"}"), fnChoice(0, null, null, "\"x\"}"));
            var finish = chunk(fnChoice(0, "function_call", null, null), fnChoice(1, "function_call", null, null));
            var usage = chunk();
            usage.set("usage", usage(5, 12));
            f.reply().set(sse(first, second, finish, usage) + "data: [DONE]\n\n");

            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", true, 2, "{\"q\":\"x\"}"));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(f.seen().get().path("n").intValue()).isEqualTo(2);
            assertThat(response.body()).contains("data: [DONE]").doesNotContain("guardrail", "error");
            assertThat(streamedFunctions(response.body()))
                    .containsOnly(
                            Map.entry(0, new StreamedChoice("lookup", "{\"q\":\"x\"}", "function_call")),
                            Map.entry(1, new StreamedChoice("other", "{\"q\":\"y\"}", "function_call")));

            var attempt = settled(
                    f.usage(),
                    f.team(),
                    response.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("SUCCESS");
            assertThat(attempt.outputTokens()).isEqualTo(12L);
            assertThat(attempt.usageState()).isEqualTo("provider_reported");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void retriesOnceBeforeAcceptingBufferedLegacyFunction() throws Exception {
        try (var f = fixture()) {
            f.retryOnce().set(true);
            f.reply().set(bufferedReply("lookup", "{\"q\":\"x\"}"));

            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            var reply = JSON.readTree(response.body());
            assertThat(reply.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
            assertThat(reply.at("/choices/0/message/function_call/name").textValue())
                    .isEqualTo("lookup");
            assertThat(reply.at("/choices/0/message/function_call/arguments").textValue())
                    .isEqualTo("{\"q\":\"x\"}");
            assertThat(f.calls()).hasValue(2);

            var attempts = terminal(
                    f.usage(),
                    f.team(),
                    response.headers().firstValue("x-clever-request-id").orElseThrow(),
                    2);
            assertThat(attempts).hasSize(2);
            assertThat(attempts.stream()
                            .filter(a -> "SUCCESS".equals(a.outcome()))
                            .count())
                    .isEqualTo(1);
        }
    }

    @Test
    void separatesCallerAuthenticationFromProviderRejectionAndRetryHints() throws Exception {
        try (var f = fixture()) {
            var upstreamStatus = new AtomicInteger();
            f.upstream().createContext(PATH, exchange -> {
                try (exchange) {
                    f.calls().incrementAndGet();
                    f.seen().set(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                    var headers = exchange.getResponseHeaders();
                    headers.set("X-Request-Id", "provider-only-id");
                    headers.set("Request-Id", "provider-only-alternate");
                    headers.set("X-Clever-Request-Id", "provider-only-conflict");
                    int status = upstreamStatus.get();
                    byte[] body;
                    if (status == 401) {
                        headers.set("Content-Type", "text/plain");
                        body = bytes(
                                """
                                {"error":{"message":"Incorrect API key provided: provider-only-detail",
                                 "type":"invalid_request_error","code":"invalid_api_key"}}
                                """);
                    } else {
                        headers.set("Content-Type", "application/json");
                        headers.set("Retry-After", "30");
                        body = bytes(
                                """
                                {"error":{"message":"slow down","type":"rate_limit_error"}}
                                """);
                    }
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            // The guarded alias uses the default no-retry policy.
            var request = plainRequest("guarded", false);
            var denied = f.server().post(PATH, null, request);
            assertThat(denied.statusCode()).isEqualTo(401);
            assertThat(JSON.readTree(denied.body()).at("/error/code").textValue())
                    .isEqualTo("invalid_api_key");
            assertThat(f.calls()).hasValue(0);
            String previous = denied.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(f.usage().diagnostics(f.team(), previous)).isEmpty();

            for (int status : List.of(401, 429)) {
                upstreamStatus.set(status);
                int before = f.calls().get();
                var response = f.server().post(PATH, f.bearer(), request);
                assertThat(f.calls()).hasValue(before + 1);
                assertThat(f.seen().getAndSet(null).path("model").textValue()).isEqualTo("gpt-fixture");
                assertThat(response.statusCode()).as(response.body()).isEqualTo(status == 401 ? 502 : 429);
                assertThat(JSON.readTree(response.body()).at("/error/code").textValue())
                        .isEqualTo(status == 401 ? "upstream_error" : "upstream_rate_limit");
                assertThat(response.body()).doesNotContain("invalid_api_key", "provider-only", "slow down");
                String id = response.headers().firstValue("x-clever-request-id").orElseThrow();
                assertThat(id).isNotEqualTo(previous).doesNotContain("provider-only");
                assertThat(response.headers().allValues("x-clever-request-id")).containsExactly(id);
                assertThat(response.headers().allValues("x-request-id")).containsExactly(id);
                assertThat(response.headers().allValues("request-id")).isEmpty();
                assertThat(response.headers().allValues("retry-after")).isEmpty();
                var attempt = settled(f.usage(), f.team(), id);
                assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
                assertThat(attempt.totalTokens()).isNull();
                previous = id;
            }
        }
    }

    @Test
    void rejectsEscapedKeywordHiddenInLegacyInputArgumentsWithoutDispatch() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("lookup", "{\"q\":\"x\"}"));

            var response =
                    f.server().post(PATH, f.bearer(), legacyRequest("guarded", false, 1, "{\"q\":\"\\u0062locked\"}"));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
            assertThat(response.body()).contains("guardrail_blocked").doesNotContain("\\u0062", "62locked", "lookup");
            assertThat(f.calls()).hasValue(0);
        }
    }

    @Test
    void rejectsEscapedKeywordInBufferedLegacyFunctionOutput() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("lookup", "{\"q\":\"\\u0062locked\"}"));

            var response = f.server().post(PATH, f.bearer(), legacyRequest("guarded", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
            assertThat(response.body())
                    .contains("guardrail_blocked")
                    .doesNotContain("\\u0062", "62locked", "arguments");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void rejectsEscapedKeywordSplitAcrossStreamedLegacyFunctionOutput() throws Exception {
        try (var f = fixture()) {
            var first = chunk(fnChoice(0, null, "lookup", "{\"q\":\"\\u00"));
            var second = chunk(fnChoice(0, null, null, "62locked\"}"));
            var finish = chunk(fnChoice(0, "function_call", null, null));
            f.reply().set(sse(first, second, finish) + "data: [DONE]\n\n");

            var response = f.server().post(PATH, f.bearer(), legacyRequest("guarded", true));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body())
                    .contains("guardrail_blocked")
                    .doesNotContain("arguments", "[DONE]", "\\u0062", "62locked");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void duplicateFinalUsageFailsLegacyStreamWithoutReplay() throws Exception {
        try (var f = fixture()) {
            var call = chunk(fnChoice(0, null, "lookup", "{}"));
            var finish = chunk(fnChoice(0, "function_call", null, null));
            var first = chunk();
            first.set("usage", usage(5, 7));
            var conflicting = chunk();
            conflicting.set("usage", usage(91, 2));
            f.reply().set(sse(call, finish, first, conflicting) + "data: [DONE]\n\n");
            var request = (ObjectNode) JSON.readTree(legacyRequest("plain", true));
            request.putObject("stream_options").put("include_usage", true);
            var reply = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(reply.statusCode()).isEqualTo(200);
            assertThat(reply.body())
                    .contains("\"total_tokens\":12", "upstream_error")
                    .doesNotContain("\"total_tokens\":93", "[DONE]");
            var attempt = settled(
                    f.usage(),
                    f.team(),
                    reply.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(attempt.usageState()).isEqualTo("incomplete");
            assertThat(attempt.inputTokens()).isEqualTo(5L);
            assertThat(attempt.outputTokens()).isEqualTo(7L);
            assertThat(attempt.totalTokens()).isEqualTo(12L);
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void rejectsPrematureUsageBeforeLegacyStreamFinishWithoutReplay() throws Exception {
        try (var f = fixture()) {
            var start = chunk(fnChoice(0, null, "lookup", "{\"q\":\""));
            var continued = chunk(fnChoice(0, null, null, "x\"}"));
            continued.set("usage", usage(91, 2));
            var finish = chunk(fnChoice(0, "function_call", null, null));
            var finalUsage = chunk();
            finalUsage.set("usage", usage(5, 7));
            f.reply().set(sse(start, continued, finish, finalUsage) + "data: [DONE]\n\n");
            var request = (ObjectNode) JSON.readTree(legacyRequest("plain", true));
            request.putObject("stream_options").put("include_usage", true);

            var response = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body())
                    .contains("upstream_error")
                    .doesNotContain("lookup", "arguments", "total_tokens", "[DONE]");
            assertThat(f.calls()).hasValue(1);

            var attempt = settled(
                    f.usage(),
                    f.team(),
                    response.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(attempt.usageState()).isEqualTo("incomplete");
        }
    }

    @Test
    void rejectsBufferedLegacyFunctionWithInconsistentUsageTotal() throws Exception {
        try (var f = fixture()) {
            var reply = (ObjectNode) JSON.readTree(bufferedReply("lookup", "{\"q\":\"x\"}"));
            reply.set("usage", usage(5, 7).put("total_tokens", 11));
            f.reply().set(reply.toString());

            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(502);
            assertThat(response.body()).doesNotContain("lookup", "arguments", "function_call");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void rejectsBufferedLegacyFunctionReplyCarryingRefusalObject() throws Exception {
        try (var f = fixture()) {
            var reply = (ObjectNode) JSON.readTree(bufferedReply("lookup", "{\"q\":\"private-arguments-marker\"}"));
            var message = (ObjectNode) reply.at("/choices/0/message");
            message.putObject("refusal").put("reason", "private-refusal-marker");
            f.reply().set(reply.toString());

            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(502);
            assertThat(response.body())
                    .doesNotContain(
                            "private-refusal-marker",
                            "private-arguments-marker",
                            "lookup",
                            "arguments",
                            "function_call");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void rejectsUnpairedEscapesInBufferedLegacyMessageTextFields() throws Exception {
        try (var f = fixture()) {
            for (String field : List.of("content", "refusal", "reasoning_content", "reasoning_text")) {
                for (String escape : List.of("\\uD800", "\\uDC00")) {
                    int before = f.calls().get();
                    var reply =
                            (ObjectNode) JSON.readTree(bufferedReply("lookup", "{\"q\":\"private-arguments-marker\"}"));
                    ((ObjectNode) reply.at("/choices/0/message")).put(field, "MARK");
                    f.reply().set(reply.toString().replace("MARK", "private-text-marker" + escape));

                    var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false));
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(502);
                    assertThat(response.body())
                            .doesNotContain(
                                    "private-arguments-marker",
                                    "private-text-marker",
                                    "lookup",
                                    "arguments",
                                    "function_call");
                    assertThat(f.calls()).hasValue(before + 1);
                }
            }

            int beforeControl = f.calls().get();
            var control = (ObjectNode) JSON.readTree(bufferedReply("lookup", "{}"));
            ((ObjectNode) control.at("/choices/0/message")).put("content", "MARK");
            f.reply().set(control.toString().replace("MARK", "\\uD83D\\uDE03"));
            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(f.calls()).hasValue(beforeControl + 1);
            assertThat(JSON.readTree(response.body())
                            .at("/choices/0/message/content")
                            .textValue())
                    .isEqualTo("😃");
        }
    }

    @Test
    void rejectsStreamedLegacyFunctionWithInconsistentUsageTotalWithoutReplay() throws Exception {
        try (var f = fixture()) {
            var fragment = chunk(fnChoice(0, null, "lookup", "{}"));
            var finish = chunk(fnChoice(0, "function_call", null, null));
            finish.set("usage", usage(5, 7).put("total_tokens", 11));
            f.reply().set(sse(fragment, finish) + "data: [DONE]\n\n");
            var request = (ObjectNode) JSON.readTree(legacyRequest("plain", true));
            request.putObject("stream_options").put("include_usage", true);

            var response = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body())
                    .contains("upstream_error")
                    .doesNotContain("[DONE]", "arguments", "\"total_tokens\":11");
            assertThat(f.calls()).hasValue(1);

            var attempt = settled(
                    f.usage(),
                    f.team(),
                    response.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(attempt.usageState()).isNotEqualTo("provider_reported");
        }
    }

    @Test
    void rejectsUnpairedEscapesInFunctionHistoryBeforeDispatch() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("lookup", "{}"));
            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false, 1, "{\"q\":[\"\\uD800\"]}"));
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(f.calls()).hasValue(0);
        }
    }

    @Test
    void rejectsUnpairedEscapesInFunctionResultContentBeforeDispatch() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("lookup", "{}"));
            for (String model : List.of("plain", "native")) {
                for (String escape : List.of("\\uD800", "\\uDC00")) {
                    var response = f.server()
                            .post(PATH, f.bearer(), legacyRequest(model, false).replace("sunny", escape));
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
                }
            }
            assertThat(f.calls()).hasValue(0);
        }
    }

    @Test
    void forwardsValidEscapedSurrogatePairInFunctionResultContent() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("lookup", "{}"));
            var emoji = new String(Character.toChars(0x1F603));
            var response = f.server()
                    .post(PATH, f.bearer(), legacyRequest("plain", false).replace("sunny", "\\uD83D\\uDE03"));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(f.calls()).hasValue(1);
            assertThat(f.seen().get().path("messages").get(2).path("content").textValue())
                    .isEqualTo(emoji);
        }
    }

    @Test
    void rejectsUnpairedEscapesInBufferedFunctionArguments() throws Exception {
        try (var f = fixture()) {
            for (String arguments : List.of("{\"obj\":{\"bad\\uDC00\":1}}", "{\"obj\":[\"bad\\uD800\"]}")) {
                f.reply().set(bufferedReply("lookup", arguments));
                var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false));
                assertThat(response.statusCode()).isEqualTo(502);
                assertThat(response.body()).doesNotContain("lookup", "bad", "arguments");
            }
            assertThat(f.calls()).hasValue(2);
        }
    }

    @Test
    void validatesEscapedPairsOnlyAfterReassemblingLegacyArguments() throws Exception {
        try (var f = fixture()) {
            var start = chunk(fnChoice(0, null, "lookup", "{\"q\":\"\\uD83D"));
            var finish = chunk(fnChoice(0, "function_call", null, null));
            f.reply().set(sse(start, chunk(fnChoice(0, null, null, "\\uDE03\"}")), finish) + "data: [DONE]\n\n");
            var ok = f.server().post(PATH, f.bearer(), legacyRequest("plain", true));
            assertThat(streamedFunctions(ok.body()))
                    .containsEntry(0, new StreamedChoice("lookup", "{\"q\":\"\\uD83D\\uDE03\"}", "function_call"));
            f.reply()
                    .set(sse(chunk(contentChoice(0, "partial")), start, chunk(fnChoice(0, null, null, "\"}")), finish)
                            + "data: [DONE]\n\n");
            var bad = f.server().post(PATH, f.bearer(), legacyRequest("plain", true));
            assertThat(bad.statusCode()).isEqualTo(200);
            assertThat(bad.body())
                    .contains("partial", "upstream_error")
                    .doesNotContain("arguments", "lookup", "[DONE]", "D83D");
            assertThat(settled(
                                    f.usage(),
                                    f.team(),
                                    bad.headers()
                                            .firstValue("x-clever-request-id")
                                            .orElseThrow())
                            .outcome())
                    .isEqualTo("UPSTREAM_ERROR");
            assertThat(f.calls()).hasValue(2);
        }
    }

    @Test
    void rejectsUndeclaredFunctionInBufferedReply() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("ghost", "{\"q\":\"x\"}"));

            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(502);
            assertThat(response.body()).doesNotContain("ghost");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void rejectsMalformedContradictoryAndMultiChoiceAnthropicLegacyRequestsWithoutDispatch() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("lookup", "{\"q\":\"x\"}"));

            var malformed = (ObjectNode) JSON.readTree(legacyRequest("plain", false));
            malformed.put("function_call", 123);
            var malformedResponse = f.server().post(PATH, f.bearer(), malformed.toString());
            assertThat(malformedResponse.statusCode())
                    .as(malformedResponse.body())
                    .isEqualTo(400);

            var contradictory = (ObjectNode) JSON.readTree(legacyRequest("plain", false));
            contradictory.putObject("function_call").put("name", "ghost");
            var contradictoryResponse = f.server().post(PATH, f.bearer(), contradictory.toString());
            assertThat(contradictoryResponse.statusCode())
                    .as(contradictoryResponse.body())
                    .isEqualTo(400);

            var translatedResponse = f.server().post(PATH, f.bearer(), legacyRequest("translated", false, 2, "{}"));
            assertThat(translatedResponse.statusCode())
                    .as(translatedResponse.body())
                    .isEqualTo(400);
            assertThat(JSON.readTree(translatedResponse.body())
                            .at("/error/param")
                            .textValue())
                    .isEqualTo("n");

            var vertexResponse = f.server().post(PATH, f.bearer(), legacyRequest("vertex", false));
            assertThat(vertexResponse.statusCode()).as(vertexResponse.body()).isEqualTo(400);
            assertThat(JSON.readTree(vertexResponse.body()).at("/error/param").textValue())
                    .isEqualTo("functions");

            assertThat(f.calls()).hasValue(0);
        }
    }

    @Test
    void rejectsMixedLegacyAndModernToolRequestWithoutDispatch() throws Exception {
        try (var f = fixture()) {
            f.reply().set(bufferedReply("lookup", "{\"q\":\"x\"}"));
            var mixed = (ObjectNode) JSON.readTree(legacyRequest("translated", false));
            mixed.putArray("tools")
                    .addObject()
                    .put("type", "function")
                    .putObject("function")
                    .put("name", "lookup");
            var response = f.server().post(PATH, f.bearer(), mixed.toString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            assertThat(f.calls()).hasValue(0);
        }
    }

    @Test
    void doesNotReplayTruncatedLegacyFunctionStreamAndSettlesUsageOnce() throws Exception {
        try (var f = fixture()) {
            var started = chunk(contentChoice(0, "partial"));
            var truncated = chunk(fnChoice(0, null, "lookup", "{\"q\":\""));
            f.reply().set(sse(started, truncated));

            var response = f.server().post(PATH, f.bearer(), legacyRequest("plain", true));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body())
                    .contains("partial")
                    .contains("upstream_error")
                    .doesNotContain("[DONE]")
                    .doesNotContain("function_call")
                    .doesNotContain("arguments")
                    .doesNotContain("lookup");
            assertThat(f.calls()).hasValue(1);

            var attempt = settled(
                    f.usage(),
                    f.team(),
                    response.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void doesNotReplayPartialOrMultipleNativeAnthropicToolsAndSettlesUsageOnce() throws Exception {
        try (var f = fixture()) {
            f.reply()
                    .set(sse(
                            anthropicMessageStart(),
                            anthropicBlockStart("lookup"),
                            anthropicInputDelta("{\"q\":\"half")));

            var response = f.server().post(PATH, f.bearer(), legacyRequest("translated", true));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body())
                    .contains("upstream_error")
                    .doesNotContain("lookup", "half", "arguments", "[DONE]", "tool_calls", "function_call");
            assertThat(f.calls()).hasValue(1);

            var attempt = settled(
                    f.usage(),
                    f.team(),
                    response.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(f.calls()).hasValue(1);

            f.reply()
                    .set(sse(
                            anthropicMessageStart(),
                            anthropicBlockStart("lookup"),
                            anthropicInputDelta("{\"q\":\"Rome\"}"),
                            anthropicBlockStop(),
                            anthropicBlockStart(1, "toolu2", "lookup"),
                            anthropicInputDelta(1, "{\"q\":\"y\"}"),
                            anthropicBlockStop(1),
                            anthropicMessageDelta(),
                            anthropicMessageStop()));
            var second = f.server().post(PATH, f.bearer(), legacyRequest("translated", true));
            assertThat(second.statusCode()).as(second.body()).isEqualTo(200);
            assertThat(second.body())
                    .contains("upstream_error")
                    .doesNotContain("Rome", "toolu2", "lookup", "arguments", "[DONE]", "tool_calls", "function_call");
            assertThat(f.calls()).hasValue(2);
        }
    }

    @Test
    void translatesLegacyFunctionsToNativeAnthropicAndBackForBufferedAndStreamedCalls() throws Exception {
        try (var f = fixture()) {
            f.reply().set(anthropicToolReply("lookup", "{\"q\":\"Rome\"}"));

            var bufferedRequest = (ObjectNode) JSON.readTree(legacyRequest("native", false));
            var bufferedMessages = (ArrayNode) bufferedRequest.get("messages");
            bufferedMessages
                    .addObject()
                    .put("role", "assistant")
                    .putNull("content")
                    .putObject("function_call")
                    .put("name", "lookup")
                    .put("arguments", "{\"q\":\"rain\"}");
            bufferedMessages
                    .addObject()
                    .put("role", "function")
                    .put("name", "lookup")
                    .put("content", "rainy");
            var buffered = f.server().post(PATH, f.bearer(), bufferedRequest.toString());
            assertThat(buffered.statusCode()).as(buffered.body()).isEqualTo(200);
            assertThat(f.calls()).hasValue(1);

            var forwarded = f.seen().get();
            assertThat(forwarded.has("functions")).isFalse();
            assertThat(forwarded.has("function_call")).isFalse();
            assertThat(forwarded.path("tool_choice").path("type").textValue()).isEqualTo("auto");
            assertThat(forwarded.path("tools").size()).isEqualTo(1);
            assertThat(forwarded.path("tools").get(0).path("name").textValue()).isEqualTo("lookup");
            assertThat(forwarded
                            .path("tools")
                            .get(0)
                            .path("input_schema")
                            .path("type")
                            .textValue())
                    .isEqualTo("object");

            assertThat(forwarded.at("/messages/1/role").textValue()).isEqualTo("assistant");
            assertThat(forwarded.at("/messages/1/content/0/type").textValue()).isEqualTo("tool_use");
            assertThat(forwarded.at("/messages/1/content/0/name").textValue()).isEqualTo("lookup");
            assertThat(forwarded.at("/messages/1/content/0/input/q").textValue())
                    .isEqualTo("x");
            var toolUseId = forwarded.at("/messages/1/content/0/id").textValue();
            assertThat(toolUseId).isNotBlank();
            var secondToolUseId = forwarded.at("/messages/3/content/0/id").textValue();
            assertThat(secondToolUseId).isNotBlank().isNotEqualTo(toolUseId);
            assertThat(forwarded.at("/messages/3/content/0/input/q").textValue())
                    .isEqualTo("rain");
            assertThat(forwarded.at("/messages/4/content/0/tool_use_id").textValue())
                    .isEqualTo(secondToolUseId);
            assertThat(forwarded.at("/messages/4/content/0/content/0/text").textValue())
                    .isEqualTo("rainy");
            assertThat(forwarded.at("/messages/2/role").textValue()).isEqualTo("user");
            assertThat(forwarded.at("/messages/2/content/0/type").textValue()).isEqualTo("tool_result");
            assertThat(forwarded.at("/messages/2/content/0/tool_use_id").textValue())
                    .isEqualTo(toolUseId);
            assertThat(forwarded.at("/messages/2/content/0/content/0/text").textValue())
                    .isEqualTo("sunny");
            assertThat(forwarded.at("/tool_choice/disable_parallel_tool_use").booleanValue())
                    .isTrue();

            var reply = JSON.readTree(buffered.body());
            assertThat(reply.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
            assertThat(reply.at("/choices/0/message/function_call/name").textValue())
                    .isEqualTo("lookup");
            assertThat(reply.at("/choices/0/message/function_call/arguments").textValue())
                    .isEqualTo("{\"q\":\"Rome\"}");
            assertThat(reply.at("/choices/0/message").has("tool_calls")).isFalse();
            var bufferedAttempt = settled(
                    f.usage(),
                    f.team(),
                    buffered.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(bufferedAttempt.outcome()).isEqualTo("SUCCESS");
            assertThat(bufferedAttempt.outputTokens()).isEqualTo(12L);

            f.reply()
                    .set(sse(
                            anthropicMessageStart(),
                            anthropicBlockStart("lookup"),
                            anthropicInputDelta("{\"q\":\""),
                            anthropicInputDelta("Rome\"}"),
                            anthropicBlockStop(),
                            anthropicMessageDelta(),
                            anthropicMessageStop()));
            var streamed = f.server().post(PATH, f.bearer(), legacyRequest("native", true));
            assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
            assertThat(f.calls()).hasValue(2);
            assertThat(streamed.body())
                    .contains("data: [DONE]", "lookup", "function_call")
                    .doesNotContain("tool_calls", "error");
            assertThat(streamedFunctions(streamed.body()))
                    .containsEntry(0, new StreamedChoice("lookup", "{\"q\":\"Rome\"}", "function_call"));
            var streamAttempt = settled(
                    f.usage(),
                    f.team(),
                    streamed.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(streamAttempt.outcome()).isEqualTo("SUCCESS");
            assertThat(streamAttempt.outputTokens()).isEqualTo(12L);
            assertThat(streamAttempt.usageState()).isEqualTo("provider_reported");

            var namedRequest = (ObjectNode) JSON.readTree(legacyRequest("native", true));
            namedRequest.putObject("function_call").put("name", "lookup");
            var namedStream = f.server().post(PATH, f.bearer(), namedRequest.toString());
            assertThat(namedStream.statusCode()).as(namedStream.body()).isEqualTo(200);
            assertThat(f.calls()).hasValue(3);
            assertThat(f.seen().get().at("/tool_choice/type").textValue()).isEqualTo("tool");
            assertThat(f.seen().get().at("/tool_choice/name").textValue()).isEqualTo("lookup");
            assertThat(f.seen()
                            .get()
                            .at("/tool_choice/disable_parallel_tool_use")
                            .booleanValue())
                    .isTrue();
        }
    }

    @Test
    void passesThroughOrdinaryPlainAnthropicText() throws Exception {
        try (var f = fixture()) {
            f.reply().set(anthropicTextReply("hello"));
            var response = f.server().post(PATH, f.bearer(), plainRequest("native", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body()).contains("hello");
            assertThat(f.seen().get().has("functions")).isFalse();
            assertThat(f.seen().get().has("tool_choice")).isFalse();
            assertThat(f.calls()).hasValue(1);

            var replay = (ObjectNode) JSON.readTree(plainRequest("native", false));
            replay.putNull("functions").putNull("function_call");
            var replayMessages = (ArrayNode) replay.get("messages");
            replayMessages
                    .addObject()
                    .put("role", "assistant")
                    .put("content", "hello")
                    .putNull("function_call")
                    .putNull("tool_calls");
            replayMessages.addObject().put("role", "user").put("content", "again");
            var replayed = f.server().post(PATH, f.bearer(), replay.toString());
            assertThat(replayed.statusCode()).as(replayed.body()).isEqualTo(200);
            assertThat(f.seen().get().has("tools")).isFalse();
            assertThat(f.seen().get().at("/messages/1/content/0/text").textValue())
                    .isEqualTo("hello");
            assertThat(f.calls()).hasValue(2);
        }
    }

    @Test
    void rejectsUndeclaredAndMultipleNativeAnthropicToolUseReplies() throws Exception {
        try (var f = fixture()) {
            f.reply().set(anthropicToolReply("ghost", "{\"q\":\"x\"}"));
            var undeclared = f.server().post(PATH, f.bearer(), legacyRequest("native", false));
            assertThat(undeclared.statusCode()).as(undeclared.body()).isEqualTo(502);
            assertThat(undeclared.body()).doesNotContain("ghost");
            assertThat(f.calls()).hasValue(1);

            f.reply().set(anthropicMultiToolReply());
            var multiple = f.server().post(PATH, f.bearer(), legacyRequest("native", false));
            assertThat(multiple.statusCode()).as(multiple.body()).isEqualTo(502);
            assertThat(multiple.body()).doesNotContain("toolu1", "toolu2", "lookup");
            assertThat(f.calls()).hasValue(2);
        }
    }

    @Test
    void doesNotReplayTruncatedGuardedAnthropicStream() throws Exception {
        try (var f = fixture()) {
            f.reply().set(sse(anthropicMessageStart()));
            var response = f.server().post(PATH, f.bearer(), legacyRequest("native", true));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body())
                    .contains("guardrail_unavailable")
                    .doesNotContain("[DONE]", "function_call", "arguments", "lookup");
            assertThat(f.calls()).hasValue(1);
            var attempt = settled(
                    f.usage(),
                    f.team(),
                    response.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
        }
    }

    @Test
    void rejectsEscapedKeywordHiddenInNativeAnthropicHistoryWithoutDispatch() throws Exception {
        try (var f = fixture()) {
            f.reply().set(anthropicToolReply("lookup", "{\"q\":\"Rome\"}"));
            var response =
                    f.server().post(PATH, f.bearer(), legacyRequest("native", false, 1, "{\"q\":\"\\u0062locked\"}"));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
            assertThat(response.body()).contains("guardrail_blocked").doesNotContain("\\u0062", "62locked", "lookup");
            assertThat(f.calls()).hasValue(0);
        }
    }

    @Test
    void rejectsEscapedKeywordInBufferedNativeAnthropicOutput() throws Exception {
        try (var f = fixture()) {
            f.reply().set(anthropicToolReply("lookup", "{\"q\":\"\\u0062locked\"}"));
            var response = f.server().post(PATH, f.bearer(), legacyRequest("native", false));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
            assertThat(response.body())
                    .contains("guardrail_blocked")
                    .doesNotContain("\\u0062", "62locked", "arguments");
            assertThat(f.calls()).hasValue(1);
        }
    }

    @Test
    void rejectsEscapedKeywordSplitAcrossNativeAnthropicInputJsonDelta() throws Exception {
        try (var f = fixture()) {
            f.reply()
                    .set(sse(
                            anthropicMessageStart(),
                            anthropicBlockStart("lookup"),
                            anthropicInputDelta("{\"q\":\"\\u00"),
                            anthropicInputDelta("62locked\"}"),
                            anthropicBlockStop(),
                            anthropicMessageDelta(),
                            anthropicMessageStop()));
            var response = f.server().post(PATH, f.bearer(), legacyRequest("native", true));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body())
                    .contains("guardrail_blocked")
                    .doesNotContain("function_call", "arguments", "[DONE]", "\\u0062", "62locked");
            assertThat(f.calls()).hasValue(1);
        }
    }

    private static String anthropicToolReply(String name, String inputJson) {
        return "{\"type\":\"message\",\"id\":\"msg1\",\"model\":\"claude\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu1\",\"name\":\"" + name + "\",\"input\":"
                + inputJson + "}],\"stop_reason\":\"tool_use\",\"usage\":{\"input_tokens\":5,\"output_tokens\":12}}";
    }

    private static String anthropicMultiToolReply() {
        return "{\"type\":\"message\",\"id\":\"msg1\",\"model\":\"claude\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu1\",\"name\":\"lookup\",\"input\":{\"q\":\"x\"}},"
                + "{\"type\":\"tool_use\",\"id\":\"toolu2\",\"name\":\"lookup\",\"input\":{\"q\":\"y\"}}],"
                + "\"stop_reason\":\"tool_use\",\"usage\":{\"input_tokens\":5,\"output_tokens\":12}}";
    }

    private static String anthropicTextReply(String text) {
        return "{\"type\":\"message\",\"id\":\"msg2\",\"model\":\"claude\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"" + text + "\"}],"
                + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":3,\"output_tokens\":4}}";
    }

    private static ObjectNode anthropicMessageStart() {
        var event = JSON.createObjectNode().put("type", "message_start");
        var message = event.putObject("message")
                .put("id", "msg1")
                .put("type", "message")
                .put("role", "assistant")
                .put("model", "claude");
        message.putArray("content");
        message.putObject("usage").put("input_tokens", 5).put("output_tokens", 0);
        return event;
    }

    private static ObjectNode anthropicBlockStart(int index, String id, String name) {
        var event = JSON.createObjectNode().put("type", "content_block_start").put("index", index);
        event.putObject("content_block")
                .put("type", "tool_use")
                .put("id", id)
                .put("name", name)
                .putObject("input");
        return event;
    }

    private static ObjectNode anthropicBlockStart(String name) {
        return anthropicBlockStart(0, "toolu1", name);
    }

    private static ObjectNode anthropicInputDelta(String partialJson) {
        return anthropicInputDelta(0, partialJson);
    }

    private static ObjectNode anthropicInputDelta(int index, String partialJson) {
        var event = JSON.createObjectNode().put("type", "content_block_delta").put("index", index);
        event.putObject("delta").put("type", "input_json_delta").put("partial_json", partialJson);
        return event;
    }

    private static ObjectNode anthropicBlockStop() {
        return anthropicBlockStop(0);
    }

    private static ObjectNode anthropicBlockStop(int index) {
        return JSON.createObjectNode().put("type", "content_block_stop").put("index", index);
    }

    private static ObjectNode anthropicMessageDelta() {
        var event = JSON.createObjectNode().put("type", "message_delta");
        event.putObject("delta").put("stop_reason", "tool_use");
        event.putObject("usage").put("output_tokens", 12);
        return event;
    }

    private static ObjectNode anthropicMessageStop() {
        return JSON.createObjectNode().put("type", "message_stop");
    }

    private static String plainRequest(String model, boolean stream) {
        var body = JSON.createObjectNode();
        body.put("model", model);
        body.put("stream", stream);
        body.putArray("messages").addObject().put("role", "user").put("content", "hi");
        return body.toString();
    }

    private record StreamedChoice(String name, String arguments, String finish) {}

    private static final String CHOICE_SCORES =
            """
            {"content":[{"token":"Hi","logprob":-0.25,"bytes":[72,105],"top_logprobs":[]}],"refusal":null}
            """;

    @Test
    void projectsOnlyDeclaredCallsAndKnownFieldsFromMixedRefusalChoices() throws Exception {
        try (var f = fixture()) {
            var request = (ObjectNode) JSON.readTree(plainRequest("plain", false));
            request.put("n", 2);
            request.put("logprobs", true);
            var source = (ObjectNode) JSON.readTree(
                    """
                    {"id":"chatcmpl-two","object":"chat.completion","created":1700000000,"model":"private-model",
                     "choices":[
                        {"index":0,"message":{"role":"assistant","content":"Hi","refusal":null,
                         "annotations":[{"type":"url_citation","url_citation":{
                           "url":"https://example.com","title":"ex","start_index":0,"end_index":2}}]},
                         "logprobs":%s,"finish_reason":"stop"},
                        {"index":1,"message":{"role":"assistant","content":null,"refusal":"I can't help with that.",
                         "function_call":{"name":"lookup","arguments":"{\\"q\\":\\"x\\"}"}},
                         "logprobs":null,"finish_reason":"function_call"}],
                     "usage":{"prompt_tokens":9,"completion_tokens":6,"total_tokens":15}}
                    """
                            .formatted(CHOICE_SCORES));
            f.reply().set(source.toString());
            var unauthorized = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(unauthorized.statusCode()).isEqualTo(502);
            assertThat(unauthorized.body())
                    .contains("upstream_error")
                    .doesNotContain("lookup", "example.com", "I can't", "private-model");
            assertThat(f.calls()).hasValue(1);
            assertThat(f.seen().get().has("functions")).isFalse();

            request.putArray("functions")
                    .addObject()
                    .put("name", "lookup")
                    .putObject("parameters")
                    .put("type", "object");
            var allowed = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(allowed.statusCode()).as(allowed.body()).isEqualTo(200);
            var exposed = JSON.readTree(allowed.body());
            assertThat(exposed.path("model").textValue()).isEqualTo("plain");
            assertThat(exposed.at("/choices/0/logprobs/content")).isEqualTo(source.at("/choices/0/logprobs/content"));
            assertThat(exposed.at("/choices/0/message/content").textValue()).isEqualTo("Hi");
            assertThat(exposed.at("/choices/1/message")).isEqualTo(source.at("/choices/1/message"));
            assertThat(exposed.at("/choices/1/finish_reason").textValue()).isEqualTo("function_call");
            assertThat(allowed.body()).doesNotContain("example.com", "annotations", "private-model");
            assertThat(f.seen().get().at("/functions/0/name").textValue()).isEqualTo("lookup");
            var attempt = settled(
                    f.usage(),
                    f.team(),
                    allowed.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(attempt.outcome()).isEqualTo("SUCCESS");
            assertThat(attempt.totalTokens()).isEqualTo(15L);

            var msg = (ObjectNode) source.at("/choices/0/message");
            msg.putObject("annotations").put("private_metadata", "private-marker");
            msg.put("provider_private", "private-marker");
            f.reply().set(source.toString());
            var stripped = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(stripped.statusCode()).isEqualTo(200);
            assertThat(stripped.body()).doesNotContain("private-marker", "provider_private", "annotations");
            assertThat(JSON.readTree(stripped.body()).path("choices")).isEqualTo(exposed.path("choices"));

            msg.put("content", "").put("refusal", "No");
            f.reply().set(source.toString());
            var empty = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(empty.statusCode()).as(empty.body()).isEqualTo(200);
            assertThat(JSON.readTree(empty.body())
                            .at("/choices/0/message/content")
                            .textValue())
                    .isEmpty();
            assertThat(JSON.readTree(empty.body())
                            .at("/choices/0/message/refusal")
                            .textValue())
                    .isEqualTo("No");

            var brokenScores = source.deepCopy();
            ((ObjectNode) brokenScores.at("/choices/0/logprobs/content/0")).put("logprob", "private-marker");
            msg.putObject("refusal").put("reason", "private-marker");
            for (var malformed : List.of(source.toString(), brokenScores.toString(), "", "{}", "[]", "invalid-json")) {
                f.reply().set(malformed);
                var failed = f.server().post(PATH, f.bearer(), request.toString());
                assertThat(failed.statusCode()).isEqualTo(502);
                assertThat(failed.body())
                        .contains("upstream_error")
                        .doesNotContain("private-marker", "invalid-json", "lookup");
            }
            assertThat(f.calls()).hasValue(10);
        }
    }

    @Test
    void streamsIndependentRefusalsAndScoresWithoutLeakingUnrequestedFields() throws Exception {
        try (var f = fixture()) {
            var request = (ObjectNode) JSON.readTree(plainRequest("plain", true));
            request.put("n", 2);
            var first = fnChoice(0, null, "lookup", "");
            ((ObjectNode) first.path("delta")).put("role", "assistant");
            first.set("logprobs", JSON.readTree(CHOICE_SCORES));
            var refusal = JSON.createObjectNode()
                    .put("index", 1)
                    .putNull("finish_reason")
                    .putNull("logprobs");
            var delta = refusal.putObject("delta")
                    .put("role", "assistant")
                    .put("content", "")
                    .put("refusal", "I can't");
            var arguments = fnChoice(0, null, null, "{\"q\":\"x\"}").putNull("logprobs");
            var finish = chunk(fnChoice(0, "function_call", null, null), fnChoice(1, "stop", null, null));
            var calls = sse(chunk(first), chunk(refusal), chunk(arguments), finish) + "data: [DONE]\n\n";
            f.reply().set(calls);
            var denied = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(502);
            assertThat(denied.body()).contains("upstream_error").doesNotContain("lookup", "logprobs", "I can't");
            assertThat(settled(
                                    f.usage(),
                                    f.team(),
                                    denied.headers()
                                            .firstValue("x-clever-request-id")
                                            .orElseThrow())
                            .outcome())
                    .isEqualTo("UPSTREAM_ERROR");
            request.putArray("functions")
                    .addObject()
                    .put("name", "lookup")
                    .putObject("parameters")
                    .put("type", "object");
            var accepted = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(accepted.statusCode()).isEqualTo(200);
            assertThat(accepted.body())
                    .contains("I can't", "data: [DONE]")
                    .doesNotContain("logprobs", "upstream_error");
            assertThat(streamedFunctions(accepted.body()))
                    .containsOnly(Map.entry(0, new StreamedChoice("lookup", "{\"q\":\"x\"}", "function_call")));
            assertThat(f.seen().get().has("logprobs")).isFalse();

            delta.putArray("annotations").addObject().put("type", "private-marker");
            delta.putObject("vendor").put("field", "private-marker");
            request.put("logprobs", true);
            f.reply().set(sse(chunk(first), chunk(refusal), chunk(arguments), finish) + "data: [DONE]\n\n");
            var scores = f.server().post(PATH, f.bearer(), request.toString());
            assertThat(scores.statusCode()).isEqualTo(200);
            assertThat(scores.body())
                    .contains("I can't", "data: [DONE]", "logprobs", "-0.25")
                    .doesNotContain("private-marker", "annotations", "\"vendor\":", "upstream_error");
            assertThat(f.seen().get().path("logprobs").asBoolean(false)).isTrue();
            assertThat(streamedFunctions(scores.body()))
                    .containsOnly(Map.entry(0, new StreamedChoice("lookup", "{\"q\":\"x\"}", "function_call")));
            assertThat(settled(
                                    f.usage(),
                                    f.team(),
                                    scores.headers()
                                            .firstValue("x-clever-request-id")
                                            .orElseThrow())
                            .outcome())
                    .isEqualTo("SUCCESS");

            var badScores = first.deepCopy();
            ((ObjectNode) badScores.at("/logprobs/content/0")).putArray("bytes").add(300);
            delta.putObject("refusal").put("reason", "private-marker");
            String afterFirst = sse(chunk(first), chunk(refusal), finish) + "data: [DONE]\n\n";
            for (var malformed : List.of(
                    sse(chunk(badScores), chunk(arguments), finish) + "data: [DONE]\n\n",
                    afterFirst,
                    "",
                    "data: [DONE]\n\n")) {
                f.reply().set(malformed);
                var failed = f.server().post(PATH, f.bearer(), request.toString());
                assertThat(failed.statusCode()).as(failed.body()).isEqualTo(afterFirst.equals(malformed) ? 200 : 502);
                assertThat(failed.body()).contains("upstream_error").doesNotContain("lookup", "private-marker");
                assertThat(settled(
                                        f.usage(),
                                        f.team(),
                                        failed.headers()
                                                .firstValue("x-clever-request-id")
                                                .orElseThrow())
                                .outcome())
                        .isEqualTo("UPSTREAM_ERROR");
            }
            assertThat(f.calls()).hasValue(7);
        }
    }

    private record Fixture(
            HttpServer upstream,
            AtomicReference<ObjectNode> seen,
            AtomicInteger calls,
            AtomicBoolean retryOnce,
            AtomicReference<String> reply,
            HikariDataSource db,
            ApacheLlmTransport transport,
            OpenAiChatAdapter adapter,
            String team,
            NettyHttp1TestServer server,
            String bearer)
            implements AutoCloseable {
        LlmUsageStore usage() {
            return adapter.usageStore();
        }

        @Override
        public void close() throws Exception {
            server.close();
            adapter.close();
            transport.close();
            db.close();
            upstream.stop(0);
        }
    }

    private static Fixture fixture() throws Exception {
        var seen = new AtomicReference<ObjectNode>();
        var reply = new AtomicReference<String>("");
        var calls = new AtomicInteger();
        var retryOnce = new AtomicBoolean(false);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var body = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                seen.set(body);
                if (retryOnce.getAndSet(false)) {
                    exchange.sendResponseHeaders(429, -1);
                    return;
                }
                byte[] wire = bytes(reply.get());
                exchange.getResponseHeaders()
                        .set(
                                "Content-Type",
                                body.path("stream").asBoolean(false) ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, wire.length);
                exchange.getResponseBody().write(wire);
            }
        });
        upstream.start();
        var timeout = Duration.ofSeconds(5);
        var db = new HikariDataSource(database());
        var transport = new ApacheLlmTransport(1, timeout);
        var adapter = new OpenAiChatAdapter(
                transport, timeout, 65536, 65536, PlatformRuntimeMetrics.disabled(), new JdbcLlmUsageStore(db));
        new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
        var identity = new JdbcIdentityStore(db);
        identity.ensureBuiltInRoles();
        var owner = identity.createUser("legacy-function-user", null, null, "hash", false, List.of());
        var team = identity.createTeam("legacy-function", "", owner.id(), List.of())
                .id();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var registry = new JdbcLlmRegistry(db, cipher);
        var origin = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
        var plain = model(registry, team, "plain", "openai", origin);
        var guarded = model(registry, team, "guarded", "openai", origin);
        var translated = model(registry, team, "translated", "anthropic", origin);
        var nativeAnthropic = model(registry, team, "native", "anthropic", origin);
        var vertex =
                model(registry, team, "vertex", "vertex", origin + "/projects/fixture-project/locations/us-central1");
        registry.replaceFallbacks(
                team,
                plain.id(),
                new LlmRegistry.Fallbacks(
                        0,
                        List.of(),
                        LlmRegistry.RoutingStrategy.FAILOVER,
                        1,
                        new LlmRetryPolicy(0, 1, 0, Set.of(429), 0)));
        var bindings = LlmGuardrailBindings.parse(
                """
            {"definitions":[{"id":"guard","local":{"mode":"enforce",
                "rules":[{"direction":"both","action":"block","literal":"blocked"}]}}],
             "bindings":[{"guardrail_id":"guard","scope":"model","scope_id":"%s"},
                         {"guardrail_id":"guard","scope":"model","scope_id":"%s"}]}
            """
                        .formatted(guarded.id(), nativeAnthropic.id()));
        var jwt = new LocalJwtService(Optional.of("legacy-function-fixture-signing-key-longer-than-32"));
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                new JdbcApiTokenStore(db),
                identity,
                new SessionTokenService(new JdbcSessionTokenStore(db)));
        long now = Instant.now().getEpochSecond();
        var token = new ApiTokenRecord(
                id(), owner.id(), "legacy-function", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(token, Set.of(plain.id(), translated.id(), guarded.id(), nativeAnthropic.id(), vertex.id()));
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
        var bearer = jwt.issueApiToken(token);
        var server = new NettyHttp1TestServer(router);
        return new Fixture(upstream, seen, calls, retryOnce, reply, db, transport, adapter, team, server, bearer);
    }

    private static String legacyRequest(String model, boolean stream) {
        return legacyRequest(model, stream, 1, "{\"q\":\"x\"}");
    }

    private static String legacyRequest(String model, boolean stream, int n, String historyArguments) {
        var body = JSON.createObjectNode();
        body.put("model", model);
        body.put("stream", stream);
        if (n > 1) body.put("n", n);
        body.put("function_call", "auto");
        var functions = body.putArray("functions");
        functions.addObject().put("name", "lookup").putObject("parameters").put("type", "object");
        if (n > 1)
            functions.addObject().put("name", "other").putObject("parameters").put("type", "object");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "weather?");
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putObject("function_call")
                .put("name", "lookup")
                .put("arguments", historyArguments);
        messages.addObject().put("role", "function").put("name", "lookup").put("content", "sunny");
        return body.toString();
    }

    private static String bufferedReply(String name, String arguments) {
        var body = JSON.createObjectNode()
                .put("id", "reply")
                .put("object", "chat.completion")
                .put("created", 1)
                .put("model", "private");
        var message = body.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", "function_call")
                .putObject("message");
        message.put("role", "assistant").putNull("content");
        message.putObject("function_call").put("name", name).put("arguments", arguments);
        return body.toString();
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

    private static ObjectNode fnChoice(int index, String finish, String name, String arguments) {
        var item = JSON.createObjectNode().put("index", index).put("finish_reason", finish);
        var delta = item.putObject("delta");
        if (name != null || arguments != null) {
            var functionCall = delta.putObject("function_call");
            if (name != null) functionCall.put("name", name);
            if (arguments != null) functionCall.put("arguments", arguments);
        }
        return item;
    }

    private static ObjectNode contentChoice(int index, String content) {
        var item = JSON.createObjectNode().put("index", index).putNull("finish_reason");
        item.putObject("delta").put("content", content);
        return item;
    }

    private static Map<Integer, StreamedChoice> streamedFunctions(String body) {
        var names = new HashMap<Integer, String>();
        var arguments = new HashMap<Integer, StringBuilder>();
        var finishes = new HashMap<Integer, String>();
        for (var line : body.split("\n")) {
            if (!line.startsWith("data: ")) continue;
            var payload = line.substring("data: ".length()).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
            var node = JSON.readTree(payload);
            var choices = node.path("choices");
            for (int i = 0; i < choices.size(); i++) {
                var choice = choices.get(i);
                int index = choice.path("index").asInt();
                var functionCall = choice.path("delta").path("function_call");
                if (functionCall.hasNonNull("name"))
                    names.put(index, functionCall.path("name").textValue());
                if (functionCall.hasNonNull("arguments"))
                    arguments
                            .computeIfAbsent(index, key -> new StringBuilder())
                            .append(functionCall.path("arguments").textValue());
                if (choice.hasNonNull("finish_reason"))
                    finishes.put(index, choice.path("finish_reason").textValue());
            }
        }
        var result = new TreeMap<Integer, StreamedChoice>();
        for (var index : names.keySet()) {
            result.put(
                    index,
                    new StreamedChoice(
                            names.get(index),
                            Optional.ofNullable(arguments.get(index))
                                    .map(StringBuilder::toString)
                                    .orElse(""),
                            finishes.get(index)));
        }
        return result;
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

    private static List<LlmUsageStore.Attempt> terminal(LlmUsageStore usage, String team, String request, int expected)
            throws InterruptedException, SQLException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        do {
            var attempts = usage.diagnostics(team, request);
            if (attempts.size() >= expected
                    && attempts.stream().noneMatch(attempt -> "pending".equals(attempt.outcome()))) {
                return attempts;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Missing terminal attempts");
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry, String team, String alias, String adapter, String origin) throws SQLException {
        var provider = new LlmRegistry.Provider(id(), team, alias, origin, adapter, true, true, 0);
        registry.createProvider(provider, "fixture-key");
        var model = new LlmRegistry.Model(
                id(),
                team,
                alias,
                provider.id(),
                "vertex".equals(adapter) ? "gemini-3.5-flash" : "gpt-fixture",
                true,
                0);
        registry.createModel(model);
        return model;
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
