package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmRegistry.Capability.RESPONSES_AUTO;
import static icu.funkye.clever.llm.LlmRegistry.Capability.RESPONSES_BRIDGE;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiResponsesNativeLiteTest {
    private static final String OFFICIAL = "https://api.openai.com/v1";
    private static final String REQUEST =
            """
            {"model":"lite","input":[{"type":"additional_tools","role":"developer","tools":[
                {"type":"namespace","name":"workspace","description":"Workspace helpers.","tools":[
                  {"type":"function","name":"read_file","parameters":{"type":"object"}},
                  {"type":"custom","name":"find_text","format":{"type":"grammar","syntax":"lark","definition":"start: /.+/"}}
                ]}]},{"role":"user","content":"Find the paragraph."}],
             "client_metadata":{"private":"local-client-id"}}
            """;

    @Test
    void selectsNativeOnlyForValidatedLiteOnTheOfficialOpenAiOrigin() {
        var request = request(REQUEST);
        assertThat(OpenAiApi.nativeLiteTarget("openai", OFFICIAL, request)).isTrue();
        assertThat(OpenAiApi.nativeLiteTarget("openai", "https://api.openai.com:443/v1/", request))
                .isTrue();
        assertThat(OpenAiApi.responsesBridge(RESPONSES_AUTO, "openai", OFFICIAL, LlmResponsesSurface.AUTO, request))
                .isFalse();
        assertThat(OpenAiApi.responsesBridge(RESPONSES_BRIDGE, "openai", OFFICIAL, LlmResponsesSurface.AUTO, request))
                .isTrue();
        for (String base : List.of(
                "https://api.openai.com.evil.test/v1",
                "http://api.openai.com/v1",
                "https://api.openai.com:9443/v1",
                "https://api.openai.com/v1/proxy",
                "https://api.openai.com/v1?x=1",
                "https://user@api.openai.com/v1")) {
            assertThat(OpenAiApi.nativeLiteTarget("openai", base, request))
                    .as(base)
                    .isFalse();
            assertThat(OpenAiApi.responsesBridge(RESPONSES_AUTO, "openai", base, LlmResponsesSurface.AUTO, request))
                    .as(base)
                    .isTrue();
        }
        var search = request(REQUEST.replace(
                "\"model\":\"lite\",",
                "\"model\":\"lite\",\"tools\":[{\"type\":\"tool_search\",\"execution\":\"client\"}],"));
        assertThat(OpenAiApi.nativeLiteTarget("openai", OFFICIAL, search)).isFalse();
        assertThat(OpenAiApi.responsesBridge(RESPONSES_AUTO, "openai", OFFICIAL, LlmResponsesSurface.AUTO, search))
                .isTrue();
        assertThat(OpenAiApi.responsesBridge(
                        RESPONSES_AUTO,
                        "openai",
                        OFFICIAL,
                        LlmResponsesSurface.AUTO,
                        request("{\"model\":\"lite\",\"input\":\"hello\"}")))
                .isFalse();
        assertThatThrownBy(() -> request(REQUEST.replace("\"custom\"", "\"web_search\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void sendsOriginalValidatedDeclarationsAndValidatesNativeToolOutputOverHttp() throws Exception {
        var seen = new AtomicReference<ObjectNode>();
        var reply = new AtomicReference<>(envelope("completed")
                .set("output", JSON.createArrayNode().add(custom("exact query")).add(function("{}"))));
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
            var validated = request(REQUEST);
            var nativeRequest = validated.bridgeTools().nativeRequest(validated);
            var target = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var model = new LlmRegistry.Model("model", "team", "lite", "provider", "gpt-5.4", true, 0);
            var response = adapter.respond(
                    nativeRequest,
                    model,
                    target,
                    "fixture",
                    RequestAbortSignal.NONE,
                    new LlmUsageStore.Key("lite-test", 1),
                    "caller",
                    adapter.deadline(),
                    OpenAiResponses.NativeIds.UNCHANGED);
            assertThat(response.status()).isEqualTo(200);
            var output = JSON.readTree(response.body()).path("output");
            assertThat(output.path(0).path("input").textValue()).isEqualTo("exact query");
            assertThat(output.path(0).path("namespace").textValue()).isEqualTo("workspace");
            assertThat(output.path(0).has("status")).isFalse();
            assertThat(output.path(1).path("name").textValue()).isEqualTo("read_file");
            assertThat(seen.get().path("input"))
                    .isEqualTo(JSON.readTree(REQUEST).path("input"));
            assertThat(seen.get().path("model").textValue()).isEqualTo("gpt-5.4");
            assertThat(seen.get().path("store").booleanValue()).isFalse();
            assertThat(seen.get().has("tools")).isFalse();
            assertThat(seen.get().toString()).doesNotContain("local-client-id", "workspace__find_text");

            reply.set(envelope("completed")
                    .set(
                            "output",
                            JSON.createArrayNode().add(custom("exact query").put("namespace", "forged"))));
            assertThatThrownBy(() -> adapter.respond(
                            nativeRequest,
                            model,
                            target,
                            "fixture",
                            RequestAbortSignal.NONE,
                            new LlmUsageStore.Key("lite-bad", 1),
                            "caller",
                            adapter.deadline(),
                            OpenAiResponses.NativeIds.UNCHANGED))
                    .isInstanceOf(OpenAiApi.Failure.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void correlatesNativeCustomStreamEventsAcrossTheItemAndResponseBoundaries() {
        var request = request(REQUEST);
        var nativeRequest = request.bridgeTools().nativeRequest(request);
        var stream = new OpenAiResponseEvents("lite", nativeRequest, null);
        stream.projectNode(event("response.created", 0).set("response", envelope("in_progress")));
        stream.projectNode(
                event("response.output_item.added", 1).put("output_index", 0).set("item", custom("")));
        var delta = event("response.custom_tool_call_input.delta", 2)
                .put("output_index", 0)
                .put("item_id", "ct_first")
                .put("delta", "exact ");
        assertThat(asText(stream.projectNode(delta))).contains("response.custom_tool_call_input.delta", "exact ");
        stream.projectNode(event("response.custom_tool_call_input.delta", 3)
                .put("output_index", 0)
                .put("item_id", "ct_first")
                .put("delta", "query"));
        var done = event("response.custom_tool_call_input.done", 4)
                .put("output_index", 0)
                .put("item_id", "ct_first")
                .put("input", "exact query");
        stream.projectNode(done);
        stream.projectNode(
                event("response.output_item.done", 5).put("output_index", 0).set("item", custom("exact query")));
        var response =
                envelope("completed").set("output", JSON.createArrayNode().add(custom("exact query")));
        assertThat(asText(stream.projectNode(event("response.completed", 6).set("response", response))))
                .contains("response.completed", "\"namespace\":\"workspace\"", "\"input\":\"exact query\"");

        var rejected = new OpenAiResponseEvents("lite", nativeRequest, null);
        rejected.projectNode(event("response.created", 0).set("response", envelope("in_progress")));
        rejected.projectNode(
                event("response.output_item.added", 1).put("output_index", 0).set("item", custom("")));
        rejected.projectNode(delta);
        assertThatThrownBy(() -> rejected.projectNode(done.deepCopy().put("item_id", "ct_other")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    private static ObjectNode envelope(String state) {
        return JSON.createObjectNode()
                .put("object", "response")
                .put("id", "resp_lite")
                .put("created_at", 1)
                .put("model", "gpt-5.4")
                .put("status", state)
                .set("output", JSON.createArrayNode());
    }

    private static ObjectNode event(String type, int sequence) {
        return JSON.createObjectNode().put("type", type).put("sequence_number", sequence);
    }

    private static ObjectNode custom(String input) {
        return JSON.createObjectNode()
                .put("id", "ct_first")
                .put("type", "custom_tool_call")
                .put("call_id", "call_custom")
                .put("name", "find_text")
                .put("namespace", "workspace")
                .put("input", input);
    }

    private static ObjectNode function(String arguments) {
        return JSON.createObjectNode()
                .put("id", "fc_second")
                .put("type", "function_call")
                .put("call_id", "call_function")
                .put("name", "read_file")
                .put("namespace", "workspace")
                .put("arguments", arguments);
    }

    private static OpenAiResponses.Request request(String json) {
        return OpenAiResponses.request(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String asText(byte[] value) {
        return new String(value, StandardCharsets.UTF_8);
    }
}
