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
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP coverage for caller-facing legacy OpenAI Chat Completions function calling
 * ({@code functions} / {@code function_call}). Exercises request forwarding, buffered and
 * streamed replies, independent interleaved choices, retry settlement, guardrail coverage of
 * JSON-escaped keywords hidden in legacy function arguments (input history and generated output),
 * unsupported translated providers and truncated streams without replay.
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
    void rejectsMalformedContradictoryAndTranslatedLegacyRequestsWithoutDispatch() throws Exception {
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

            var translatedResponse = f.server().post(PATH, f.bearer(), legacyRequest("translated", false));
            assertThat(translatedResponse.statusCode())
                    .as(translatedResponse.body())
                    .isEqualTo(400);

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

    private record StreamedChoice(String name, String arguments, String finish) {}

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
             "bindings":[{"guardrail_id":"guard","scope":"model","scope_id":"%s"}]}
            """
                        .formatted(guarded.id()));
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
        registry.issue(token, Set.of(plain.id(), translated.id(), guarded.id()));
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

    private static LlmUsageStore.Attempt settled(LlmUsageStore usage, String team, String request)
            throws InterruptedException, SQLException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        do {
            var attempts = usage.diagnostics(team, request);
            assertThat(attempts).hasSize(1);
            var first = attempts.getFirst();
            if (!"pending".equals(first.outcome())) return first;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Missing terminal usage");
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
        var model = new LlmRegistry.Model(id(), team, alias, provider.id(), "gpt-fixture", true, 0);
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
