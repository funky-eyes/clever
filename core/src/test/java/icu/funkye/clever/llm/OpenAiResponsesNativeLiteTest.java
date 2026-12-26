package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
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
import java.util.concurrent.atomic.AtomicInteger;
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
                "https://user@api.openai.com/v1",
                "https://api.openai.com/v1#fragment",
                "https://api.openai.com/%76%31",
                "https://[invalid")) {
            assertThat(OpenAiApi.nativeLiteTarget("openai", base, request))
                    .as(base)
                    .isFalse();
            assertThat(OpenAiApi.responsesBridge(RESPONSES_AUTO, "openai", base, LlmResponsesSurface.AUTO, request))
                    .as(base)
                    .isTrue();
        }
        assertThat(OpenAiApi.nativeLiteTarget("azure-openai", OFFICIAL, request))
                .isFalse();
        assertThat(OpenAiApi.nativeLiteTarget("openai", null, request)).isFalse();
        var search = request(REQUEST.replace(
                "\"model\":\"lite\",",
                "\"model\":\"lite\",\"tools\":[{\"type\":\"tool_search\",\"execution\":\"client\"}],"));
        assertThat(OpenAiApi.nativeLiteTarget("openai", OFFICIAL, search)).isTrue();
        assertThat(OpenAiApi.responsesBridge(RESPONSES_AUTO, "openai", OFFICIAL, LlmResponsesSurface.AUTO, search))
                .isFalse();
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
    void retainsNativeNamedChoicesButKeepsBridgeOnlyChoicesOnTheBridge() {
        var body = requestBody();
        body.putArray("tools").addObject().put("type", "function").put("name", "plan");
        var choice = body.putObject("tool_choice");
        for (String type : List.of("function", "custom")) {
            String name = "function".equals(type) ? "read_file" : "find_text";
            choice.put("type", type).put("name", name).put("namespace", "workspace");
            var request = request(body.toString());
            assertThat(request.body().at("/tool_choice/name").textValue()).isEqualTo("workspace__" + name);
            var nativeRequest = request.bridgeTools().nativeRequest(request);
            assertThat(nativeRequest.body().path("tool_choice")).isEqualTo(choice);
            assertThat(nativeRequest.body().path("tools")).isEqualTo(body.path("tools"));
            assertThat(nativeRequest.tools().required()).isTrue();
            assertThat(nativeRequest.tools().names()).containsExactly("workspace__" + name);
        }
        body.putObject("tool_choice").put("type", "any");
        var any = request(body.toString());
        assertThat(any.body().path("tool_choice").textValue()).isEqualTo("required");
        assertThat(any.bridgeTools().canUseNative()).isFalse();
        assertThatThrownBy(() -> any.bridgeTools().nativeRequest(any)).isInstanceOf(OpenAiApi.Failure.class);

        for (String type : List.of("tool", "function")) {
            body.putObject("tool_choice")
                    .put("type", type)
                    .put("namespace", "workspace")
                    .put("name", "find_text");
            var normalized = request(body.toString());
            assertThat(normalized.body().at("/tool_choice/name").textValue()).isEqualTo("workspace__find_text");
            assertThat(normalized.bridgeTools().canUseNative()).isFalse();
        }
        for (String invalid : List.of(
                "{\"type\":\"custom\",\"namespace\":\"workspace\",\"name\":\"read_file\"}",
                "{\"type\":\"function\",\"name\":\"missing\"}",
                "{\"type\":\"foreign\",\"name\":\"plan\"}",
                "{\"type\":\"function\",\"name\":\"plan\",\"unexpected\":true}")) {
            body.set("tool_choice", JSON.readTree(invalid));
            assertThatThrownBy(() -> request(body.toString()))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(400);
                        assertThat(failure.param).isEqualTo("tool_choice");
                    });
        }
    }

    @Test
    void replaysVerifiedHistoryWithOriginalCallIdsAndRejectsForeignResults() {
        var body = requestBody();
        var input = body.withArrayProperty("input");
        var function = function("{\"path\":\"notes\"}").put("status", "completed");
        input.add(function);
        input.addObject()
                .put("type", "function_call_output")
                .put("call_id", "call_function")
                .put("output", "notes");
        var custom = custom("find two words");
        input.add(custom);
        var result = input.addObject()
                .put("type", "custom_tool_call_output")
                .put("call_id", "call_custom")
                .put("output", "one match");
        var parsed = request(body.toString());
        assertThat(parsed.body().at("/input/1/name").textValue()).isEqualTo("workspace__read_file");
        assertThat(parsed.body().at("/input/3/arguments").textValue()).isEqualTo("{\"content\":\"find two words\"}");
        assertThat(parsed.bridgeTools().nativeRequest(parsed).body().path("input"))
                .isEqualTo(input);

        result.putObject("output").put("matched", true);
        var bridgeOnly = request(body.toString());
        assertThat(bridgeOnly.bridgeTools().canUseNative()).isFalse();
        assertThat(bridgeOnly.body().at("/input/4/output").textValue()).isEqualTo("{\"matched\":true}");
        result.put("output", "one match");
        custom.put("status", "completed");
        assertThat(request(body.toString()).bridgeTools().canUseNative()).isFalse();
        custom.remove("status");
        result.put("call_id", "call_function");
        assertThatThrownBy(() -> request(body.toString()))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.param)
                        .isEqualTo("input"));
        result.put("call_id", "call_custom");
        function.putObject("arguments").put("path", "notes");
        assertThatThrownBy(() -> request(body.toString())).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void keepsProviderUnsupportedGrammarAndDeferredDeclarationsOnTheBridge() {
        var body = requestBody();
        var tool = (ObjectNode) body.at("/input/0/tools/0/tools/1");
        var format = (ObjectNode) tool.path("format");
        format.put("syntax", "custom-syntax");
        var bridge = request(body.toString());
        assertThat(bridge.bridgeTools().canUseNative()).isFalse();
        assertThat(bridge.body().at("/tools/1/description").textValue()).contains("```custom-syntax");
        format.put("syntax", "regex").put("definition", ".*");
        assertThat(request(body.toString()).bridgeTools().canUseNative()).isTrue();
        tool.put("defer_loading", true);
        assertThat(request(body.toString()).bridgeTools().canUseNative()).isFalse();
        tool.remove("defer_loading");
        body.withArrayProperty("input")
                .set(
                        1,
                        JSON.readTree(
                                """
                {"role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,AAE="}]}
                """));
        assertThat(request(body.toString()).bridgeTools().canUseNative()).isFalse();
    }

    @Test
    void sendsOriginalValidatedDeclarationsAndValidatesNativeToolOutputOverHttp() throws Exception {
        var seen = new AtomicReference<ObjectNode>();
        var calls = new AtomicInteger();
        var completed = envelope("completed").putNull("error");
        completed.set(
                "output", JSON.createArrayNode().add(custom("exact query")).add(function("{}")));
        var reply = new AtomicReference<>(completed);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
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

            var mixed = completed.deepCopy();
            mixed.putObject("error").put("code", "server_error").put("message", "private-lite-error");
            reply.set(mixed);
            assertThatThrownBy(() -> adapter.respond(
                            nativeRequest,
                            model,
                            target,
                            "fixture",
                            RequestAbortSignal.NONE,
                            new LlmUsageStore.Key("lite-error", 1),
                            "caller",
                            adapter.deadline(),
                            OpenAiResponses.NativeIds.UNCHANGED))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(502);
                        assertThat(failure.code).isEqualTo("upstream_error");
                        assertThat(failure.getMessage()).doesNotContain("private-lite-error");
                    });
            assertThat(calls).hasValue(3);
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

    @Test
    void acceptsOnlyDeclaredNativeCallsAndSupportedCallerMetadata() {
        var body = requestBody();
        body.putArray("tools").addObject().put("type", "function").put("name", "plan");
        body.putObject("tool_choice").put("type", "function").put("name", "plan");
        var input = request(body.toString());
        var nativeRequest = input.bridgeTools().nativeRequest(input);
        var asPlan = function("{}").put("name", "plan").put("async", false);
        asPlan.remove("namespace");
        asPlan.putObject("caller").put("type", "direct");
        var output = OpenAiResponses.response(
                replyWith("completed", asPlan).toString().getBytes(StandardCharsets.UTF_8), "lite", nativeRequest);
        var selected = output.body().path("output").path(0);
        assertThat(selected.path("name").textValue()).isEqualTo("plan");
        assertThat(selected.path("status").textValue()).isEqualTo("completed");
        assertThat(selected.has("namespace")).isFalse();
        assertThat(selected.has("caller")).isFalse();
        assertThat(selected.has("async")).isFalse();
        assertThat(output.body().path("tool_choice")).isEqualTo(body.path("tool_choice"));

        var foreignCaller = asPlan.deepCopy();
        foreignCaller.putObject("caller").put("type", "function").put("tool_id", "outer");
        var unknownNamespace = asPlan.deepCopy().put("namespace", "bad scope");
        var wrongKind = custom("{}").put("name", "plan");
        wrongKind.remove("namespace");
        for (var invalid : List.of(
                asPlan.deepCopy().put("async", true),
                asPlan.deepCopy().put("async", "false"),
                asPlan.deepCopy().put("name", "bad name"),
                unknownNamespace,
                foreignCaller,
                wrongKind,
                asPlan.deepCopy().putNull("status"),
                asPlan.deepCopy().put("status", "unexpected"),
                asPlan.deepCopy().putNull("arguments"),
                asPlan.deepCopy().put("call_id", "unsafe/id"),
                asPlan.deepCopy().put("arguments", "x".repeat(OpenAiResponses.MAX_ARGUMENT_CHARS + 1)),
                function("{}"))) {
            assertThatThrownBy(() -> OpenAiResponses.response(
                            replyWith("completed", invalid).toString().getBytes(StandardCharsets.UTF_8),
                            "lite",
                            nativeRequest))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(502));
        }
        assertThatThrownBy(() -> OpenAiResponses.response(
                        envelope("completed").toString().getBytes(StandardCharsets.UTF_8), "lite", nativeRequest))
                .isInstanceOf(OpenAiApi.Failure.class);
        var partial = replyWith("incomplete", asPlan.deepCopy().put("status", "incomplete"));
        partial.putObject("incomplete_details").put("reason", "content_filter");
        assertThat(OpenAiResponses.response(partial.toString().getBytes(StandardCharsets.UTF_8), "lite", nativeRequest)
                        .body()
                        .at("/incomplete_details/reason")
                        .textValue())
                .isEqualTo("content_filter");
    }

    @Test
    void correlatesPartialCustomToolContentWhenTheProviderStopsWithoutAnInputDoneEvent() {
        var source = request(REQUEST);
        var nativeRequest = source.bridgeTools().nativeRequest(source);
        var stream = activeCustomCall(nativeRequest);
        var item = custom("partial").put("status", "incomplete");
        stream.projectNode(
                event("response.output_item.done", 3).put("output_index", 0).set("item", item));
        var partial = replyWith("incomplete", item);
        partial.putObject("incomplete_details").put("reason", "max_output_tokens");
        var frame = stream.projectNode(event("response.incomplete", 4).set("response", partial));
        assertThat(asText(frame)).contains("response.incomplete", "\"input\":\"partial\"", "max_output_tokens");
        assertThatThrownBy(() -> stream.projectNode(event("response.in_progress", 5)))
                .isInstanceOf(OpenAiApi.Failure.class);

        var mismatched = activeCustomCall(nativeRequest);
        assertThatThrownBy(() -> mismatched.projectNode(event("response.output_item.done", 3)
                        .put("output_index", 0)
                        .set("item", item.deepCopy().put("input", "different"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        var truncated = activeCustomCall(nativeRequest);
        assertThatThrownBy(() -> truncated.projectNode(event("response.output_item.done", 3)
                        .put("output_index", 0)
                        .set("item", custom("partial"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        var forged = activeCustomCall(nativeRequest);
        forged.projectNode(
                event("response.output_item.done", 3).put("output_index", 0).set("item", item));
        var terminal = replyWith("incomplete", item.deepCopy().put("input", "different"));
        terminal.putObject("incomplete_details").put("reason", "max_output_tokens");
        assertThatThrownBy(
                        () -> forged.projectNode(event("response.incomplete", 4).set("response", terminal)))
                .isInstanceOf(OpenAiApi.Failure.class);

        var unnamed = activeCustomCall(nativeRequest);
        var done = itemEvent("response.custom_tool_call_input.done", 3, 0, "ct_first")
                .put("input", "partial");
        assertThatThrownBy(() -> unnamed.projectNode(done.deepCopy().put("name", "read_file")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> unnamed.projectNode(done.deepCopy().put("namespace", "foreign")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> unnamed.projectNode(done.deepCopy().put("namespace", true)))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(asText(unnamed.projectNode(done.put("name", "find_text").put("namespace", "workspace"))))
                .contains("response.custom_tool_call_input.done", "partial");
    }

    @Test
    void relaysModernNativeFunctionEventsOverHttpAndSanitizesUnknownEvents() throws Exception {
        var source = request(requestBody().put("stream", true).toString());
        var nativeRequest = source.bridgeTools().nativeRequest(source);
        String arguments = "{\"path\":\"指南\"}";
        var completed = replyWith("completed", function(arguments));
        completed
                .putObject("usage")
                .put("input_tokens", 7)
                .put("output_tokens", 5)
                .put("total_tokens", 12);
        var prefix = List.of(
                event("response.created", 0).set("response", envelope("in_progress")),
                event("response.in_progress", 1).set("response", envelope("in_progress")),
                event("response.output_item.added", 2).put("output_index", 0).set("item", function("")),
                itemEvent("response.function_call_arguments.delta", 3, 0, "fc_second")
                        .put("delta", arguments),
                itemEvent("response.function_call_arguments.done", 4, 0, "fc_second")
                        .put("name", "read_file")
                        .put("namespace", "workspace")
                        .put("arguments", arguments),
                event("response.output_item.done", 5).put("output_index", 0).set("item", function(arguments)));
        var calls = new AtomicInteger();
        var terminal = event("response.completed", 6).putNull("error").set("response", completed.putNull("error"));
        var providerReply = new AtomicReference<>(sse(prefix, terminal));
        var observed = new AtomicReference<ObjectNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                observed.set(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                var wire = providerReply.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, wire.length);
                exchange.getResponseBody().write(wire);
            }
        });
        server.start();
        var timeout = Duration.ofSeconds(5);
        try (var transport = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536)) {
            var target = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var valid = stream(adapter, nativeRequest, target);
            var frames =
                    valid.lines().filter(line -> line.startsWith("event: ")).toList();
            assertThat(frames)
                    .containsExactly(
                            "event: response.created",
                            "event: response.in_progress",
                            "event: response.output_item.added",
                            "event: response.function_call_arguments.delta",
                            "event: response.function_call_arguments.done",
                            "event: response.output_item.done",
                            "event: response.completed");
            assertThat(valid)
                    .contains("指南", "\"model\":\"lite\"", "\"total_tokens\":12")
                    .doesNotContain("workspace__read_file", "event: error");
            assertThat(observed.get().path("input")).isEqualTo(requestBody().path("input"));
            assertThat(observed.get().path("stream").booleanValue()).isTrue();

            providerReply.set(
                    sse(prefix.subList(0, 3), event("response.unsupported", 3).put("payload", "raw-provider-error")));
            assertThat(stream(adapter, nativeRequest, target))
                    .contains("event: error", "\"code\":\"upstream_error\"", "\"sequence_number\":3")
                    .doesNotContain("raw-provider-error", "response.unsupported", "response.completed");

            for (boolean outer : new boolean[] {false, true}) {
                var mixed = terminal.deepCopy();
                var location = outer ? mixed : mixed.withObjectProperty("response");
                location.putObject("error").put("message", "private-terminal-error");
                providerReply.set(sse(prefix, mixed));
                assertThat(stream(adapter, nativeRequest, target))
                        .contains("event: error", "\"code\":\"upstream_error\"", "\"sequence_number\":6")
                        .doesNotContain("private-terminal-error", "response.completed", "total_tokens");
            }
            assertThat(calls).hasValue(4);
        } finally {
            server.stop(0);
        }
    }

    private static String sse(List<ObjectNode> prefix, ObjectNode terminal) {
        var wire = new StringBuilder(": upstream heartbeat\r\n\r\n");
        for (var item : prefix) wire.append("data: ").append(item).append("\r\n\r\n");
        return wire.append("data: ").append(terminal).append("\r\n\r\n").toString();
    }

    private static String stream(OpenAiChatAdapter adapter, OpenAiResponses.Request request, URI target)
            throws Exception {
        var model = new LlmRegistry.Model("model", "team", "lite", "provider", "gpt-5.4", true, 0);
        var response = adapter.respond(
                request,
                model,
                target,
                "fixture",
                RequestAbortSignal.NONE,
                new LlmUsageStore.Key("lite-stream", 1),
                "caller",
                adapter.deadline(),
                OpenAiResponses.NativeIds.UNCHANGED);
        assertThat(response.status()).isEqualTo(200);
        var received = new ByteArrayOutputStream();
        response.stream().produce(new GatewayStreamSink() {
            @Override
            public void write(byte[] chunk) {
                received.writeBytes(chunk);
            }

            @Override
            public boolean isOpen() {
                return true;
            }
        });
        return received.toString(StandardCharsets.UTF_8);
    }

    private static OpenAiResponseEvents activeCustomCall(OpenAiResponses.Request request) {
        var stream = new OpenAiResponseEvents("lite", request, null);
        stream.projectNode(event("response.created", 0).set("response", envelope("in_progress")));
        stream.projectNode(
                event("response.output_item.added", 1).put("output_index", 0).set("item", custom("")));
        stream.projectNode(itemEvent("response.custom_tool_call_input.delta", 2, 0, "ct_first")
                .put("delta", "partial"));
        return stream;
    }

    private static ObjectNode itemEvent(String type, int sequence, int index, String id) {
        return event(type, sequence).put("output_index", index).put("item_id", id);
    }

    private static ObjectNode replyWith(String state, ObjectNode item) {
        return envelope(state).set("output", JSON.createArrayNode().add(item));
    }

    private static ObjectNode requestBody() {
        return (ObjectNode) JSON.readTree(REQUEST);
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
