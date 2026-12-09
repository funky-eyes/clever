package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmInstructionHistoryTest {
    private static final URI COMPATIBLE = URI.create("https://compatible.example/v1/messages");

    @Test
    void keepsInstructionsAfterTheAssistantInsteadOfHoistingThemToTheSystemPrefix() {
        var chat = request(
                """
                {"model":"alias","messages":[
                  {"role":"system","content":"opening instruction"},
                  {"role":"user","content":"first turn"},
                  {"role":"assistant","content":"assistant reply"},
                  {"role":"developer","content":"later instruction"},
                  {"role":"system","content":[{"type":"text","text":"second reminder"}]},
                  {"role":"user","content":"follow-up"}]}
                """);
        for (ObjectNode wire :
                List.of(AnthropicChat.request(chat, "provider", COMPATIBLE), BedrockConverse.request(chat))) {
            assertThat(wire.path("system").size()).isEqualTo(1);
            assertThat(wire.at("/system/0/text").asText()).isEqualTo("opening instruction");
            assertThat(wire.path("messages").size()).isEqualTo(3);
            assertThat(wire.at("/messages/2/role").asText()).isEqualTo("user");
            assertThat(wire.at("/messages/2/content/1/text").asText()).isEqualTo("later instruction");
            assertThat(wire.at("/messages/2/content/3/text").asText()).isEqualTo("second reminder");
            assertThat(wire.at("/messages/2/content/4/text").asText()).isEqualTo("follow-up");
        }
        var vertex = VertexGeminiWire.request(chat, true, false);
        assertThat(vertex.path("systemInstruction").path("parts").size()).isEqualTo(1);
        assertThat(vertex.at("/systemInstruction/parts/0/text").asText()).isEqualTo("opening instruction");
        assertThat(vertex.path("contents").size()).isEqualTo(3);
        assertThat(vertex.at("/contents/2/role").asText()).isEqualTo("user");
        assertThat(vertex.at("/contents/2/parts/1/text").asText()).isEqualTo("later instruction");
        assertThat(vertex.at("/contents/2/parts/3/text").asText()).isEqualTo("second reminder");
        assertThat(vertex.at("/contents/2/parts/4/text").asText()).isEqualTo("follow-up");
    }

    @Test
    void rejectsOutstandingDuplicateAndOutOfOrderToolResultsDespiteInterleavedInstructions() {
        String prefix =
                """
                {"model":"alias","messages":[
                  {"role":"user","content":"first turn"},
                  {"role":"assistant","tool_calls":[
                    {"id":"call_a","type":"function","function":{"name":"lookup","arguments":"{}"}},
                    {"id":"call_b","type":"function","function":{"name":"lookup","arguments":"{}"}}]},
                  {"role":"tool","tool_call_id":"call_a","content":"first result"},
                  {"role":"developer","content":"reminder"}
                """;
        List<Function<ObjectNode, ObjectNode>> adapters = List.of(
                chat -> AnthropicChat.request(chat, "provider", COMPATIBLE),
                BedrockConverse::request,
                chat -> VertexGeminiWire.request(chat, true, false));
        for (String suffix : List.of(
                "]}",
                ", {\"role\":\"tool\",\"tool_call_id\":\"call_a\",\"content\":\"duplicate\"}]}",
                ", {\"role\":\"user\",\"content\":\"interruption\"},"
                        + " {\"role\":\"tool\",\"tool_call_id\":\"call_b\",\"content\":\"late result\"}]}")) {
            var invalid = request(prefix + suffix);
            for (var adapter : adapters)
                assertThatThrownBy(() -> adapter.apply(invalid)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void explicitPoliciesKeepAuthorityOrAnnotateAfterCompleteToolResults() throws Exception {
        var chat = request(
                """
                {"model":"alias","messages":[
                  {"role":"system","content":"opening"},
                  {"role":"user","content":"question"},
                  {"role":"assistant","tool_calls":[
                    {"id":"a","type":"function","function":{"name":"lookup","arguments":"{}"}},
                    {"id":"b","type":"function","function":{"name":"lookup","arguments":"{}"}}]},
                  {"role":"tool","tool_call_id":"a","content":"one"},
                  {"role":"developer","content":"later rule"},
                  {"role":"tool","tool_call_id":"b","content":"two"}]}
                """);
        var target = URI.create("https://api.openai.com/v1/chat/completions");
        var preserve = LlmInstructionPolicy.PRESERVE.call(() -> LlmInstructionHistory.translatedChat(chat, target));
        var reminder = LlmInstructionPolicy.AS_USER.call(() -> LlmInstructionHistory.translatedChat(chat, target));
        for (var output : List.of(preserve, reminder)) {
            assertThat(output.at("/messages/3/tool_call_id").asText()).isEqualTo("a");
            assertThat(output.at("/messages/4/tool_call_id").asText()).isEqualTo("b");
        }
        assertThat(preserve.at("/messages/5/role").asText()).isEqualTo("developer");
        assertThat(preserve.at("/messages/5/content").asText()).isEqualTo("later rule");
        assertThat(reminder.at("/messages/5/role").asText()).isEqualTo("user");
        assertThat(reminder.at("/messages/5/content").asText())
                .contains("application instruction")
                .endsWith("later rule");
        assertThat(chat.at("/messages/4/role").asText()).isEqualTo("developer");
    }

    @Test
    void appliesCompatibleFallbackToTranslatedRequestsThroughTheChatAdapter() throws Exception {
        var observed = new AtomicReference<JsonNode>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                observed.set(
                        OpenAiChatJson.requestObject(exchange.getRequestBody().readAllBytes()));
                byte[] reply = bytes(
                        """
                        {"id":"chat_1","object":"chat.completion","created":1,"model":"private",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                        """);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        upstream.start();
        var timeout = Duration.ofSeconds(5);
        try (var http = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(http, timeout, 64 * 1024, 64 * 1024)) {
            var alias = new LlmRegistry.Model("test", "team", "alias", "provider", "private", true, 0);
            URI base = URI.create("http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
            var messages = AnthropicMessages.request(
                    bytes(
                            """
                    {"model":"alias","max_tokens":64,"system":"opening rule","messages":[
                      {"role":"user","content":"question"},
                      {"role":"system","content":[{"type":"text","text":"first "},{"type":"text","text":"update"}]},
                      {"role":"user","content":"follow-up"}
                    ]}
                    """));
            var chat = OpenAiAnthropicBridge.request(messages);
            var official = LlmInstructionHistory.translatedChat(
                    chat, URI.create("https://api.openai.com/v1/chat/completions"));
            assertThat(official.at("/messages/2/role").asText()).isEqualTo("system");
            assertThat(official.at("/messages/2/content").size()).isEqualTo(2);

            var response = adapter.messagesFromChat(
                    chat,
                    alias,
                    base,
                    "fixture",
                    RequestAbortSignal.NONE,
                    null,
                    "caller",
                    System.nanoTime() + timeout.toNanos());
            assertThat(response.status()).isEqualTo(200);
            assertThat(observed.get().at("/messages/0/role").asText()).isEqualTo("system");
            assertThat(observed.get().at("/messages/2/role").asText()).isEqualTo("user");
            assertThat(observed.get().at("/messages/2/content").asText())
                    .endsWith("\n\nfirst update")
                    .contains("application instruction");
            assertThat(observed.get().at("/messages/3/content").asText()).isEqualTo("follow-up");
            LlmInstructionPolicy.PRESERVE.call(() -> adapter.messagesFromChat(
                    chat,
                    alias,
                    base,
                    "fixture",
                    RequestAbortSignal.NONE,
                    null,
                    "caller",
                    System.nanoTime() + timeout.toNanos()));
            assertThat(observed.get().at("/messages/2/role").asText()).isEqualTo("system");
            LlmInstructionPolicy.AS_USER.call(() -> adapter.messagesFromChat(
                    chat,
                    alias,
                    base,
                    "fixture",
                    RequestAbortSignal.NONE,
                    null,
                    "caller",
                    System.nanoTime() + timeout.toNanos()));
            assertThat(observed.get().at("/messages/2/role").asText()).isEqualTo("user");

            var responses = OpenAiResponses.request(
                    bytes(
                            """
                    {"model":"alias","instructions":"opening rule","input":[
                      {"role":"user","content":"question"},
                      {"type":"function_call","call_id":"call_a","name":"lookup","arguments":"{}"},
                      {"type":"function_call","call_id":"call_b","name":"lookup","arguments":"{}"},
                      {"type":"function_call_output","call_id":"call_a","output":"first"},
                      {"role":"developer","content":"later rule"},
                      {"type":"function_call_output","call_id":"call_b","output":"second"}
                    ]}
                    """));
            var bridged = adapter.respondFromChat(
                    responses,
                    alias,
                    base,
                    "fixture",
                    RequestAbortSignal.NONE,
                    null,
                    "caller",
                    System.nanoTime() + timeout.toNanos(),
                    false);
            assertThat(bridged.status()).isEqualTo(200);
            assertThat(observed.get().at("/messages/0/role").asText()).isEqualTo("system");
            assertThat(observed.get().at("/messages/3/tool_call_id").asText()).isEqualTo("call_a");
            assertThat(observed.get().at("/messages/4/tool_call_id").asText()).isEqualTo("call_b");
            assertThat(observed.get().at("/messages/5/role").asText()).isEqualTo("user");
            assertThat(observed.get().at("/messages/5/content").asText()).endsWith("\n\nlater rule");

            var direct = adapter.complete(
                    chat,
                    alias,
                    base,
                    "fixture",
                    RequestAbortSignal.NONE,
                    null,
                    "caller",
                    System.nanoTime() + timeout.toNanos());
            assertThat(direct.status()).isEqualTo(200);
            assertThat(observed.get().at("/messages/2/role").asText()).isEqualTo("system");
            assertThat(observed.get().at("/messages/2/content").size()).isEqualTo(2);
        } finally {
            upstream.stop(0);
        }
    }

    private static byte[] bytes(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static ObjectNode request(String json) {
        return OpenAiChatJson.request(bytes(json));
    }
}
