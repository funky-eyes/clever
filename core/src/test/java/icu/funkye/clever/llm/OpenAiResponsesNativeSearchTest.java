package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.GatewayResponse;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiResponsesNativeSearchTest {
    private static final String OFFICIAL = "https://api.openai.com/v1";
    private static final String FIRST =
            """
            {"model":"lite","input":"Find a tool for retrieving an order.",
             "tools":[{"type":"tool_search","execution":"client",
                       "parameters":{"type":"object","properties":{"goal":{"type":"string"}}}},
                      {"type":"function","name":"deferred_order","defer_loading":true}]}
            """;
    private static final String REPLAY =
            """
            {"model":"lite","input":[
              {"type":"additional_tools","role":"developer","tools":[
                {"type":"tool_search","execution":"client"},
                {"type":"function","name":"deferred_order","defer_loading":true}
              ]},
              {"role":"user","content":"Find a tool for retrieving an order."},
              {"type":"tool_search_call","id":"ts_order","execution":"client","call_id":"call_search",
               "status":"completed","arguments":{"goal":"Find the order tool."}},
              {"type":"tool_search_output","execution":"client","call_id":"call_search","tools":[
                {"type":"namespace","name":"orders","description":"Order tools","tools":[
                  {"type":"function","name":"lookup","parameters":{"type":"object"}}
                ]}
              ]}
            ]}
            """;

    @Test
    void preservesVerifiedClientSearchHistoryAndKeepsUnverifiedShapesOnTheBridge() {
        var request = request(REPLAY);
        assertThat(OpenAiApi.nativeLiteTarget("openai", OFFICIAL, request)).isTrue();
        assertThat(OpenAiApi.nativeLiteTarget("openai", "https://compatible.example/v1", request))
                .isFalse();
        var nativeRequest = request.bridgeTools().nativeRequest(request);
        assertThat(nativeRequest.body().path("input"))
                .isEqualTo(JSON.readTree(REPLAY).path("input"));
        assertThat(nativeRequest.tools().names()).containsExactlyInAnyOrder("tool_search", "orders__lookup");
        assertThat(request.body().at("/input/1/name").textValue()).isEqualTo("tool_search");
        assertThat(request.body().at("/input/2/output").textValue()).contains("orders__lookup");
        assertThat(request(REPLAY.replace("call_search", "x".repeat(65)))
                        .bridgeTools()
                        .canUseNative())
                .isFalse();
        assertThat(request(REPLAY.replace("{\"goal\":\"Find the order tool.\"}", "\"legacy-serialized\""))
                        .bridgeTools()
                        .canUseNative())
                .isFalse();
        assertThat(request(REPLAY.replace("\"name\":\"lookup\"", "\"name\":\"lookup\",\"defer_loading\":true"))
                        .bridgeTools()
                        .canUseNative())
                .isFalse();
        assertThat(request(REPLAY.replace("\"name\":\"deferred_order\"", "\"name\":\"orders__lookup\""))
                        .bridgeTools()
                        .canUseNative())
                .isFalse();
        assertThatThrownBy(() -> request(REPLAY.replace(
                        "\"call_id\":\"call_search\",\"tools\"", "\"call_id\":\"foreign_call\",\"tools\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> request(REPLAY.replace(
                        "\"type\":\"function\",\"name\":\"lookup\"", "\"type\":\"mcp\",\"name\":\"lookup\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> request(FIRST.replace("\"execution\":\"client\"", "\"execution\":\"server\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void validatesNativeSearchAndLoadedCallsThroughTheHttpAdapter() throws Exception {
        var seen = new AtomicReference<ObjectNode>();
        var reply = new AtomicReference<>(envelope("completed", search("completed", "Find the order tool.")));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                seen.set(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                var body = JSON.writeValueAsBytes(reply.get());
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var timeout = Duration.ofSeconds(5);
        try (var transport = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536)) {
            var target = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var begin = nativeRequest(FIRST);
            var response = send(adapter, begin, target);
            assertThat(seen.get().path("tools")).isEqualTo(JSON.readTree(FIRST).path("tools"));
            assertThat(seen.get().path("input").textValue()).isEqualTo("Find a tool for retrieving an order.");
            assertThat(response.at("/output/0/arguments/goal").textValue()).isEqualTo("Find the order tool.");
            assertThat(response.at("/output/0/call_id").textValue()).isEqualTo("call_search");
            assertThat(response.at("/output/0/execution").textValue()).isEqualTo("client");
            assertThat(response.at("/output/0").has("created_by")).isFalse();

            reply.set(envelope("completed", function("deferred_order", null)));
            assertThatThrownBy(() -> send(adapter, begin, target)).isInstanceOf(OpenAiApi.Failure.class);
            reply.set(envelope("completed", function("lookup", "orders")));
            var replay = nativeRequest(REPLAY);
            assertThat(send(adapter, replay, target).at("/output/0/namespace").textValue())
                    .isEqualTo("orders");
            assertThat(seen.get().path("input")).isEqualTo(JSON.readTree(REPLAY).path("input"));

            var malformed = List.of(
                    search("completed", "goal").put("execution", "server"),
                    search("completed", "goal").putNull("call_id"),
                    search("completed", "goal").put("arguments", "foreign raw text"),
                    search("completed", "goal").put("status", "in_progress"),
                    search("completed", "goal").put("type", "tool_search_output"));
            for (var invalid : malformed) {
                reply.set(envelope("completed", invalid));
                assertThatThrownBy(() -> send(adapter, begin, target)).isInstanceOf(OpenAiApi.Failure.class);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void enforcesTheCallerSelectionAndAggregateToolLimitForNativeSearch() {
        var noTools = (ObjectNode) JSON.readTree(FIRST);
        noTools.put("tool_choice", "none");
        var noSearch = nativeRequest(noTools.toString());
        var available = nativeRequest(FIRST);
        var reply = envelope("completed", search("completed", "Lookup"));
        assertThatThrownBy(() -> OpenAiResponses.response(bytes(reply.toString()), "lite", noSearch))
                .isInstanceOf(OpenAiApi.Failure.class);
        for (var invalid : List.of(
                envelope("completed", search("completed", "x".repeat(OpenAiResponses.MAX_ARGUMENT_CHARS))),
                envelope(
                        "completed",
                        search("completed", "one"),
                        search("completed", "two").put("id", "ts_other")))) {
            assertThatThrownBy(() -> OpenAiResponses.response(bytes(invalid.toString()), "lite", available))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var oneCall = nativeRequest(((ObjectNode) JSON.readTree(FIRST))
                .put("parallel_tool_calls", false)
                .toString());
        var twoCalls = envelope(
                "completed",
                search("completed", "one"),
                search("completed", "two").put("id", "ts_other").put("call_id", "call_other"));
        assertThatThrownBy(() -> OpenAiResponses.response(bytes(twoCalls.toString()), "lite", oneCall))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void matchesSearchCallAndArgumentObjectsAcrossTheNativeSseLifecycle() throws Exception {
        var request = nativeRequest(FIRST.replace("\"model\":\"lite\"", "\"model\":\"lite\",\"stream\":true"));
        var start = event("response.created", 0).set("response", envelope("in_progress"));
        var added = itemEvent("response.output_item.added", 1, search("in_progress", null));
        var done = itemEvent("response.output_item.done", 2, search("completed", "Find the order tool."));
        var terminal = event("response.completed", 3)
                .set("response", envelope("completed", search("completed", "Find the order tool.")));
        var wire = new AtomicReference<>(sse(start, added, done, terminal));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] response = bytes(wire.get());
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        var timeout = Duration.ofSeconds(5);
        try (var transport = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536)) {
            var target = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            assertThat(receive(adapter, request, target))
                    .contains(
                            "event: response.output_item.added",
                            "event: response.output_item.done",
                            "event: response.completed",
                            "Find the order tool.")
                    .doesNotContain("event: error", "function_call_arguments", "created_by");
            wire.set(sse(
                    start,
                    added,
                    done,
                    event("response.completed", 3)
                            .set("response", envelope("completed", search("completed", "forged terminal arguments")))));
            assertThat(receive(adapter, request, target))
                    .contains("event: error", "upstream_error")
                    .doesNotContain("event: response.completed", "forged terminal arguments");
            wire.set(sse(
                    start,
                    added,
                    itemEvent(
                            "response.output_item.done",
                            2,
                            search("completed", "foreign result").put("call_id", "foreign_call"))));
            assertThat(receive(adapter, request, target))
                    .contains("event: error")
                    .doesNotContain("foreign result", "foreign_call");
            wire.set(sse(
                    start,
                    itemEvent("response.output_item.added", 1, search("in_progress", "original")),
                    itemEvent("response.output_item.done", 2, search("completed", "replacement"))));
            assertThat(receive(adapter, request, target))
                    .contains("event: error", "original")
                    .doesNotContain("replacement");
        } finally {
            server.stop(0);
        }
    }

    private static ObjectNode envelope(String status, ObjectNode... items) {
        var response = JSON.createObjectNode()
                .put("id", "resp_native_search")
                .put("object", "response")
                .put("created_at", 1)
                .put("model", "gpt-5.4")
                .put("status", status);
        response.putArray("output").addAll(List.of(items));
        return response;
    }

    private static ObjectNode search(String status, String goal) {
        var call = JSON.createObjectNode()
                .put("type", "tool_search_call")
                .put("id", "ts_order")
                .put("call_id", "call_search")
                .put("execution", "client")
                .put("status", status)
                .put("created_by", "hidden-actor");
        var arguments = call.putObject("arguments");
        if (goal != null) arguments.put("goal", goal);
        return call;
    }

    private static ObjectNode function(String name, String namespace) {
        var call = JSON.createObjectNode()
                .put("type", "function_call")
                .put("id", "fc_order")
                .put("call_id", "call_order")
                .put("name", name)
                .put("arguments", "{}")
                .put("status", "completed");
        if (namespace != null) call.put("namespace", namespace);
        return call;
    }

    private static ObjectNode event(String kind, int number) {
        return JSON.createObjectNode().put("type", kind).put("sequence_number", number);
    }

    private static ObjectNode itemEvent(String kind, int number, ObjectNode item) {
        return event(kind, number).put("output_index", 0).set("item", item);
    }

    private static String sse(ObjectNode... events) {
        var result = new StringBuilder();
        for (var event : events) result.append("data: ").append(event).append("\n\n");
        return result.toString();
    }

    private static JsonNode send(OpenAiChatAdapter adapter, OpenAiResponses.Request request, URI target)
            throws Exception {
        return JSON.readTree(respond(adapter, request, target).body());
    }

    private static String receive(OpenAiChatAdapter adapter, OpenAiResponses.Request request, URI target)
            throws Exception {
        var projected = new ByteArrayOutputStream();
        respond(adapter, request, target).stream().produce(new GatewayStreamSink() {
            @Override
            public void write(byte[] chunk) {
                projected.writeBytes(chunk);
            }

            @Override
            public boolean isOpen() {
                return true;
            }
        });
        return projected.toString(StandardCharsets.UTF_8);
    }

    private static GatewayResponse respond(OpenAiChatAdapter adapter, OpenAiResponses.Request request, URI target)
            throws Exception {
        var model = new LlmRegistry.Model("model", "team", "lite", "provider", "gpt-5.4", true, 0);
        var response = adapter.respond(
                request,
                model,
                target,
                "fixture",
                RequestAbortSignal.NONE,
                new LlmUsageStore.Key("native-search-test", 1),
                "caller",
                adapter.deadline(),
                OpenAiResponses.NativeIds.UNCHANGED);
        assertThat(response.status()).isEqualTo(200);
        return response;
    }

    private static OpenAiResponses.Request nativeRequest(String input) {
        var validated = request(input);
        assertThat(OpenAiApi.nativeLiteTarget("openai", OFFICIAL, validated)).isTrue();
        return validated.bridgeTools().nativeRequest(validated);
    }

    private static OpenAiResponses.Request request(String input) {
        return OpenAiResponses.request(bytes(input));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
