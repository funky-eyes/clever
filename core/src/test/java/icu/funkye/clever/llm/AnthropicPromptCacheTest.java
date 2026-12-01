package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicPromptCacheTest {
    private static final String REQUEST =
            """
            {"model":"alias","max_tokens":100,"system":"instruct",
             "tools":[{"name":"lookup","input_schema":{"type":"object"}}],
             "messages":[{"role":"user","content":"question"},
                {"role":"assistant","content":[{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}]},
                {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"answer"},
                                           {"type":"text","text":"follow up"}]}]}
            """;
    private static final String REPLY =
            """
            {"id":"msg_1","type":"message","role":"assistant","model":"claude-fixture",
             "content":[{"type":"text","text":"こんにちは"}],"stop_reason":"end_turn",
             "usage":{"input_tokens":5,"output_tokens":3,"cache_read_input_tokens":2,"cache_creation_input_tokens":4}}
            """;
    private static final String EVENTS =
            """
            data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-fixture","content":[],"stop_reason":null,"usage":{"input_tokens":5,"output_tokens":0,"cache_read_input_tokens":2,"cache_creation_input_tokens":4}}}

            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"こんにちは"}}

            data: {"type":"content_block_stop","index":0}

            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

            data: {"type":"message_stop"}

            """;

    @Test
    void marksOnlyEligibleBlocksWithinPolicyAndDoesNotMutateCallerInput() {
        var original = AnthropicMessages.request(bytes(REQUEST)).body();
        var both = AnthropicPromptCache.apply(original, model("claude-fixture", new AnthropicPromptCache("1h", 2)));
        assertThat(AnthropicPromptCache.explicitBreakpoints(both)).isEqualTo(2);
        assertThat(AnthropicPromptCache.explicitBreakpoints(original)).isZero();
        assertThat(both.path("system").path(0).path("text").asText()).isEqualTo("instruct");
        assertThat(both.path("system").path(0).path("cache_control").path("ttl").asText())
                .isEqualTo("1h");
        assertThat(both.path("tools")).isEqualTo(original.path("tools"));
        assertThat(both.path("messages").path(1))
                .isEqualTo(original.path("messages").path(1));
        assertThat(both.path("messages").path(2).path("content").path(0))
                .isEqualTo(original.path("messages").path(2).path("content").path(0));
        assertThat(finalBlock(both).path("cache_control").path("ttl").asText()).isEqualTo("1h");

        var one = AnthropicPromptCache.apply(original, model("claude-fixture", new AnthropicPromptCache("5m", 1)));
        assertThat(one.path("system").isTextual()).isTrue();
        assertThat(finalBlock(one).path("cache_control").path("ttl").asText()).isEqualTo("5m");
        assertThat(AnthropicPromptCache.apply(original, model("other-model", new AnthropicPromptCache("5m", 2))))
                .isSameAs(original);
        assertThat(AnthropicPromptCache.apply(original, model("claude-fixture", null)))
                .isSameAs(original);

        var finalTool = original.deepCopy();
        ((tools.jackson.databind.node.ArrayNode)
                        finalTool.path("messages").path(2).path("content"))
                .remove(1);
        var markedSystem =
                AnthropicPromptCache.apply(finalTool, model("claude-fixture", new AnthropicPromptCache("5m", 2)));
        assertThat(AnthropicPromptCache.explicitBreakpoints(markedSystem)).isOne();
        assertThat(finalBlock(markedSystem).has("cache_control")).isFalse();
    }

    @Test
    void preservesExplicitCacheControlAndRejectsMoreThanTheProviderLimit() {
        var explicit = JSON.readTree(REQUEST).deepCopy();
        var tool = (ObjectNode) explicit.path("tools").path(0);
        tool.putObject("cache_control").put("type", "ephemeral").put("ttl", "5m");
        ObjectNode request = (ObjectNode) explicit;
        request.putObject("cache_control").put("type", "ephemeral").put("ttl", "1h");
        var nativeInput = AnthropicMessages.request(JSON.writeValueAsBytes(request));
        assertThat(AnthropicPromptCache.apply(
                        nativeInput.body(), model("claude-fixture", new AnthropicPromptCache("1h", 2))))
                .isEqualTo(nativeInput.body());
        assertThat(AnthropicPromptCache.explicitBreakpoints(nativeInput.body())).isEqualTo(2);
        assertThat(OpenAiAnthropicBridge.request(nativeInput)).isNull();

        var system = request.putArray("system");
        for (int i = 0; i < 3; i++)
            system.addObject()
                    .put("type", "text")
                    .put("text", "part " + i)
                    .putObject("cache_control")
                    .put("type", "ephemeral");
        assertThatThrownBy(() -> AnthropicMessages.request(JSON.writeValueAsBytes(request)))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(400));
    }

    @Test
    void sendsNativeMarkersOnHttpJsonAndSseAndLeavesCompatibleChatFallbackUntouched() throws Exception {
        var received = new LinkedBlockingQueue<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                var request = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                received.add(request);
                boolean stream = request.path("stream").asBoolean(false);
                boolean nativeMessages = exchange.getRequestURI().getPath().endsWith("/messages");
                var output = nativeMessages
                        ? stream ? EVENTS : REPLY
                        : """
                        {"id":"cmpl-1","object":"chat.completion","created":1,"model":"backup",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"backup"},"finish_reason":"stop"}]}
                        """;
                var payload = bytes(output);
                exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        var configured = model("claude-fixture", new AnthropicPromptCache("1h", 2));
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var adapter = new OpenAiChatAdapter(http, Duration.ofSeconds(3), 4096, 8192)) {
            var buffered = adapter.messages(
                    AnthropicMessages.request(bytes(REQUEST)),
                    configured,
                    endpoint,
                    "test",
                    RequestAbortSignal.NONE,
                    null,
                    null,
                    adapter.deadline());
            assertThat(buffered.status()).isEqualTo(200);
            var usage = OpenAiChatJson.object(buffered.body()).path("usage");
            assertThat(AnthropicMessages.counts(usage)).isEqualTo(new LlmUsageStore.Counts(11, 3, 2L, 14, 4L));
            assertThat(AnthropicPromptCache.explicitBreakpoints(received.remove()))
                    .isEqualTo(2);

            var body = OpenAiChatJson.object(bytes(REQUEST)).put("stream", true);
            var streamed = adapter.messages(
                    AnthropicMessages.request(JSON.writeValueAsBytes(body)),
                    configured,
                    endpoint,
                    "test",
                    RequestAbortSignal.NONE,
                    null,
                    null,
                    adapter.deadline());
            assertThat(AnthropicPromptCache.explicitBreakpoints(received.remove()))
                    .isEqualTo(2);
            var wire = new ByteArrayOutputStream();
            streamed.stream().produce(new GatewayStreamSink() {
                public void write(byte[] frame) {
                    wire.writeBytes(frame);
                }

                public boolean isOpen() {
                    return true;
                }
            });
            assertThat(wire.toString(StandardCharsets.UTF_8))
                    .contains("event: message_stop", "こんにちは", "\"cache_creation_input_tokens\":4");

            var cancelled = adapter.messages(
                    AnthropicMessages.request(JSON.writeValueAsBytes(body)),
                    configured,
                    endpoint,
                    "test",
                    RequestAbortSignal.NONE,
                    null,
                    null,
                    adapter.deadline());
            assertThat(AnthropicPromptCache.explicitBreakpoints(received.remove()))
                    .isEqualTo(2);
            cancelled.abortStream();

            var chat = OpenAiChatJson.request(
                    bytes(
                            """
                    {"model":"alias","messages":[{"role":"user","content":"question"}]}
                    """));
            var backup = adapter.complete(chat, configured, endpoint, "test", RequestAbortSignal.NONE);
            assertThat(backup.status()).isEqualTo(200);
            assertThat(AnthropicPromptCache.explicitBreakpoints(received.remove()))
                    .isZero();
        } finally {
            server.stop(0);
        }
    }

    private static JsonNode finalBlock(JsonNode body) {
        var messages = body.path("messages");
        var content = messages.path(messages.size() - 1).path("content");
        return content.path(content.size() - 1);
    }

    private static LlmRegistry.Model model(String upstream, AnthropicPromptCache policy) {
        return new LlmRegistry.Model(
                "model", "team", "alias", "provider", upstream, true, 0, LlmRegistry.Capability.CHAT, null, policy);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
