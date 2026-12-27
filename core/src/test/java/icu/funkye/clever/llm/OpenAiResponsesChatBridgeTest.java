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
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiResponsesChatBridgeTest {
    @Test
    void sendsBothToolResultsBeforeTheMidConversationInstructionOnAnthropicWire() throws Exception {
        var observed = new AtomicReference<JsonNode>();
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/messages", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                observed.set(
                        OpenAiChatJson.requestObject(exchange.getRequestBody().readAllBytes()));
                byte[] reply = bytes(
                        """
                        {"type":"message","id":"msg_1","model":"private","role":"assistant","stop_reason":"end_turn",
                         "content":[{"type":"text","text":"done"}],"usage":{"input_tokens":2,"output_tokens":1}}
                        """);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        upstream.start();
        var deadline = Duration.ofSeconds(5);
        try (var http = new ApacheLlmTransport(1, deadline);
                var adapter = new OpenAiChatAdapter(http, deadline, 64 * 1024, 64 * 1024)) {
            var alias = new LlmRegistry.Model("test-id", "team", "bridge", "provider", "claude-opus-4-8", true, 0);
            URI base = URI.create("http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
            String body =
                    """
                    {"model":"bridge","instructions":"Initial instruction","input":[
                      {"role":"user","content":"Look up both"},
                      {"type":"function_call","call_id":"call_a","name":"lookup","arguments":"{}"},
                      {"type":"function_call","call_id":"call_b","name":"lookup","arguments":"{}"},
                      {"type":"function_call_output","call_id":"call_b","output":"second"},
                      {"role":"developer","content":[{"type":"input_text","text":"Use both results."}]},
                      {"type":"function_call_output","call_id":"call_a","output":"first"},
                      {"role":"user","content":"Summarize."}]}
                    """;
            var request = OpenAiResponses.request(bytes(body));
            var projected = OpenAiResponsesChatBridge.request(request).path("messages");
            assertThat(projected.path(3).path("tool_call_id").asText()).isEqualTo("call_b");
            assertThat(projected.path(4).path("tool_call_id").asText()).isEqualTo("call_a");
            assertThat(projected.path(5).path("role").asText()).isEqualTo("developer");
            var response = adapter.respondFromChat(
                    request,
                    alias,
                    base,
                    "fixture-key",
                    RequestAbortSignal.NONE,
                    null,
                    "fixture-caller",
                    System.nanoTime() + deadline.toNanos(),
                    true);
            assertThat(response.status()).isEqualTo(200);
            var wire = observed.get();
            assertThat(wire.path("system").size()).isEqualTo(1);
            assertThat(wire.at("/system/0/text").asText()).isEqualTo("Initial instruction");
            assertThat(wire.path("messages").size()).isEqualTo(3);
            assertThat(wire.at("/messages/2/content/0/tool_use_id").asText()).isEqualTo("call_b");
            assertThat(wire.at("/messages/2/content/1/tool_use_id").asText()).isEqualTo("call_a");
            assertThat(wire.at("/messages/2/content/2/text").asText()).contains("application instruction");
            assertThat(wire.at("/messages/2/content/3/text").asText()).isEqualTo("Use both results.");
            assertThat(wire.at("/messages/2/content/4/text").asText()).isEqualTo("Summarize.");

            var official = URI.create("https://api.anthropic.com/v1/messages");
            var terminal = OpenAiChatJson.requestObject(bytes(body));
            var items = (ArrayNode) terminal.path("input");
            items.remove(items.size() - 1);
            var terminalChat = OpenAiResponsesChatBridge.request(
                    OpenAiResponses.request(OpenAiChatJson.JSON.writeValueAsBytes(terminal)));
            var nativeWire = AnthropicChat.request(terminalChat, alias.providerModel(), official);
            assertThat(nativeWire.path("messages").size()).isEqualTo(4);
            assertThat(nativeWire.at("/messages/2/content").size()).isEqualTo(2);
            assertThat(nativeWire.at("/messages/2/content/0/tool_use_id").asText())
                    .isEqualTo("call_b");
            assertThat(nativeWire.at("/messages/2/content/1/tool_use_id").asText())
                    .isEqualTo("call_a");
            assertThat(nativeWire.at("/messages/3/role").asText()).isEqualTo("system");
            assertThat(nativeWire.at("/messages/3/content/0/text").asText()).isEqualTo("Use both results.");

            var invalid = OpenAiResponses.request(bytes(body.replace("\"role\":\"developer\"", "\"role\":\"user\"")));
            assertThatThrownBy(() -> adapter.respondFromChat(
                            invalid,
                            alias,
                            base,
                            "fixture-key",
                            RequestAbortSignal.NONE,
                            null,
                            "fixture-caller",
                            System.nanoTime() + deadline.toNanos(),
                            true))
                    .isInstanceOf(OpenAiApi.Failure.class)
                    .hasMessageContaining("matching");
            assertThat(calls).hasValue(1);
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void groupsParallelToolCallsAndPreservesIdsForReplay() {
        var input = OpenAiResponses.request(
                bytes(
                        """
                {"model":"bridge","instructions":"Use the lookup","max_output_tokens":60,"input":[
                  {"role":"user","content":[{"type":"input_text","text":"你好"}]},
                  {"type":"function_call","call_id":"call_one","name":"lookup","arguments":"{}"},
                  {"type":"function_call","call_id":"call_two","name":"lookup","arguments":"{}"},
                  {"type":"function_call_output","call_id":"call_two","output":"second"},
                  {"type":"function_call_output","call_id":"call_one","output":"first"}
                ]}
                """));
        var chat = OpenAiResponsesChatBridge.request(input);
        var messages = chat.path("messages");
        assertThat(messages.path(0).path("role").asText()).isEqualTo("developer");
        assertThat(messages.path(1).path("content").path(0).path("text").asText())
                .isEqualTo("你好");
        assertThat(messages.path(2).path("tool_calls").path(1).path("id").asText())
                .isEqualTo("call_two");
        assertThat(messages.path(3).path("tool_call_id").asText()).isEqualTo("call_two");
        assertThat(messages.path(4).path("tool_call_id").asText()).isEqualTo("call_one");
        assertThat(chat.path("max_completion_tokens").asInt()).isEqualTo(60);
        assertThat(chat.has("store")).isFalse();
    }

    @Test
    void rejectsNonChatOrderingBeforeSendingAnyRequest() {
        var input = OpenAiResponses.request(
                bytes(
                        """
                {"model":"bridge","input":[
                  {"type":"function_call","call_id":"call_a","name":"lookup","arguments":"{}"},
                  {"role":"user","content":"new turn"},
                  {"type":"function_call_output","call_id":"call_a","output":"first"}
                ]}
                """));
        assertThatThrownBy(() -> OpenAiResponsesChatBridge.request(input))
                .isInstanceOf(OpenAiApi.Failure.class)
                .hasMessageContaining("matching")
                .hasMessageContaining("before the next turn");
    }

    @Test
    void emitsLiveDeltasAndWaitsForDoneBeforePublishingIncompleteTerminalUsage() {
        var input = OpenAiResponses.request(bytes("{\"model\":\"bridge\",\"input\":\"hello\",\"stream\":true}"));
        var events = new OpenAiResponseEvents("bridge", input, null);
        var bridge = new OpenAiResponsesChatEvents("bridge", OpenAiTools.Selection.NONE, events, null, 4096, false);
        var frames = new ArrayList<JsonNode>();
        String chunk =
                """
                {"object":"chat.completion.chunk","id":"private","created":1,"model":"vendor",
                 "choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":"length"}],
                 "usage":{"prompt_tokens":4,"completion_tokens":1,"total_tokens":5}}
                """;
        frames.add(event(bridge.project(bytes(chunk))));
        for (byte[] frame; (frame = bridge.pending()) != null; ) frames.add(event(frame));
        assertThat(frames.stream().map(frame -> frame.path("type").asText()))
                .containsExactly(
                        "response.created",
                        "response.output_item.added",
                        "response.content_part.added",
                        "response.output_text.delta");
        assertThat(events.terminal()).isNull();
        assertThat(frames.getLast().path("delta").asText()).isEqualTo("你好");

        frames.add(event(bridge.project(bytes("[DONE]"))));
        for (byte[] frame; (frame = bridge.pending()) != null; ) frames.add(event(frame));
        var result = frames.getLast().path("response");
        assertThat(frames.getLast().path("type").asText()).isEqualTo("response.incomplete");
        assertThat(result.path("model").asText()).isEqualTo("bridge");
        assertThat(result.path("incomplete_details").path("reason").asText()).isEqualTo("max_output_tokens");
        assertThat(result.path("output")
                        .path(0)
                        .path("content")
                        .path(0)
                        .path("text")
                        .asText())
                .isEqualTo("你好");
        assertThat(events.counts.total()).isEqualTo(5);
    }

    @Test
    void projectsProviderReasoningInBufferedAndStreamingResponses() {
        var request = OpenAiResponses.request(
                bytes("""
                {"model":"bridge","input":"Question"}
                """));
        var completion = OpenAiChatJson.object(
                bytes(
                        """
                {"object":"chat.completion","id":"private","model":"vendor","created":1,
                 "choices":[{"index":0,"message":{"role":"assistant","content":"Answer",
                    "reasoning_content":"First, then second."},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":5,"completion_tokens":4,"total_tokens":9,
                          "completion_tokens_details":{"reasoning_tokens":3}}}
                """));
        var validated = OpenAiChatJson.response(completion, "bridge", OpenAiTools.Selection.NONE);
        var buffered =
                OpenAiResponsesChatBridge.response(validated, "bridge", request).body();
        assertThat(buffered.at("/output/0/type").textValue()).isEqualTo("reasoning");
        assertThat(buffered.at("/output/0/content/0/text").textValue()).isEqualTo("First, then second.");
        assertThat(buffered.at("/output/1/content/0/text").textValue()).isEqualTo("Answer");

        var events = new OpenAiResponseEvents("bridge", request, null);
        var bridge = new OpenAiResponsesChatEvents("bridge", OpenAiTools.Selection.NONE, events, null, 4096, false);
        var frames = new ArrayList<JsonNode>();
        String template =
                """
                {"object":"chat.completion.chunk","id":"private","created":1,"model":"vendor",
                 "choices":[{"index":0,"delta":%s,"finish_reason":%s}]%s}
                """;
        var packets = List.of(
                template.formatted("{\"reasoning_content\":\"First, \"}", "null", ""),
                template.formatted(
                        "{\"reasoning_content\":\"then second.\",\"content\":\"Answer\"}",
                        "\"stop\"",
                        ",\"usage\":" + completion.path("usage")),
                "[DONE]");
        for (String packet : packets) {
            for (byte[] frame = bridge.project(bytes(packet)); frame != null; frame = bridge.pending())
                frames.add(event(frame));
        }
        assertThat(frames.stream()
                        .filter(frame -> "response.reasoning_text.delta"
                                .equals(frame.path("type").textValue()))
                        .map(frame -> frame.path("delta").textValue()))
                .containsExactly("First, ", "then second.");
        var streamed = frames.getLast().path("response");
        assertThat(streamed.at("/output/0/content")).isEqualTo(buffered.at("/output/0/content"));
        assertThat(streamed.at("/output/1/content")).isEqualTo(buffered.at("/output/1/content"));
        assertThat(streamed.path("usage").toString())
                .isEqualTo(buffered.path("usage").toString());
        assertThat(events.counts.total()).isEqualTo(9);
    }

    @Test
    void translatesLiteDeclarationsAndReplayOverRealJsonAndSse() throws Exception {
        String body =
                """
                {"model":"bridge","store":false,
                 "tools":[{"type":"function","name":"lookup","description":"old"}],
                 "input":[
                  {"type":"additional_tools","id":"at_1","role":"developer","tools":[
                    {"type":"function","name":"lookup","description":"new"},
                    {"type":"tool_search","execution":"client"},
                    {"type":"namespace","name":"mcp__docs","description":"Docs service","tools":[
                       {"type":"function","name":"read","defer_loading":true},
                       {"type":"function","name":"unloaded","defer_loading":true},
                       {"type":"custom","name":"edit","format":{"type":"grammar","syntax":"lark","definition":"start: WORD"}}
                    ]}
                  ]},
                  {"role":"user","content":"Find and edit the documentation."},
                  {"type":"tool_search_call","call_id":"call_search","execution":"client","arguments":{"query":"docs"}},
                  {"type":"tool_search_output","call_id":"call_search","execution":"client","tools":[
                    {"type":"namespace","name":"mcp__docs","tools":[{"type":"function","name":"read","defer_loading":true}]}
                  ]},
                  {"type":"custom_tool_call","call_id":"call_edit","namespace":"mcp__docs","name":"edit","input":"old input"},
                  {"type":"custom_tool_call_output","call_id":"call_edit","output":{"ok":true}}
                ]}
                """;
        withBridge(fixture -> {
            var gateway = fixture.gateway();
            var count = fixture.count();
            var observed = fixture.observed();
            var bearer = fixture.bearer();
            var fixtureFailure = fixture.failure();
            var unsupported = gateway.post("/v1/responses", bearer, body.replace("bridge", "native"));
            assertThat(unsupported.statusCode()).isEqualTo(400);
            assertThat(count).hasValue(0);
            var reply = gateway.post("/v1/responses", bearer, body);
            assertThat(fixtureFailure.get()).isNull();
            assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
            var output = OpenAiChatJson.object(bytes(reply.body()));
            assertLiteOutput(output);
            assertThat(output.at("/usage/total_tokens").intValue()).isEqualTo(5);
            assertThat(output.at("/tools/0/description").textValue()).isEqualTo("old");
            var sent = observed.get();
            var tools = sent.path("tools");
            assertThat(tools.size()).isEqualTo(4);
            assertThat(tools.at("/0/function/name").textValue()).isEqualTo("lookup");
            assertThat(tools.at("/0/function/description").textValue()).isEqualTo("new");
            assertThat(tools.at("/1/function/name").textValue()).isEqualTo("tool_search");
            assertThat(tools.at("/2/function/description").textValue()).contains("start: WORD");
            assertThat(tools.at("/3/function/name").textValue()).isEqualTo("mcp__docs__read");
            assertThat(tools.toString()).doesNotContain("defer_loading", "unloaded");
            assertThat(sent.at("/messages/1/tool_calls/0/function/arguments").textValue())
                    .isEqualTo("{\"query\":\"docs\"}");
            assertThat(sent.at("/messages/2/tool_call_id").textValue()).isEqualTo("call_search");
            assertThat(sent.at("/messages/2/content").textValue()).contains("mcp__docs__read");
            assertThat(sent.at("/messages/3/tool_calls/0/function/arguments").textValue())
                    .isEqualTo("{\"content\":\"old input\"}");
            assertThat(sent.at("/messages/4/content").textValue()).isEqualTo("{\"ok\":true}");

            var stream = gateway.post(
                    "/v1/responses", bearer, body.replace("\"store\":false", "\"store\":false,\"stream\":true"));
            assertThat(fixtureFailure.get()).isNull();
            assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
            var frames = stream.body()
                    .lines()
                    .filter(line -> line.startsWith("data: "))
                    .map(line -> (JsonNode) OpenAiChatJson.object(bytes(line.substring(6))))
                    .toList();
            assertThat(frames.stream().map(f -> f.path("type").textValue()))
                    .containsExactly(
                            "response.created",
                            "response.output_item.added",
                            "response.output_item.added",
                            "response.output_item.added",
                            "response.function_call_arguments.delta",
                            "response.custom_tool_call_input.delta",
                            "response.custom_tool_call_input.done",
                            "response.output_item.done",
                            "response.output_item.done",
                            "response.function_call_arguments.done",
                            "response.output_item.done",
                            "response.completed");
            assertThat(frames.stream().map(f -> f.path("sequence_number").intValue()))
                    .containsExactlyElementsOf(
                            IntStream.range(0, frames.size()).boxed().toList());
            assertThat(frames.get(5).path("delta").textValue()).isEqualTo("patch text");
            assertLiteOutput(frames.getLast().path("response"));
            assertThat(count).hasValue(2);
        });
    }

    @FunctionalInterface
    private interface BridgeTest {
        void run(Bridge bridge) throws Exception;
    }

    private record Bridge(
            NettyHttp1TestServer gateway,
            String bearer,
            String team,
            LlmUsageStore usage,
            AtomicReference<String> completion,
            AtomicReference<String> nativeReply,
            AtomicReference<JsonNode> observed,
            AtomicInteger count,
            AtomicReference<RuntimeException> failure) {
        String post(String body, int status) throws Exception {
            var result = gateway.post("/v1/responses", bearer, body);
            assertThat(failure.get()).isNull();
            assertThat(result.statusCode()).as(result.body()).isEqualTo(status);
            var receipt = result.headers().firstValue("x-clever-request-id").orElseThrow();
            if (status == 400 || status == 422) {
                assertThat(usage.diagnostics(team, receipt)).isEmpty();
            } else {
                var attempt = StreamUsageAssertions.settled(usage, team, receipt);
                assertThat(attempt.outcome()).isEqualTo(status == 200 ? "SUCCESS" : "UPSTREAM_ERROR");
                if (status == 200) {
                    assertThat(attempt.usageState()).isEqualTo("provider_reported");
                    assertThat(attempt.totalTokens()).isEqualTo(5L);
                }
            }
            return result.body();
        }
    }

    private static String weatherCompletion() {
        return """
                {"object":"chat.completion","id":"private","created":1,"model":"vendor",
                 "choices":[{"index":0,"message":{"role":"assistant","tool_calls":[
                   {"id":"call_weather","type":"function","function":{"name":"get_weather","arguments":"{}"}}
                 ]},"finish_reason":"tool_calls"}],
                 "usage":{"prompt_tokens":4,"completion_tokens":1,"total_tokens":5}}
                """;
    }

    @Test
    void acceptsStatelessReplayAndRejectsUnauthorizedSelectionsBeforeOrAfterDispatch() throws Exception {
        String request = OpenAiResponsesToolChoiceTest.request(
                OpenAiResponsesToolChoiceTest.CATALOG,
                OpenAiResponsesToolChoiceTest.CHOICE,
                OpenAiResponsesToolChoiceTest.REPLAY.formatted(OpenAiResponsesToolChoiceTest.RESULT));
        withBridge(bridge -> {
            bridge.completion().set(weatherCompletion());
            for (String invalid : List.of(
                    request.replace("\"bridge\"", "\"native\""),
                    request.replace("\"bridge\"", "\"state\""),
                    request.replace("\"bridge\"", "\"state\"").replace("\"store\":false", "\"store\":true"),
                    request.replace("\"required\"", "\"none\""),
                    request.replace("\"store\":false", "\"store\":true"),
                    request.replace("\"store\":false", "\"previous_response_id\":\"resp_1\""),
                    request.replace("\"allowed_tools\"", "\"allowed_tools\",\"unknown\":true"),
                    request.replace("\"get_weather\"", "\"unknown tool\""),
                    request.replace("\"call_find\",\"output\"", "\"missing\",\"output\""))) {
                bridge.post(invalid, 400);
            }
            var blocked = request.replace("\"bridge\"", "\"automatic\"")
                    .replace("\"city\":\"北京\"", "\"city\":\"historical-\\u0062lock\"");
            assertThat(bridge.post(blocked, 422)).contains("guardrail_blocked").doesNotContain("historical-block");
            assertThat(bridge.count()).hasValue(0);

            var body = OpenAiChatJson.object(bytes(bridge.post(request, 200)));
            assertThat(body.at("/output/0/name").textValue()).isEqualTo("get_weather");
            assertThat(body.at("/usage/total_tokens").intValue()).isEqualTo(5);
            var sent = bridge.observed().get();
            assertThat(sent.path("tools").size()).isOne();
            assertThat(sent.at("/tools/0/function/name").textValue()).isEqualTo("get_weather");
            assertThat(sent.path("tool_choice").textValue()).isEqualTo("required");
            assertThat(sent.at("/messages/2/tool_call_id").textValue()).isEqualTo("call_find");
            assertThat(sent.at("/messages/2/content").textValue()).contains("北京", "1.234567890123456789");
            assertThat(sent.toString()).doesNotContain("apply_patch", "allowed_tools");
            var original = OpenAiChatJson.object(bytes(request));
            assertThat(body.get("tools")).isEqualTo(original.get("tools"));
            assertThat(body.get("tool_choice")).isEqualTo(original.get("tool_choice"));

            var stream = bridge.post(
                    request.replace("\"bridge\"", "\"automatic\"").replace("\"store\":", "\"stream\":true,\"store\":"),
                    200);
            var events = stream.lines()
                    .filter(line -> line.startsWith("data: {"))
                    .map(line -> OpenAiChatJson.object(bytes(line.substring(6))))
                    .toList();
            var terminal = events.getLast();
            assertThat(terminal.path("type").textValue()).isEqualTo("response.completed");
            assertThat(terminal.at("/response/model").textValue()).isEqualTo("automatic");
            assertThat(terminal.at("/response/output/0/name").textValue()).isEqualTo("get_weather");
            assertThat(terminal.at("/response/tool_choice")).isEqualTo(original.get("tool_choice"));
            assertThat(terminal.at("/response/tools")).isEqualTo(original.get("tools"));
            assertThat(terminal.at("/response/usage/total_tokens").intValue()).isEqualTo(5);
            assertThat(bridge.count()).hasValue(2);

            bridge.completion().set(weatherCompletion().replace("get_weather", "docs__read"));
            assertThat(bridge.post(request, 502)).doesNotContain("docs__read", "private");
            var malformed = OpenAiChatJson.object(bytes(weatherCompletion()));
            var calls = (ArrayNode) malformed.at("/choices/0/message/tool_calls");
            var id = ((tools.jackson.databind.node.ObjectNode) calls.get(0)).remove("id");
            bridge.completion().set(malformed.toString());
            assertThat(bridge.post(request, 502)).doesNotContain("private");
            ((tools.jackson.databind.node.ObjectNode) calls.get(0)).set("id", id);
            calls.add(calls.get(0).deepCopy());
            bridge.completion().set(malformed.toString());
            assertThat(bridge.post(
                            request.replace("\"parallel_tool_calls\":false", "\"parallel_tool_calls\":true"), 502))
                    .doesNotContain("call_weather", "private");
            assertThat(bridge.count()).hasValue(5);
        });
    }

    @Test
    void limitsACustomSelectionToTheDeclaredNamespaceAndRestoresTheOriginalItem() throws Exception {
        String choice =
                """
                {"type":"allowed_tools","mode":"required",
                 "tools":[{"type":"custom","namespace":"docs","name":"edit"}]}
                """;
        var request =
                OpenAiResponsesToolChoiceTest.request(OpenAiResponsesToolChoiceTest.CATALOG, choice, "\"edit a line\"");
        withBridge(bridge -> {
            var reply = OpenAiChatJson.object(bytes(weatherCompletion()));
            var function =
                    (tools.jackson.databind.node.ObjectNode) reply.at("/choices/0/message/tool_calls/0/function");
            function.put("name", "docs__edit").put("arguments", "{\"content\":\"patch\"}");
            bridge.completion().set(reply.toString());
            var body = OpenAiChatJson.object(bytes(bridge.post(request, 200)));
            assertThat(body.at("/output/0/type").textValue()).isEqualTo("custom_tool_call");
            assertThat(body.at("/output/0/name").textValue()).isEqualTo("edit");
            assertThat(body.at("/output/0/namespace").textValue()).isEqualTo("docs");
            assertThat(body.at("/output/0/input").textValue()).isEqualTo("patch");
            var sent = bridge.observed().get();
            assertThat(sent.path("tools").size()).isOne();
            assertThat(sent.at("/tools/0/function/name").textValue()).isEqualTo("docs__edit");
            assertThat(sent.at("/tools/0/function/parameters/properties/content/type")
                            .textValue())
                    .isEqualTo("string");
            assertThat(bridge.count()).hasValue(1);
        });
    }

    private record NativeReply(String alias, String wire, boolean stream, boolean valid) {}

    @Test
    void nativeResponsesRejectConflictingErrorsBeforePublishingUsage() throws Exception {
        var ongoing = OpenAiChatJson.object(
                bytes(
                        """
                {"id":"resp_1","object":"response","created_at":10,
                 "model":"provider-private","status":"in_progress","output":[]}
                """));
        var done = ongoing.deepCopy().put("status", "completed");
        done.putObject("usage").put("input_tokens", 6).put("output_tokens", 4).put("total_tokens", 10);
        var clean = done.deepCopy().putNull("error");
        var mixed = done.deepCopy();
        mixed.putObject("error").put("code", "server_error").put("message", "private-error-detail");
        var stream =
                """
                event: response.created
                data: {"type":"response.created","sequence_number":0,"response":%s}

                event: response.completed
                data: {"type":"response.completed","sequence_number":1,"response":%s,"error":%s}

                """;
        var replies = List.of(
                new NativeReply("p03-omitted", done.toString(), false, true),
                new NativeReply("p03-null", clean.toString(), false, true),
                new NativeReply("p03-mixed", mixed.toString(), false, false),
                new NativeReply("p03-false", done.deepCopy().put("error", false).toString(), false, false),
                new NativeReply(
                        "p03-failed", mixed.deepCopy().put("status", "failed").toString(), false, false),
                new NativeReply("p03-stream-control", stream.formatted(ongoing, clean, "null"), true, true),
                new NativeReply("p03-stream-inner", stream.formatted(ongoing, mixed, "null"), true, false),
                new NativeReply("p03-stream-outer", stream.formatted(ongoing, clean, mixed.get("error")), true, false));
        withBridge(replies, bridge -> {
            for (var reply : replies) verifyNativeReply(bridge, reply);
        });
    }

    private static void verifyNativeReply(Bridge bridge, NativeReply reply) throws Exception {
        int before = bridge.count.get();
        boolean stream = reply.stream;
        boolean valid = reply.valid;
        bridge.nativeReply.set(reply.wire);
        var result = bridge.gateway.post(
                "/v1/responses",
                bridge.bearer,
                """
                {"model":"%s","input":"hello","stream":%s}
                """
                        .formatted(reply.alias, stream));
        assertThat(bridge.failure.get()).isNull();
        assertThat(bridge.count.get()).isEqualTo(before + 1);
        assertThat(bridge.nativeReply.get()).isNull();
        assertThat(bridge.observed.get().path("model").textValue()).isEqualTo("provider-private");
        assertThat(bridge.observed.get().path("input").textValue()).isEqualTo("hello");
        assertThat(bridge.observed.get().path("stream").asBoolean(false)).isEqualTo(stream);
        assertThat(result.statusCode()).as(result.body()).isEqualTo(valid || stream ? 200 : 502);
        assertThat(result.headers().firstValue("content-type").orElseThrow())
                .startsWith(stream ? "text/event-stream" : "application/json");
        assertThat(result.body()).doesNotContain("private-error-detail", "provider-private", "vendor-model");
        var receipt = result.headers().firstValue("x-clever-request-id").orElseThrow();
        var attempt = StreamUsageAssertions.settled(bridge.usage, bridge.team, receipt);
        assertThat(attempt.alias()).isEqualTo(reply.alias);
        assertThat(attempt.providerModel()).isEqualTo("provider-private");
        assertThat(attempt.streaming()).isEqualTo(stream);
        JsonNode terminal;
        if (stream) {
            var events = result.body()
                    .lines()
                    .filter(line -> line.startsWith("data: "))
                    .map(line -> OpenAiChatJson.object(bytes(line.substring(6))))
                    .toList();
            assertThat(result.body().lines().filter(line -> line.startsWith("event: ")))
                    .containsExactly("event: response.created", valid ? "event: response.completed" : "event: error");
            assertThat(events)
                    .extracting(e -> e.path("type").textValue())
                    .containsExactly("response.created", valid ? "response.completed" : "error");
            assertThat(events)
                    .extracting(e -> e.path("sequence_number").asInt(-1))
                    .containsExactly(0, 1);
            assertThat(events.getFirst().at("/response/status").textValue()).isEqualTo("in_progress");
            assertThat(events.getFirst().at("/response/model").textValue()).isEqualTo(reply.alias);
            terminal = valid ? events.getLast().path("response") : events.getLast();
        } else {
            var json = OpenAiChatJson.object(bytes(result.body()));
            terminal = valid ? json : json.path("error");
        }
        if (valid) {
            assertThat(terminal.path("model").textValue()).isEqualTo(reply.alias);
            assertThat(terminal.path("status").textValue()).isEqualTo("completed");
            assertThat(terminal.path("error").isNull()).isTrue();
            assertThat(terminal.at("/usage/input_tokens").intValue()).isEqualTo(6);
            assertThat(terminal.at("/usage/output_tokens").intValue()).isEqualTo(4);
            assertThat(terminal.at("/usage/total_tokens").intValue()).isEqualTo(10);
            assertThat(attempt.outcome()).isEqualTo("SUCCESS");
            assertThat(attempt.usageState()).isEqualTo("provider_reported");
            assertThat(attempt.inputTokens()).isEqualTo(6L);
            assertThat(attempt.outputTokens()).isEqualTo(4L);
            assertThat(attempt.totalTokens()).isEqualTo(10L);
        } else {
            assertThat(terminal.path("code").textValue()).isEqualTo("upstream_error");
            assertThat(result.body())
                    .doesNotContain("response.completed", "input_tokens", "output_tokens", "total_tokens");
            assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(attempt.inputTokens()).isNull();
            assertThat(attempt.outputTokens()).isNull();
            assertThat(attempt.totalTokens()).isNull();
        }
    }

    private static void withBridge(BridgeTest test) throws Exception {
        withBridge(List.of(), test);
    }

    private static void withBridge(List<NativeReply> extra, BridgeTest test) throws Exception {
        var completion = new AtomicReference<>(liteCompletion());
        var nativeReply = new AtomicReference<String>();
        var observed = new AtomicReference<JsonNode>();
        var count = new AtomicInteger();
        var fixtureFailure = new AtomicReference<RuntimeException>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                count.incrementAndGet();
                var sent =
                        OpenAiChatJson.requestObject(exchange.getRequestBody().readAllBytes());
                observed.set(sent);
                boolean stream = sent.path("stream").asBoolean(false);
                String reply = completion.get();
                byte[] wire = bytes(stream ? liteStream(reply) : reply);
                exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, wire.length);
                exchange.getResponseBody().write(wire);
            } catch (RuntimeException failure) {
                fixtureFailure.set(failure);
            }
        });
        upstream.createContext("/v1/responses", exchange -> {
            try (exchange) {
                count.incrementAndGet();
                String reply = nativeReply.getAndSet(null);
                if (reply == null
                        || !"POST".equals(exchange.getRequestMethod())
                        || !"/v1/responses".equals(exchange.getRequestURI().toString())) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                var sent =
                        OpenAiChatJson.requestObject(exchange.getRequestBody().readAllBytes());
                observed.set(sent);
                byte[] wire = bytes(reply);
                exchange.getResponseHeaders()
                        .set(
                                "Content-Type",
                                sent.path("stream").asBoolean(false) ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, wire.length);
                exchange.getResponseBody().write(wire);
            } catch (RuntimeException failure) {
                fixtureFailure.set(failure);
            }
        });
        upstream.start();
        var timeout = Duration.ofSeconds(5);
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config);
                var http = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(
                        http,
                        timeout,
                        64 * 1024,
                        64 * 1024,
                        PlatformRuntimeMetrics.disabled(),
                        new JdbcLlmUsageStore(db))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identity = new JdbcIdentityStore(db);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("lite-owner", null, null, "test-hash", false, List.of());
            String team = identity.createTeam("lite", "", owner.id(), List.of()).id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "upstream", base, "openai", true, true, 0);
            registry.createProvider(provider, "fixture-secret");
            var bridge = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "bridge",
                    provider.id(),
                    "vendor-model",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_BRIDGE);
            registry.createModel(bridge);
            var nativeModel = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "native",
                    provider.id(),
                    "vendor-model",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES);
            registry.createModel(nativeModel);
            var autoModel = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "automatic",
                    provider.id(),
                    "vendor-model",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_AUTO);
            registry.createModel(autoModel);
            var stateModel = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "state",
                    provider.id(),
                    "vendor-model",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_STATE);
            registry.createModel(stateModel);
            var jwt = new LocalJwtService(Optional.of("only-a-test-responses-lite-signing-key"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identity, sessions);
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "lite-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            var grants = new HashSet<>(Set.of(bridge.id(), nativeModel.id(), autoModel.id(), stateModel.id()));
            for (var reply : extra) {
                var model = new LlmRegistry.Model(
                        UUID.randomUUID().toString(),
                        team,
                        reply.alias,
                        provider.id(),
                        "provider-private",
                        true,
                        0,
                        LlmRegistry.Capability.RESPONSES);
                registry.createModel(model);
                grants.add(model.id());
            }
            registry.issue(token, grants);
            String bearer = jwt.issueApiToken(token);
            var router = new Router();
            var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var bindings = LlmGuardrailBindings.parse(
                    """
                {"definitions":[{"id":"history","local":{"mode":"enforce",
                  "rules":[{"direction":"input","action":"block","literal":"historical-block"}]}}],
                 "bindings":[{"guardrail_id":"history","scope":"model","scope_id":"%s","surface":"responses"}]}
                """
                            .formatted(autoModel.id()));
            new OpenAiApi(
                            new LlmCallerAccess(auth, registry, target),
                            adapter,
                            65536,
                            65536,
                            cipher,
                            TelemetryTracer.disabled(),
                            new LlmChatGuardrails(null, bindings))
                    .register(router);
            try (var gateway = new NettyHttp1TestServer(router)) {
                test.run(new Bridge(
                        gateway,
                        bearer,
                        team,
                        adapter.usageStore(),
                        completion,
                        nativeReply,
                        observed,
                        count,
                        fixtureFailure));
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void rejectsMalformedOrUnpairedLiteItems() {
        for (String input : List.of(
                """
                [{"type":"additional_tools","role":"user","tools":[]},{"role":"user","content":"x"}]
                """,
                """
                [{"type":"tool_search_output","execution":"client","call_id":"unknown","tools":[]}]
                """,
                """
                [{"type":"custom_tool_call","call_id":"call_a","name":"edit","input":"x"},
                 {"type":"function_call_output","call_id":"call_a","output":"y"}]
                """,
                """
                [{"type":"additional_tools","tools":[{"type":"web_search"}]},{"role":"user","content":"x"}]
                """)) {
            assertThatThrownBy(() -> OpenAiResponses.request(bytes("{\"model\":\"bridge\",\"input\":" + input + "}")))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    private static void assertLiteOutput(JsonNode body) {
        assertThat(body.at("/output/0/type").textValue()).isEqualTo("custom_tool_call");
        assertThat(body.at("/output/0/namespace").textValue()).isEqualTo("mcp__docs");
        assertThat(body.at("/output/0/name").textValue()).isEqualTo("edit");
        assertThat(body.at("/output/0/input").textValue()).isEqualTo("patch text");
        assertThat(body.at("/output/1/type").textValue()).isEqualTo("tool_search_call");
        assertThat(body.at("/output/1/execution").textValue()).isEqualTo("client");
        assertThat(body.at("/output/1/arguments/query").textValue()).isEqualTo("docs");
        assertThat(body.at("/output/2/type").textValue()).isEqualTo("function_call");
        assertThat(body.at("/output/2/namespace").textValue()).isEqualTo("mcp__docs");
        assertThat(body.at("/output/2/name").textValue()).isEqualTo("read");
    }

    private static String liteCompletion() {
        return """
                {"object":"chat.completion","id":"private","created":1,"model":"vendor",
                 "choices":[{"index":0,"message":{"role":"assistant","tool_calls":[
                   {"id":"back_edit","type":"function","function":{"name":"mcp__docs__edit","arguments":"{\\"content\\":\\"patch text\\"}"}},
                   {"id":"back_search","type":"function","function":{"name":"tool_search","arguments":"{\\"query\\":\\"docs\\"}"}},
                   {"id":"back_read","type":"function","function":{"name":"mcp__docs__read","arguments":"{}"}}
                 ]},"finish_reason":"tool_calls"}],
                 "usage":{"prompt_tokens":4,"completion_tokens":1,"total_tokens":5}}
                """;
    }

    private static String liteStream(String reply) {
        var completion = OpenAiChatJson.object(bytes(reply));
        var calls = completion.at("/choices/0/message/tool_calls");
        for (int i = 0; i < calls.size(); i++) ((tools.jackson.databind.node.ObjectNode) calls.get(i)).put("index", i);
        var chunk = OpenAiChatJson.JSON
                .createObjectNode()
                .put("object", "chat.completion.chunk")
                .put("id", "private")
                .put("model", "vendor")
                .put("created", 1);
        var choice = chunk.putArray("choices").addObject().put("index", 0).put("finish_reason", "tool_calls");
        choice.putObject("delta").put("role", "assistant").set("tool_calls", calls);
        chunk.set("usage", completion.get("usage"));
        return "data: " + chunk + "\n\ndata: [DONE]\n\n";
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode event(byte[] frame) {
        var data = new String(frame, StandardCharsets.UTF_8)
                .lines()
                .filter(line -> line.startsWith("data: "))
                .findFirst()
                .orElseThrow();
        return OpenAiChatJson.object(bytes(data.substring("data: ".length())));
    }
}
