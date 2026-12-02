package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MiniMaxResponsesContractTest {
    private static final String MODEL = "MiniMax-M3.1-Flash";
    private static final String ALIAS = "reasoning-alias";
    private static final String REASONING_ID = "mock_rs";
    private static final String MESSAGE_ID = "mock_msg";
    private static final String THINKING = "Synthetic reasoning.";
    private static final String ANSWER = "Synthetic answer.";
    private static final LlmRegistry.Model ROUTE =
            new LlmRegistry.Model("id", "team", ALIAS, "provider", MODEL, true, 0);

    @Test
    void projectsDocumentedBufferedReasoningAndReplaysItWithTheFunctionResult() throws Exception {
        var upstream = response("completed");
        var outputItems = upstream.withArray("output")
                .add(reasoning("completed", THINKING))
                .add(message("completed", ANSWER));
        outputItems
                .addObject()
                .put("id", "mock_fc_0")
                .put("type", "function_call")
                .put("status", "completed")
                .put("call_id", "mock_call")
                .put("name", "lookup")
                .put("arguments", "{}");
        usage(upstream);
        var first = request();
        first.putObject("reasoning").put("effort", "max");
        first.putArray("tools").addObject().put("type", "function").put("name", "lookup");

        try (var mock = new MockProvider("application/json", upstream.toString())) {
            var reply = mock.send(first);
            assertThat(reply.status()).isEqualTo(200);
            var body = JSON.readTree(reply.body());
            var output = body.path("output");
            assertThat(output.path(0)).isEqualTo(reasoning("completed", THINKING));
            assertThat(output.at("/1/content/0/text").textValue()).isEqualTo(ANSWER);
            assertThat(output.path(2).path("call_id").textValue()).isEqualTo("mock_call");
            assertThat(body.path("model").textValue()).isEqualTo(ALIAS);
            assertThat(body.at("/usage/output_tokens_details/reasoning_tokens").intValue())
                    .isEqualTo(3);
            assertThat(body.toString()).doesNotContain(MODEL, "provider-private");
            var sent = mock.requests.remove();
            assertThat(sent.path("model").textValue()).isEqualTo(MODEL);
            assertThat(sent.at("/reasoning/effort").textValue()).isEqualTo("max");
            assertThat(sent.path("store").booleanValue()).isFalse();

            var followUp = first.deepCopy();
            var history = followUp.putArray("input");
            history.addObject().put("role", "user").put("content", "Hi");
            output.forEach(history::add);
            history.addObject()
                    .put("type", "function_call_output")
                    .put("call_id", "mock_call")
                    .put("output", "result");
            assertThat(mock.send(followUp).status()).isEqualTo(200);
            var replay = mock.requests.remove();
            assertThat(replay.path("input")).isEqualTo(history);
            assertThat(replay.has("previous_response_id")).isFalse();
        }
    }

    @Test
    void relaysTheDocumentedMiniMaxReasoningSseLifecycleAndTheAssistantAnswer() throws Exception {
        // Use the Create Response OpenAPI stream example's event order and fields, with synthetic text.
        var wire = new StringBuilder();
        for (var event : stream()) {
            wire.append("event: ").append(event.path("type").textValue()).append("\ndata: ");
            wire.append(event).append("\n\n");
        }
        try (var mock = new MockProvider("text/event-stream", wire.toString())) {
            var reply = mock.send(request().put("stream", true));
            assertThat(reply.status()).isEqualTo(200);
            var received = new ByteArrayOutputStream();
            try {
                reply.stream().produce(new GatewayStreamSink() {
                    @Override
                    public void write(byte[] chunk) {
                        received.writeBytes(chunk);
                    }

                    @Override
                    public boolean isOpen() {
                        return true;
                    }
                });
            } finally {
                reply.abortStream();
            }
            String text = received.toString(StandardCharsets.UTF_8);
            assertThat(text)
                    .contains(
                            "event: response.reasoning_text.delta",
                            "event: response.reasoning_text.done",
                            "event: response.output_text.delta",
                            "event: response.completed",
                            THINKING,
                            ANSWER,
                            "\"reasoning_tokens\":3",
                            ALIAS)
                    .doesNotContain("event: error", MODEL, "provider-private");
            assertThat(mock.requests.remove().path("stream").booleanValue()).isTrue();
        }
    }

    @Test
    void rejectsMalformedReasoningAtItsStreamBoundary() {
        var events = stream();
        var converter =
                new OpenAiResponseEvents(ALIAS, OpenAiResponses.request(JSON.writeValueAsBytes(request())), null);
        events.subList(0, 4).forEach(converter::projectNode);
        var delta = events.get(4);
        assertThatThrownBy(() -> converter.projectNode(delta.deepCopy().put("item_id", "wrong")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> converter.projectNode(delta.deepCopy().put("output_index", 1)))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> converter.projectNode(delta.deepCopy().put("content_index", 1)))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> converter.projectNode(delta.deepCopy().put("type", "response.output_text.delta")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> converter.projectNode(
                        delta.deepCopy().put("delta", "x".repeat(OpenAiResponses.MAX_REASONING_CHARS + 1))))
                .isInstanceOf(OpenAiApi.Failure.class);
        converter.projectNode(delta);
        converter.projectNode(events.get(5));
        var done = events.get(6);
        assertThatThrownBy(() -> converter.projectNode(done.deepCopy().put("text", "wrong")))
                .isInstanceOf(OpenAiApi.Failure.class);
        converter.projectNode(done);
        var partDone = events.get(7);
        assertThatThrownBy(
                        () -> converter.projectNode(partDone.deepCopy().set("part", part("reasoning_text", "wrong"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        converter.projectNode(partDone);
        var itemDone = events.get(8);
        assertThatThrownBy(
                        () -> converter.projectNode(itemDone.deepCopy().set("item", reasoning("completed", "wrong"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        converter.projectNode(itemDone);
        events.subList(9, 15).forEach(converter::projectNode);
        var completed = events.get(15);
        var projected = completed.deepCopy();
        projected.path("response").withArray("output").set(0, reasoning("completed", "wrong"));
        assertThatThrownBy(() -> converter.projectNode(projected)).isInstanceOf(OpenAiApi.Failure.class);
        converter.projectNode(completed);
        assertThat(converter.counts).isEqualTo(new LlmUsageStore.Counts(12, 6, 2L, 18));
    }

    @Test
    void acceptsAReasoningOnlyIncompleteReplyWithoutCountingItAsAnswerContent() throws Exception {
        var upstream = response("incomplete");
        upstream.putObject("incomplete_details").put("reason", "max_output_tokens");
        upstream.withArray("output").add(reasoning("incomplete", THINKING));
        usage(upstream);
        try (var mock = new MockProvider("application/json", upstream.toString())) {
            var reply = mock.send(request().put("max_output_tokens", 16));
            assertThat(reply.status()).isEqualTo(200);
            var body = JSON.readTree(reply.body());
            assertThat(body.path("status").textValue()).isEqualTo("incomplete");
            assertThat(body.at("/incomplete_details/reason").textValue()).isEqualTo("max_output_tokens");
            assertThat(body.path("output")).containsExactly(reasoning("incomplete", THINKING));
            assertThat(body.toString()).doesNotContain("output_text");
            assertThat(body.at("/usage/output_tokens").intValue()).isEqualTo(6);
            assertThat(body.at("/usage/output_tokens_details/reasoning_tokens").intValue())
                    .isEqualTo(3);
            assertThat(mock.requests.remove().path("max_output_tokens").intValue())
                    .isEqualTo(16);
        }
        var parsed = OpenAiResponses.request(JSON.writeValueAsBytes(request()));
        var partial = OpenAiResponses.response(JSON.writeValueAsBytes(upstream), ALIAS, parsed);
        assertThat(partial.hasAnswerContent()).isFalse();
    }

    @Test
    void boundsReasoningHistoryKeepsItOnTheNativeWireAndRejectsUnsupportedItems() {
        var input = request();
        var history = input.putArray("input");
        history.addObject().put("role", "user").put("content", "Hi");
        history.add(reasoning("completed", THINKING));
        history.addObject().put("role", "user").put("content", "Follow up");
        var parsed = OpenAiResponses.request(JSON.writeValueAsBytes(input));
        assertThatThrownBy(() -> OpenAiResponsesChatBridge.request(parsed)).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(LlmHeadroomTranscript.of(input, LlmHeadroomTranscript.Wire.RESPONSES, false)
                        .slots())
                .isEmpty();
        assertThat(LlmHeadroomTranscript.responsesAsChat(history).toString()).doesNotContain(THINKING);

        var summaryOnly = JSON.createObjectNode().put("type", "reasoning");
        summaryOnly.putArray("summary").add(part("summary_text", "Synthetic summary."));
        history.set(1, summaryOnly);
        assertThat(OpenAiResponses.request(JSON.writeValueAsBytes(input)).body().at("/input/1"))
                .isEqualTo(summaryOnly);

        for (var bad : List.of(
                reasoning("completed", "x".repeat(OpenAiResponses.MAX_REASONING_CHARS + 1)),
                reasoning("completed", THINKING).put("encrypted_content", "opaque"),
                reasoning("completed", THINKING)
                        .set("content", JSON.createArrayNode().add(part("output_text", THINKING))),
                reasoning("completed", THINKING).put("type", "computer_call"))) {
            history.set(1, bad);
            assertThatThrownBy(() -> OpenAiResponses.request(JSON.writeValueAsBytes(input)))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var response = response("completed");
        response.withArray("output")
                .add(reasoning("completed", THINKING)
                        .set(
                                "content",
                                JSON.createArrayNode()
                                        .add(part("reasoning_text", "").put("text", true))));
        assertThatThrownBy(() -> OpenAiResponses.response(JSON.writeValueAsBytes(response), ALIAS, parsed))
                .isInstanceOf(OpenAiApi.Failure.class);
        var active = request().set("reasoning", JSON.createObjectNode().put("effort", "high"));
        var request = OpenAiResponses.request(JSON.writeValueAsBytes(active));
        assertThatThrownBy(() -> OpenAiResponsesChatBridge.request(request)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void keepsReasoningOutOfTheHeadroomRelayAndReplaysItOnTheNativeRedrive() {
        var current = request();
        current.putArray("input").addObject().put("role", "user").put("content", "Hi");
        var reasoning = reasoning("completed", THINKING);
        var call = JSON.createObjectNode().put("type", "function_call");
        call.put("id", "mock_fc_0").put("status", "completed").put("call_id", "retrieve_call");
        call.put("name", LlmHeadroomTranscript.RETRIEVE).put("arguments", "{\"hash\":\"mock_hash\"}");
        var response = response("completed");
        response.withArray("output").add(reasoning).add(call);
        var turn = new LlmHeadroomTurn("turn", LlmHeadroomTranscript.Wire.RESPONSES, Set.of("mock_hash"));
        var relay = turn.responseForSidecar(response);
        assertThat(relay.toString()).doesNotContain(THINKING, REASONING_ID);
        var answer = JSON.createObjectNode()
                .put("turn_id", "turn")
                .put("action", "redrive")
                .put("round", 1);
        var messages = answer.putObject("request").putArray("messages");
        messages.addObject().put("role", "user").put("content", "Hi");
        messages.add(relay.at("/choices/0/message"));
        messages.addObject()
                .put("role", "tool")
                .put("tool_call_id", "retrieve_call")
                .put("content", "lookup result");
        var next = turn.next(current, response, answer, 0);
        assertThat(next.path("input").path(1)).isEqualTo(reasoning);
        assertThat(next.path("input").path(2)).isEqualTo(call);
        assertThat(next.at("/input/3/output").textValue()).isEqualTo("lookup result");
        assertThat(OpenAiResponses.request(JSON.writeValueAsBytes(next)).body().path("input"))
                .isEqualTo(next.path("input"));
    }

    private static List<ObjectNode> stream() {
        var running = response("in_progress");
        var done = response("completed");
        done.withArray("output").add(reasoning("completed", THINKING)).add(message("completed", ANSWER));
        usage(done);
        return List.of(
                event("response.created", 0).set("response", running),
                event("response.in_progress", 1).set("response", running),
                event("response.output_item.added", 2)
                        .put("output_index", 0)
                        .set("item", reasoning("in_progress", null)),
                contentEvent("response.content_part.added", 3, 0, REASONING_ID).set("part", part("reasoning_text", "")),
                contentEvent("response.reasoning_text.delta", 4, 0, REASONING_ID)
                        .put("delta", "Synthetic "),
                contentEvent("response.reasoning_text.delta", 5, 0, REASONING_ID)
                        .put("delta", "reasoning."),
                contentEvent("response.reasoning_text.done", 6, 0, REASONING_ID).put("text", THINKING),
                contentEvent("response.content_part.done", 7, 0, REASONING_ID)
                        .set("part", part("reasoning_text", THINKING)),
                event("response.output_item.done", 8)
                        .put("output_index", 0)
                        .set("item", reasoning("completed", THINKING)),
                event("response.output_item.added", 9).put("output_index", 1).set("item", message("in_progress", null)),
                contentEvent("response.content_part.added", 10, 1, MESSAGE_ID).set("part", part("output_text", "")),
                contentEvent("response.output_text.delta", 11, 1, MESSAGE_ID).put("delta", ANSWER),
                contentEvent("response.output_text.done", 12, 1, MESSAGE_ID).put("text", ANSWER),
                contentEvent("response.content_part.done", 13, 1, MESSAGE_ID).set("part", part("output_text", ANSWER)),
                event("response.output_item.done", 14).put("output_index", 1).set("item", message("completed", ANSWER)),
                event("response.completed", 15).set("response", done));
    }

    private static ObjectNode request() {
        return JSON.createObjectNode().put("model", ALIAS).put("input", "Hi");
    }

    private static ObjectNode response(String status) {
        var response = JSON.createObjectNode()
                .put("id", "mock_response")
                .put("object", "response")
                .put("created_at", 100L)
                .put("model", MODEL)
                .put("status", status)
                .put("vendor_metadata", "provider-private");
        response.putArray("output");
        return response;
    }

    private static void usage(ObjectNode response) {
        var usage = response.putObject("usage")
                .put("input_tokens", 12)
                .put("output_tokens", 6)
                .put("total_tokens", 18);
        usage.putObject("input_tokens_details").put("cached_tokens", 2);
        usage.putObject("output_tokens_details").put("reasoning_tokens", 3);
    }

    private static ObjectNode reasoning(String status, String text) {
        var reasoning = item("reasoning", REASONING_ID, status, "reasoning_text", text);
        reasoning.putArray("summary");
        return reasoning;
    }

    private static ObjectNode message(String status, String text) {
        return item("message", MESSAGE_ID, status, "output_text", text).put("role", "assistant");
    }

    private static ObjectNode item(String type, String id, String status, String partType, String text) {
        var item = JSON.createObjectNode().put("type", type).put("id", id).put("status", status);
        var content = item.putArray("content");
        if (text != null) content.add(part(partType, text));
        return item;
    }

    private static ObjectNode part(String type, String text) {
        return JSON.createObjectNode().put("type", type).put("text", text);
    }

    private static ObjectNode event(String type, int sequence) {
        return JSON.createObjectNode().put("type", type).put("sequence_number", sequence);
    }

    private static ObjectNode contentEvent(String type, int sequence, int output, String id) {
        return event(type, sequence)
                .put("output_index", output)
                .put("item_id", id)
                .put("content_index", 0);
    }

    private static final class MockProvider implements AutoCloseable {
        private final HttpServer server;
        private final ApacheLlmTransport transport;
        private final OpenAiChatAdapter adapter;
        final LinkedBlockingQueue<ObjectNode> requests = new LinkedBlockingQueue<>();

        MockProvider(String contentType, String body) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            server.createContext("/v1/responses", exchange -> {
                try (exchange) {
                    requests.add(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                    exchange.getResponseHeaders().set("Content-Type", contentType);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            server.start();
            transport = new ApacheLlmTransport(1, Duration.ofSeconds(3));
            adapter = new OpenAiChatAdapter(
                    transport, Duration.ofSeconds(3), 65_536, 65_536, new PlatformRuntimeMetrics(), null);
        }

        GatewayResponse send(ObjectNode request) throws Exception {
            return adapter.respond(
                    OpenAiResponses.request(JSON.writeValueAsBytes(request)),
                    ROUTE,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"),
                    "fixture-key",
                    RequestAbortSignal.NONE,
                    new LlmUsageStore.Key("mock", 1),
                    "caller",
                    adapter.deadline(),
                    OpenAiResponses.NativeIds.UNCHANGED);
        }

        @Override
        public void close() throws Exception {
            try (transport;
                    adapter) {
                server.stop(0);
            }
        }
    }
}
