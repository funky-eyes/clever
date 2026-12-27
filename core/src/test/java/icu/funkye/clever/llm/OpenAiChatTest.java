package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class OpenAiChatTest {
    private static final String REQUEST =
            """
            {"model":"chat","messages":[{"role":"system","content":"Use Unicode"},{"role":"user","content":"你好"}]}
            """;
    private static final String REPLY =
            """
            {"object":"chat.completion","id":"r1","created":123,"model":"private-model",
             "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"答え"}}],
             "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3},"vendor":"internal"}
            """;
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("id", "team", "chat", "provider", "private-model", true, 0);

    @Test
    void rejectsMalformedOrUnsupportedInputs() {
        for (String field : List.of(
                "\"stream_options\":{}",
                "\"stream\":true,\"stream_options\":{\"include_usage\":3}",
                "\"stream\":null",
                "\"n\":5",
                "\"n\":0",
                "\"tools\":[]",
                "\"temperature\":2.1",
                "\"temperature\":\"1\"",
                "\"top_p\":-0.1",
                "\"max_tokens\":1.5",
                "\"max_tokens\":0",
                "\"max_completion_tokens\":2147483648",
                "\"max_tokens\":1,\"max_completion_tokens\":2",
                "\"stop\":[]",
                "\"stop\":[\"a\",null]",
                "\"frequency_penalty\":3",
                "\"presence_penalty\":-3",
                "\"messages\": []")) {
            badRequest(REQUEST.trim().replaceFirst("\\{", "{" + field + ","));
        }
        for (String value : List.of(
                "null",
                "[]",
                "{}",
                "",
                REQUEST + REQUEST,
                REQUEST.replace("user", "tool"),
                REQUEST.replace("\"你好\"", "[{}]"),
                REQUEST.replace("\"role\":\"user\"", "\"name\":\"x\",\"role\":\"user\""))) badRequest(value);
        byte[] invalid = REQUEST.getBytes(StandardCharsets.UTF_8);
        invalid[invalid.length - 6] = (byte) 0xff;
        assertThatThrownBy(() -> OpenAiChatJson.request(invalid)).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> OpenAiChatJson.request(REQUEST.getBytes(StandardCharsets.UTF_16LE)))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void forcesAnExplicitGatewayOptInForContinuousUsageAndRejectsInvalidOperatorValues() throws Exception {
        String key = "CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS";
        var request =
                """
                {"model":"plain","stream":true,"messages":[{"role":"user","content":"hello"}],
                 "stream_options":{"continuous_usage_stats":true,"include_usage":true}}
                """;
        badRequest(request);
        try (var transport = new icu.funkye.clever.upstream.ApacheLlmTransport(1, java.time.Duration.ofSeconds(3))) {
            for (String invalid : List.of("", "1", " enabled ", "TRUE", "private-value")) {
                assertThatThrownBy(() -> {
                            try (var adapter = new OpenAiChatAdapter(
                                    transport,
                                    java.time.Duration.ofSeconds(3),
                                    8192,
                                    8192,
                                    icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                                    null,
                                    new AzureOpenAi(transport),
                                    java.util.Map.of(key, invalid))) {
                                assertThat(adapter.usageStore()).isNull();
                            }
                        })
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(key + " must be true or false")
                        .hasNoCause();
            }
        }
    }

    private static void badRequest(String text) {
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(text))).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void treatsOnlyNullLegacyFunctionFieldsAsAbsent() {
        var body = OpenAiChatJson.request(
                bytes(
                        """
                {"model":"chat","functions":null,"function_call":null,
                 "messages":[{"role":"user","content":"hi"},
                  {"role":"assistant","content":"hello","function_call":null,"tool_calls":null}]}
                """));
        assertThat(body.has("functions")).isFalse();
        assertThat(body.has("function_call")).isFalse();
        assertThat(body.at("/messages/1/function_call").isMissingNode()).isTrue();
        assertThat(body.at("/messages/1/content").textValue()).isEqualTo("hello");
        for (String field : List.of("functions", "function_call")) {
            var single = OpenAiChatJson.request(bytes(REQUEST.trim().replaceFirst("\\{", "{\"" + field + "\":null,")));
            assertThat(single.has(field)).isFalse();
        }
        var modern = OpenAiChatJson.request(
                bytes(
                        """
                {"model":"chat","messages":[{"role":"assistant","content":null,"function_call":null,
                 "tool_calls":[{"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]},
                 {"role":"tool","tool_call_id":"call_1","content":"done"}]}
                """));
        assertThat(modern.at("/messages/0/tool_calls/0/function/name").textValue())
                .isEqualTo("lookup");
        assertThat(modern.at("/messages/0/function_call").isMissingNode()).isTrue();
        for (String field : List.of(
                "\"functions\":[]",
                "\"functions\":{}",
                "\"function_call\":\"auto\"",
                "\"function_call\":false",
                "\"function_call\":{}")) {
            badRequest(REQUEST.trim().replaceFirst("\\{", "{" + field + ","));
        }
        badRequest(
                """
                {"model":"chat","messages":[{"role":"assistant","content":"hello",
                 "function_call":{"name":"lookup","arguments":"{}"}}]}
                """);
        badRequest(
                """
                {"model":"chat","messages":[{"role":"user","content":"hello","function_call":null}]}
                """);
        badRequest("{\"model\":\"chat\",\"messages\":[null]}");
        badRequest("{\"model\":\"chat\",\"functions\":null,\"functions\":null,\"messages\":[]}");
    }

    @Test
    void metersSeparateReasoningOnlyWhenConfirmedByTheUpstreamTotal() {
        var reply = OpenAiChatJson.object(bytes(REPLY));
        var usage = reply.withObjectProperty("usage")
                .put("prompt_tokens", 100)
                .put("completion_tokens", 20)
                .put("total_tokens", 150);
        var details = usage.putObject("completion_tokens_details").put("reasoning_tokens", 30);
        var wire = OpenAiChatJson.response(reply, "chat", OpenAiTools.Selection.NONE)
                .path("usage");
        assertThat(wire.path("completion_tokens").longValue()).isEqualTo(20);
        assertThat(OpenAiChatJson.reported(wire)).isEqualTo(new LlmUsageStore.Counts(100, 50, null, 150));
        assertThat(wire.at("/completion_tokens_details/reasoning_tokens").longValue())
                .isEqualTo(30);
        usage.put("total_tokens", 120);
        var excessive = OpenAiChatJson.response(reply, "chat", OpenAiTools.Selection.NONE)
                .path("usage");
        assertThat(excessive.has("completion_tokens_details")).isFalse();
        assertThat(OpenAiChatJson.reported(excessive).output()).isEqualTo(20);
        usage.put("total_tokens", 150);
        usage.put("completion_tokens", 50);
        assertThat(OpenAiChatJson.reported(usage).output()).isEqualTo(50);
        usage.put("completion_tokens", 40);
        assertThat(OpenAiChatJson.reported(usage).output()).isEqualTo(40);
        details.put("reasoning_tokens", 10);
        assertThat(OpenAiChatJson.reported(usage).output()).isEqualTo(50);
        details.put("reasoning_tokens", "10");
        assertThat(OpenAiChatJson.reported(usage).output()).isEqualTo(40);
        usage.put("prompt_tokens", Long.MAX_VALUE)
                .put("completion_tokens", Long.MAX_VALUE)
                .put("total_tokens", 1);
        details.put("reasoning_tokens", 3);
        assertThat(OpenAiChatJson.reported(usage).output()).isEqualTo(Long.MAX_VALUE);
        usage.put("prompt_tokens", 0)
                .put("completion_tokens", Long.MAX_VALUE - 3)
                .put("total_tokens", Long.MAX_VALUE);
        assertThat(OpenAiChatJson.reported(usage).output()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void validatesProviderShapeAndProjectsThePublicAlias() {
        var projected = OpenAiChatJson.response(bytes(REPLY), "chat", OpenAiTools.Selection.NONE);
        assertThat(projected.path("model").textValue()).isEqualTo("chat");
        assertThat(projected.toString()).contains("答え").doesNotContain("private-model", "vendor");
        for (String bad : List.of(
                REPLY + REPLY,
                REPLY.replace("chat.completion", "chat.completion.chunk"),
                REPLY.replace("\"role\":\"assistant\"", "\"role\":\"tool\""),
                REPLY.replace("\"index\":0", "\"index\":1"),
                REPLY.replace("\"id\":\"r1\"", "\"id\":\"r1\",\"id\":42"),
                REPLY.replace("\"total_tokens\":3", "\"total_tokens\":-1"),
                // A valid completion that also carries a top-level error member is not a successful reply.
                REPLY.replaceFirst("\\{", "{\"error\":{\"message\":\"private-error\"},"),
                REPLY.replaceFirst("\\{", "{\"error\":null,"),
                REPLY.replace("\"答え\"", "null"),
                REPLY.replace("\"答え\"", "\"x\",\"tool_calls\":[]"),
                REPLY.replace("\"stop\"", "\"tool_calls\""))) {
            assertThatThrownBy(() -> OpenAiChatJson.response(bytes(bad), "chat", OpenAiTools.Selection.NONE))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsUndercountedChatUsage() {
        // A total below prompt + completion cannot be reconciled with the reported counts.
        for (String total : List.of("0", "2")) {
            assertThatThrownBy(() -> OpenAiChatJson.response(
                            bytes(REPLY.replace("\"total_tokens\":3", "\"total_tokens\":" + total)),
                            "chat",
                            OpenAiTools.Selection.NONE))
                    .as("total %s", total)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        // prompt + completion overflows a signed 64-bit sum; the total must not hide that.
        var overflowing = OpenAiChatJson.object(bytes(REPLY));
        overflowing
                .withObjectProperty("usage")
                .put("prompt_tokens", Long.MAX_VALUE)
                .put("completion_tokens", 1)
                .put("total_tokens", Long.MAX_VALUE);
        assertThatThrownBy(() -> OpenAiChatJson.response(overflowing, "chat", OpenAiTools.Selection.NONE))
                .isInstanceOf(OpenAiApi.Failure.class);
        // A total above prompt + completion is compatible with separately reported reasoning.
        var accepted = OpenAiChatJson.response(
                bytes(REPLY.replace("\"total_tokens\":3", "\"total_tokens\":5")), "chat", OpenAiTools.Selection.NONE);
        assertThat(accepted.at("/usage/total_tokens").longValue()).isEqualTo(5);
    }

    @Test
    void preservesAllBufferedChoicesAndRejectsDuplicateOrMissingIndices() throws Exception {
        var seen = new AtomicReference<ObjectNode>();
        var providerResponse = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                seen.set(OpenAiChatJson.object(exchange.getRequestBody().readAllBytes()));
                byte[] response = bytes(providerResponse.get());
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var adapter = new OpenAiChatAdapter(http, Duration.ofSeconds(3), 4096, 4096)) {
            var request = OpenAiChatJson.request(bytes(REQUEST.replace("{\"model\"", "{\"n\":2,\"model\"")));
            var reply = OpenAiChatJson.object(bytes(REPLY));
            var choices = reply.withArrayProperty("choices");
            var second = ((ObjectNode) choices.get(0)).deepCopy().put("index", 1);
            second.withObjectProperty("message").put("content", "second");
            choices.insert(0, second);
            providerResponse.set(reply.toString());
            var base = base(server, "/v1/");
            var outcome = adapter.complete(request, MODEL, base, "managed-key", RequestAbortSignal.NONE);
            assertThat(outcome.status()).isEqualTo(200);
            assertThat(seen.get().path("n").intValue()).isEqualTo(2);
            var body = OpenAiChatJson.object(outcome.body());
            assertThat(body.at("/choices/0/message/content").stringValue(null)).isEqualTo("答え");
            assertThat(body.at("/choices/1/message/content").stringValue(null)).isEqualTo("second");
            assertThat(body.at("/usage/total_tokens").longValue()).isEqualTo(3);
            second.put("index", 0);
            providerResponse.set(reply.toString());
            assertThatThrownBy(() -> adapter.complete(request, MODEL, base, "managed-key", RequestAbortSignal.NONE))
                    .isInstanceOf(OpenAiApi.Failure.class);
            providerResponse.set(REPLY);
            assertThatThrownBy(() -> adapter.complete(request, MODEL, base, "managed-key", RequestAbortSignal.NONE))
                    .isInstanceOf(OpenAiApi.Failure.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesConfiguredBasePathAndSendsOnlyProviderCredential() throws Exception {
        var seen = new CompletableFuture<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/vendor/v1/chat/completions", exchange -> {
            try (exchange) {
                seen.complete(exchange.getRequestMethod() + " "
                        + exchange.getRequestHeaders().get("Authorization") + " "
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes(REPLY).length);
                exchange.getResponseBody().write(bytes(REPLY));
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(3))) {
            var adapter = new OpenAiChatAdapter(http, Duration.ofSeconds(3), 4096, 4096);
            var res = adapter.complete(
                    body(), MODEL, base(server, "/vendor/v1/"), "managed-key", RequestAbortSignal.NONE);
            assertThat(res.status()).isEqualTo(200);
            assertThat(seen.get(1, TimeUnit.SECONDS)).contains("POST [Bearer managed-key]", "private-model", "你好");
            assertThat(new String(res.body(), StandardCharsets.UTF_8))
                    .contains("chat", "答え")
                    .doesNotContain("private-model");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tlsHandshakeTimeoutRemainsEligibleForFailoverInBothResponseModes() throws Exception {
        try (var client = new ApacheLlmTransport(1, Duration.ofMillis(400));
                var adapter = new OpenAiChatAdapter(client, Duration.ofSeconds(5), 4096, 4096)) {
            for (boolean stream : new boolean[] {false, true}) {
                var hello = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                        var worker = Executors.newVirtualThreadPerTaskExecutor()) {
                    var peer = worker.submit(() -> {
                        try (var socket = server.accept()) {
                            socket.setSoTimeout(3000);
                            if (socket.getInputStream().read() >= 0) hello.countDown();
                            release.await(5, TimeUnit.SECONDS);
                            return null;
                        }
                    });
                    try {
                        var request = body().put("stream", stream);
                        var endpoint = URI.create("https://127.0.0.1:" + server.getLocalPort());
                        assertThatThrownBy(() ->
                                        adapter.complete(request, MODEL, endpoint, "key", RequestAbortSignal.NONE))
                                .isExactlyInstanceOf(HttpConnectTimeoutException.class)
                                .satisfies(error ->
                                        assertThat(OpenAiApi.safeToRetry(error)).isTrue());
                        assertThat(hello.getCount()).isZero();
                    } finally {
                        release.countDown();
                        if (!peer.isDone() && hello.getCount() != 0) server.close();
                        peer.get(6, TimeUnit.SECONDS);
                    }
                }
            }
        }
    }

    @Test
    void boundsOversizeAndStalledBodiesAndCancelsDisconnectedRequests() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var dispatched = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var client = new ApacheLlmTransport(1, Duration.ofSeconds(3))) {
            server.setExecutor(workers);
            server.createContext("/", e -> {
                try (e) {
                    dispatched.incrementAndGet();
                    e.getRequestBody().readAllBytes();
                    String path = e.getRequestURI().getPath();
                    e.getResponseHeaders().set("Content-Type", "application/json");
                    if (path.startsWith("/big/")) {
                        e.sendResponseHeaders(200, 1024);
                        e.getResponseBody().write(new byte[1024]);
                    } else {
                        e.sendResponseHeaders(200, 0);
                        e.getResponseBody().write('{');
                        e.getResponseBody().flush();
                        if (path.startsWith("/abort/")) entered.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            });
            server.start();
            try {
                var bounded = new OpenAiChatAdapter(client, Duration.ofMillis(500), 4096, 300);
                assertThatThrownBy(() ->
                                bounded.complete(body(), MODEL, base(server, "/big"), "key", RequestAbortSignal.NONE))
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, e -> assertThat(e.code)
                                .isEqualTo("upstream_response_too_large"));
                assertThatThrownBy(() ->
                                bounded.complete(body(), MODEL, base(server, "/slow"), "key", RequestAbortSignal.NONE))
                        .isExactlyInstanceOf(HttpTimeoutException.class)
                        .satisfies(error ->
                                assertThat(OpenAiApi.safeToRetry(error)).isFalse());
                var stopped = new CompletableFuture<Void>();
                RequestAbortSignal signal = new RequestAbortSignal() {
                    public boolean isAborted() {
                        return stopped.isDone();
                    }

                    public CompletionStage<Void> whenAborted() {
                        return stopped;
                    }
                };
                var longDeadline = new OpenAiChatAdapter(client, Duration.ofSeconds(10), 4096, 300);
                var pending = workers.submit(
                        () -> longDeadline.complete(body(), MODEL, base(server, "/abort"), "key", signal));
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                stopped.complete(null);
                assertThatThrownBy(() -> pending.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(java.io.IOException.class);
                assertThatThrownBy(() -> longDeadline.complete(body(), MODEL, base(server, "/abort"), "key", signal))
                        .isInstanceOf(java.io.IOException.class);
                assertThat(dispatched.get()).isEqualTo(3);
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }

    private static ObjectNode body() {
        return OpenAiChatJson.request(bytes(REQUEST));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static URI base(HttpServer server, String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }
}
