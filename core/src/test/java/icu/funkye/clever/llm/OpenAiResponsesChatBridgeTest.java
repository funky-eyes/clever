package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
