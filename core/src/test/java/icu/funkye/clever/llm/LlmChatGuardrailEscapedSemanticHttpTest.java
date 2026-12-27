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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static icu.funkye.clever.llm.LlmChatGuardrails.Outcome.BLOCK;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issues #458 (input) and #456 (output): a forbidden word hidden behind JSON string escapes inside a tool call's
 * arguments must be seen by the SEMANTIC guardrail through the real gateway wiring (Netty, OpenAiApi,
 * LlmChatGuardrails with a Scope, LlmSemanticGuardrail and a loopback embedding provider).
 *
 * <p>The escape text is built from character code 92 so no Java backslash-u escape appears in this source.
 */
class LlmChatGuardrailEscapedSemanticHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String EMBEDDINGS = "/v1/embeddings";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String WORD = "FORBIDDENWORD";
    private static final String BS = String.valueOf((char) 92);
    private static final String RESOLVED_ARGUMENTS = "{\"q\":\"" + WORD + "\"}";
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-escaped-semantic-signing-key-123"));

    @Test
    @Timeout(30)
    void exactDenyDoesNotBlockADifferentDirectionRoundedToOne() throws Exception {
        try (var fixture = new Fixture("enforce", null, 0, null, 1)) {
            var input = request();
            var message =
                    input.putArray("messages").addObject().put("role", "user").put("content", "near direction");
            assertThat(message(fixture.post(input.toString()))).isEqualTo("answer");
            assertThat(fixture.chatHits).hasValue(1);
            message.put("content", "same direction");
            assertThat(json(fixture.post(input.toString()), 422)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_blocked");
            assertThat(fixture.chatHits).hasValue(1);
        }
    }

    // 1. INPUT, buffered JSON history.
    @Test
    @Timeout(30)
    void bufferedInputBlocksEscapedWordInHistoryAndNeverCallsChat() throws Exception {
        try (var fixture = new Fixture("enforce", null, 0)) {
            var reply = fixture.post(inputHistoryEscaped());

            assertThat(json(reply, 422).at("/error/code").asText()).isEqualTo("guardrail_blocked");
            assertThat(fixture.chatHits).hasValue(0);
            assertThat(fixture.embeddingInputs).contains(RESOLVED_ARGUMENTS);
            assertThat(fixture.embeddingInputs)
                    .noneSatisfy(text -> assertThat(text).contains(escapedArguments()));
        }
    }

    // 2. INPUT with latest_turn.
    @Test
    @Timeout(30)
    void latestTurnSkipsEarlierToolCallButBlocksOneInsideTheTurn() throws Exception {
        try (var fixture = new Fixture("enforce", "latest_turn", 0)) {
            assertThat(message(fixture.post(latestTurnEarlier()))).isEqualTo("answer");
            assertThat(fixture.chatHits).hasValue(1);
            assertThat(fixture.embeddingInputs)
                    .noneSatisfy(text -> assertThat(text).contains(RESOLVED_ARGUMENTS));

            assertThat(json(fixture.post(latestTurnInside()), 422)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_blocked");
            assertThat(fixture.chatHits).hasValue(1);
        }
    }

    // 3. OUTPUT, buffered JSON.
    @Test
    @Timeout(30)
    void bufferedOutputBlocksEscapedWordInToolCallArguments() throws Exception {
        try (var fixture = new Fixture("enforce", null, 0)) {
            fixture.chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::toolCallCompletion;

            var reply = fixture.post(outputRequest());

            assertThat(json(reply, 422).at("/error/code").asText()).isEqualTo("guardrail_blocked");
            assertThat(fixture.chatHits).hasValue(1);
            assertThat(fixture.embeddingInputs).contains(RESOLVED_ARGUMENTS);
        }
    }

    // 4. OUTPUT, SSE split mid-escape.
    @Test
    @Timeout(30)
    void streamedOutputBlocksEscapedWordSplitAcrossFrames() throws Exception {
        try (var fixture = new Fixture("enforce", null, 0)) {
            fixture.chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::streamToolCall;

            var reply = fixture.post(outputStreamRequest());

            assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
            assertThat(reply.body()).contains("guardrail_blocked").doesNotContain(WORD, RESOLVED_ARGUMENTS, "[DONE]");
            assertThat(fixture.chatHits).hasValue(1);
            assertThat(fixture.embeddingInputs).contains(RESOLVED_ARGUMENTS);
        }
    }

    // 5. Monitor mode delivers both directions and records BLOCK events.
    @Test
    @Timeout(30)
    void monitorModeDeliversTheSameRequestsAndRecordsBlockEvents() throws Exception {
        try (var fixture = new Fixture("monitor", null, 0)) {
            fixture.chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::toolCallCompletion;

            var reply = fixture.post(monitorRequest());

            assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
            assertThat(fixture.chatHits).hasValue(1);
            assertThat(fixture.events)
                    .containsExactly(
                            new LlmChatGuardrails.Event(INPUT, MONITOR, BLOCK),
                            new LlmChatGuardrails.Event(OUTPUT, MONITOR, BLOCK));
        }
    }

    // 6. Failure policy: an embedding outage answers guardrail_unavailable and does not retry the chat call.
    @Test
    @Timeout(30)
    void embeddingOutageOnTheResolvedWordAnswersGuardrailUnavailable() throws Exception {
        try (var fixture = new Fixture("enforce", null, 0)) {
            fixture.outage = RESOLVED_ARGUMENTS;
            assertThat(json(fixture.post(inputHistoryEscaped()), 503)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_unavailable");
            assertThat(fixture.chatHits).hasValue(0);

            fixture.chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::toolCallCompletion;
            assertThat(json(fixture.post(outputRequest()), 502)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_unavailable");
            assertThat(fixture.chatHits).hasValue(1);
        }
    }

    // 7. Cache: a blocked input is never served from or stored in the response cache.
    @Test
    @Timeout(30)
    void blockedInputIsNeverCachedAndCausesNoChatDispatch() throws Exception {
        try (var fixture = new Fixture("enforce", null, 60)) {
            var body = inputHistoryEscaped();

            assertThat(json(fixture.post(body), 422).at("/error/code").asText()).isEqualTo("guardrail_blocked");
            var second = fixture.post(body);
            assertThat(json(second, 422).at("/error/code").asText()).isEqualTo("guardrail_blocked");
            assertThat(second.headers().firstValue("x-clever-cache")).isEmpty();
            assertThat(fixture.chatHits).hasValue(0);
        }
    }

    // 8. INPUT through the external inspector, with the real wiring.
    @Test
    @Timeout(30)
    void inputExternalInspectionReceivesTheResolvedArgumentsAndBlocks() throws Exception {
        try (var fixture = new Fixture("enforce", null, 0, INPUT)) {
            assertThat(json(fixture.post(inputHistoryEscaped()), 422)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_blocked");
            assertThat(fixture.chatHits).hasValue(0);
            assertThat(fixture.embeddingHits).hasValue(0);
            assertThat(fixture.analyzed).containsExactly("hello", "lookup", RESOLVED_ARGUMENTS, "done");

            // Without an escape the arguments go out as they stand, and nothing else is added.
            fixture.analyzed.clear();
            assertThat(json(fixture.post(inputHistoryPlain()), 422)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_blocked");
            assertThat(fixture.analyzed).containsExactly("hello", "lookup", RESOLVED_ARGUMENTS, "done");
        }
    }

    @Test
    @Timeout(30)
    void externalLatestTurnExcludesEarlierCallsAndChecksTrailingArguments() throws Exception {
        try (var fixture = new Fixture("enforce", "latest_turn", 0, INPUT)) {
            assertThat(message(fixture.post(latestTurnEarlier()))).isEqualTo("answer");
            assertThat(fixture.analyzed).containsExactly("hi");
            fixture.analyzed.clear();
            assertThat(json(fixture.post(latestTurnInside()), 422)
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_blocked");
            assertThat(fixture.analyzed).containsExactly("go", "lookup", RESOLVED_ARGUMENTS);
            assertThat(fixture.chatHits).hasValue(1);
            assertThat(fixture.embeddingHits).hasValue(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(30)
    void externalOutputWithholdsBufferedAndStreamedCallsOnMatchOrOutage(boolean outage) throws Exception {
        try (var fixture = new Fixture("enforce", null, 0, OUTPUT)) {
            if (outage) fixture.outage = RESOLVED_ARGUMENTS;
            String code = outage ? "guardrail_unavailable" : "guardrail_blocked";
            var event = new LlmChatGuardrails.Event(OUTPUT, ENFORCE, outage ? LlmChatGuardrails.Outcome.ERROR : BLOCK);
            fixture.chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::toolCallCompletion;
            var buffered = fixture.post(outputRequest());
            assertThat(json(buffered, outage ? 502 : 422).at("/error/code").asText())
                    .isEqualTo(code);
            assertThat(buffered.body()).doesNotContain(WORD, "call_1", "lookup", "arguments");
            assertThat(fixture.chatHits).hasValue(1);
            assertThat(fixture.analyzed).containsExactly(RESOLVED_ARGUMENTS);
            assertThat(fixture.events).containsExactly(event);

            fixture.chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::streamToolCall;
            var stream = fixture.post(outputStreamRequest());
            assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
            assertThat(stream.body())
                    .contains(code)
                    .doesNotContain(WORD, "tool_calls", "call_1", "arguments", "lookup", "[DONE]");
            assertThat(fixture.chatHits).hasValue(2);
            assertThat(fixture.embeddingHits).hasValue(0);
            assertThat(fixture.analyzed).containsExactly(RESOLVED_ARGUMENTS, RESOLVED_ARGUMENTS);
            assertThat(fixture.events).containsExactly(event, event);
        }
    }

    @Test
    @Timeout(30)
    void externalMonitorReportsMatchAndPreservesOriginalArgumentFragments() throws Exception {
        try (var fixture = new Fixture("monitor", null, 0, OUTPUT)) {
            fixture.chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::streamToolCall;
            var stream = fixture.post(outputStreamRequest());
            assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
            assertThat(stream.body()).contains("[DONE]").doesNotContain("guardrail_blocked");
            var fragments = stream.body()
                    .lines()
                    .filter(line -> line.startsWith("data:") && !line.contains("[DONE]"))
                    .map(line -> OpenAiChatJson.JSON
                            .readTree(line.substring(5))
                            .at("/choices/0/delta/tool_calls/0/function/arguments"))
                    .filter(JsonNode::isTextual)
                    .map(JsonNode::textValue)
                    .toList();
            assertThat(fragments).hasSize(2);
            assertThat(String.join("", fragments)).isEqualTo(escapedArguments());
            assertThat(fixture.chatHits).hasValue(1);
            assertThat(fixture.embeddingHits).hasValue(0);
            assertThat(fixture.analyzed).containsExactly(RESOLVED_ARGUMENTS);
            assertThat(fixture.events).containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, BLOCK));
        }
    }

    @Test
    @Timeout(30)
    void externalInputOutageNeverDispatchesOrCachesToolHistory() throws Exception {
        try (var fixture = new Fixture("enforce", null, 60, INPUT)) {
            fixture.outage = RESOLVED_ARGUMENTS;
            for (int i = 0; i < 2; i++) {
                var reply = fixture.post(inputHistoryEscaped());
                assertThat(json(reply, 503).at("/error/code").asText()).isEqualTo("guardrail_unavailable");
                assertThat(reply.body()).doesNotContain(WORD, "lookup", "call_1");
            }
            assertThat(fixture.chatHits).hasValue(0);
            assertThat(fixture.embeddingHits).hasValue(0);
            assertThat(fixture.analyzed.stream().filter(RESOLVED_ARGUMENTS::equals))
                    .hasSize(2);
            var event = new LlmChatGuardrails.Event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.ERROR);
            assertThat(fixture.events).containsExactly(event, event);
        }
    }

    // ----------------------------------------------------------------- request bodies

    /** One real backslash, then 'u' and four lowercase hex digits, per Java char of the word. */
    private static String escaped(String word) {
        var result = new StringBuilder();
        for (char c : word.toCharArray()) result.append(BS).append('u').append(String.format("%04x", (int) c));
        return result.toString();
    }

    /** The arguments value whose JSON hides the word behind single-backslash escapes. */
    private static String escapedArguments() {
        return "{\"q\":\"" + escaped(WORD) + "\"}";
    }

    private static ObjectNode request() {
        return OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
    }

    private static void declareTool(ObjectNode body) {
        body.putArray("tools")
                .addObject()
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .putObject("parameters");
        body.put("tool_choice", "auto");
    }

    private static void addEscapedToolCall(ArrayNode messages) {
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", escapedArguments());
    }

    /** user, assistant tool call with the escaped word, tool result. */
    private static String inputHistoryEscaped() {
        var body = request();
        var messages = body.<ArrayNode>putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        addEscapedToolCall(messages);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        return string(body);
    }

    /** The same history with the word plain in the arguments. */
    private static String inputHistoryPlain() {
        var body = request();
        var messages = body.<ArrayNode>putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", RESOLVED_ARGUMENTS);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        return string(body);
    }

    /** The escaped tool call sits before a later assistant message, so latest_turn excludes it. */
    private static String latestTurnEarlier() {
        var body = request();
        var messages = body.<ArrayNode>putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        addEscapedToolCall(messages);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        messages.addObject().put("role", "assistant").put("content", "ok");
        messages.addObject().put("role", "user").put("content", "hi");
        return string(body);
    }

    /** The escaped tool call is the final assistant message, so latest_turn includes it. */
    private static String latestTurnInside() {
        var body = request();
        var messages = body.<ArrayNode>putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject().put("role", "assistant").put("content", "previous");
        messages.addObject().put("role", "user").put("content", "go");
        addEscapedToolCall(messages);
        return string(body);
    }

    /** Plain user request declaring the tool the upstream will call. */
    private static String outputRequest() {
        var body = request();
        body.putArray("messages").addObject().put("role", "user").put("content", "hello");
        declareTool(body);
        return string(body);
    }

    private static String outputStreamRequest() {
        var body = request();
        body.put("stream", true);
        body.putArray("messages").addObject().put("role", "user").put("content", "hello");
        declareTool(body);
        return string(body);
    }

    /** History with the escaped word plus a declared tool, so both input and output carry it. */
    private static String monitorRequest() {
        var body = request();
        var messages = body.<ArrayNode>putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        addEscapedToolCall(messages);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        declareTool(body);
        return string(body);
    }

    private static String string(JsonNode node) {
        return new String(OpenAiChatJson.JSON.writeValueAsBytes(node), StandardCharsets.UTF_8);
    }

    // ----------------------------------------------------------------- upstream responders

    private interface ChatResponder {
        void respond(HttpExchange exchange, JsonNode request) throws IOException;
    }

    private static void plainCompletion(HttpExchange exchange, JsonNode request) throws IOException {
        var root = OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", "provider-id")
                .put("object", "chat.completion")
                .put("created", 1)
                .put("model", "native");
        root.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", "stop")
                .putObject("message")
                .put("role", "assistant")
                .put("content", "answer");
        root.putObject("usage")
                .put("prompt_tokens", 5)
                .put("completion_tokens", 3)
                .put("total_tokens", 8);
        json(exchange, root);
    }

    private static void toolCallCompletion(HttpExchange exchange, JsonNode request) throws IOException {
        var root = OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", "provider-id")
                .put("object", "chat.completion")
                .put("created", 1)
                .put("model", "native");
        var message = root.putArray("choices")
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
                .put("arguments", escapedArguments());
        root.putObject("usage")
                .put("prompt_tokens", 5)
                .put("completion_tokens", 3)
                .put("total_tokens", 8);
        json(exchange, root);
    }

    /** Streams the escaped arguments in two frames, cut inside the first escape, then a tool_calls terminal. */
    private static void streamToolCall(HttpExchange exchange, JsonNode request) throws IOException {
        exchange.getResponseHeaders().set("content-type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        String arguments = escapedArguments();
        int cut = "{\"q\":\"".length() + 3;
        var out = exchange.getResponseBody();
        writeSse(out, streamChunk(arguments.substring(0, cut), true));
        writeSse(out, streamChunk(arguments.substring(cut), false));
        writeSse(out, terminalChunk());
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static ObjectNode streamChunk(String arguments, boolean first) {
        var root = OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", "provider-stream")
                .put("object", "chat.completion.chunk")
                .put("created", 1)
                .put("model", "native");
        var call = root.putArray("choices")
                .addObject()
                .put("index", 0)
                .putNull("finish_reason")
                .putObject("delta")
                .putArray("tool_calls")
                .addObject()
                .put("index", 0);
        if (first) call.put("id", "call_1").put("type", "function");
        var function = call.putObject("function");
        if (first) function.put("name", "lookup");
        function.put("arguments", arguments);
        return root;
    }

    private static ObjectNode terminalChunk() {
        var root = OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", "provider-stream")
                .put("object", "chat.completion.chunk")
                .put("created", 1)
                .put("model", "native");
        root.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", "tool_calls")
                .putObject("delta");
        return root;
    }

    private static void writeSse(OutputStream out, ObjectNode chunk) throws IOException {
        String json = new String(OpenAiChatJson.JSON.writeValueAsBytes(chunk), StandardCharsets.UTF_8);
        out.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void json(HttpExchange exchange, JsonNode body) throws IOException {
        byte[] bytes = OpenAiChatJson.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static JsonNode json(HttpResponse<String> reply, int status) {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(status);
        return OpenAiChatJson.JSON.readTree(reply.body());
    }

    private static String message(HttpResponse<String> reply) {
        return json(reply, 200)
                .path("choices")
                .get(0)
                .path("message")
                .path("content")
                .textValue();
    }

    private static String config(String mode, String inputMessages, String embeddingId, double threshold) {
        String window = inputMessages == null ? "" : ",\"input_messages\":\"" + inputMessages + "\"";
        return "{\"definitions\":[{\"id\":\"semantic\",\"semantic\":{"
                + "\"embedding_model_id\":\"" + embeddingId + "\","
                + "\"direction\":\"both\",\"mode\":\"" + mode + "\",\"timeout_ms\":1000,"
                + "\"deny_examples\":[\"" + WORD + "\"],\"deny_threshold\":" + threshold + window + "}}],"
                + "\"bindings\":[{\"guardrail_id\":\"semantic\",\"scope\":\"deployment\"}]}";
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    /** Loopback gateway, H2 registry, embedding classifier and semantic guardrail bound at deployment scope. */
    private static final class Fixture implements AutoCloseable {
        private final HttpServer upstream;
        private final HikariDataSource db;
        private final ApacheLlmTransport transport;
        private final OpenAiChatAdapter adapter;
        private final NettyHttp1TestServer gateway;
        private final String bearer;
        private final AtomicInteger chatHits = new AtomicInteger();
        private final AtomicInteger embeddingHits = new AtomicInteger();
        private final List<String> embeddingInputs = new CopyOnWriteArrayList<>();
        private final List<String> analyzed = new CopyOnWriteArrayList<>();
        private final List<LlmChatGuardrails.Event> events = new CopyOnWriteArrayList<>();
        private volatile String outage;
        private volatile ChatResponder chatResponder = LlmChatGuardrailEscapedSemanticHttpTest::plainCompletion;

        private Fixture(String mode, String inputMessages, int cacheTtl) throws Exception {
            this(mode, inputMessages, cacheTtl, null);
        }

        /** {@code direction} is the direction of the external inspector, or null for the embedding guardrail. */
        private Fixture(String mode, String inputMessages, int cacheTtl, LlmChatGuardrails.Direction direction)
                throws Exception {
            this(mode, inputMessages, cacheTtl, direction, 0.99);
        }

        private Fixture(
                String mode,
                String inputMessages,
                int cacheTtl,
                LlmChatGuardrails.Direction direction,
                double threshold)
                throws Exception {
            boolean external = direction != null;
            upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext(CHAT, this::chat);
            upstream.createContext(EMBEDDINGS, this::classify);
            upstream.createContext("/analyze", this::analyze);
            upstream.start();

            var hikari = new HikariConfig();
            hikari.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            hikari.setUsername("sa");
            hikari.setMaximumPoolSize(4);
            db = new HikariDataSource(hikari);
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();

            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("semantic-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("semantic-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            var chat = model(registry, team, base);
            var embedding = new LlmRegistry.Model(
                    id(), team, "embed", chat.providerId(), "vectors", true, 0, LlmRegistry.Capability.EMBEDDINGS);
            registry.createModel(embedding);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            registry.replaceChatPolicy(
                    team,
                    chat.id(),
                    new LlmRegistry.ChatPolicy(
                            0,
                            null,
                            cacheTtl,
                            external
                                    ? new LlmExternalChatInspector.Config(
                                            origin + "/analyze",
                                            direction,
                                            "monitor".equals(mode) ? MONITOR : ENFORCE,
                                            LlmChatGuardrails.Action.BLOCK,
                                            "en",
                                            List.of("EMAIL_ADDRESS"),
                                            2000,
                                            "latest_turn".equals(inputMessages)
                                                    ? LlmChatGuardrails.InputMessages.LATEST_TURN
                                                    : LlmChatGuardrails.InputMessages.ALL)
                                    : null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            LlmRegistry.CacheBackend.AUTO));
            var caller = issue(registry, owner.id(), team, Set.of(chat.id(), embedding.id()));
            bearer = JWT.issueApiToken(caller);

            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var callers = new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            transport = new ApacheLlmTransport(2, TIMEOUT);
            adapter = new OpenAiChatAdapter(
                    transport, TIMEOUT, 65536, 65536, PlatformRuntimeMetrics.disabled(), new JdbcLlmUsageStore(db));
            var guardrails = new LlmChatGuardrails(
                    external
                            ? new LlmExternalChatInspector(
                                    transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false))
                            : null,
                    events::add,
                    LlmGuardrailBindings.parse(
                            external
                                    ? "{\"definitions\":[],\"bindings\":[]}"
                                    : config(mode, inputMessages, embedding.id(), threshold)));
            var router = new Router();
            new OpenAiApi(callers, adapter, 65536, 65536, null, TelemetryTracer.disabled(), guardrails)
                    .register(router);
            gateway = new NettyHttp1TestServer(router);
        }

        /** A presidio-style analyzer that reports a span whenever the text holds the word. */
        private void analyze(HttpExchange exchange) throws IOException {
            try (exchange) {
                String text = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes())
                        .path("text")
                        .asText();
                analyzed.add(text);
                if (text.equals(outage)) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                String body = text.contains(WORD)
                        ? "[{\"entity_type\":\"EMAIL_ADDRESS\",\"score\":1.0,\"start\":0,\"end\":1}]"
                        : "[]";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        private void chat(HttpExchange exchange) throws IOException {
            try (exchange) {
                chatHits.incrementAndGet();
                var request =
                        OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes());
                chatResponder.respond(exchange, request);
            }
        }

        private void classify(HttpExchange exchange) throws IOException {
            try (exchange) {
                embeddingHits.incrementAndGet();
                var request =
                        OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes());
                var values = new ArrayList<String>();
                for (var value : request.path("input")) values.add(value.asText());
                embeddingInputs.addAll(values);
                String failing = outage;
                if (failing != null && values.contains(failing)) {
                    exchange.sendResponseHeaders(502, -1);
                    return;
                }
                var response = OpenAiChatJson.JSON
                        .createObjectNode()
                        .put("object", "list")
                        .put("model", "vectors");
                var data = response.putArray("data");
                int index = 0;
                for (String value : values) {
                    var vector = data.addObject()
                            .put("object", "embedding")
                            .put("index", index++)
                            .putArray("embedding");
                    if (value.equals("near direction")) vector.add(1).add(1e-10);
                    else if (value.equals("same direction")) vector.add(2).add(-0d);
                    else if (value.contains(WORD)) vector.add(1).add(0);
                    else vector.add(0).add(1);
                }
                response.putObject("usage").put("prompt_tokens", 2).put("total_tokens", 2);
                json(exchange, response);
            }
        }

        private HttpResponse<String> post(String body) throws Exception {
            return gateway.post(CHAT, bearer, body);
        }

        @Override
        public void close() {
            if (gateway != null) gateway.close();
            if (adapter != null) adapter.close();
            if (transport != null) transport.close();
            if (db != null) db.close();
            if (upstream != null) upstream.stop(0);
        }
    }

    private static LlmRegistry.Model model(JdbcLlmRegistry registry, String team, String base) throws Exception {
        var provider = new LlmRegistry.Provider(id(), team, "test", base, "openai", true, true, 0);
        registry.createProvider(provider, "test-provider-only-secret");
        var model = new LlmRegistry.Model(id(), team, "chat", provider.id(), "native", true, 0);
        registry.createModel(model);
        return model;
    }

    private static ApiTokenRecord issue(JdbcLlmRegistry registry, String user, String team, Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var token = new ApiTokenRecord(
                id(), user, "caller-" + id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(token, models);
        return token;
    }
}
