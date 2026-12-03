package icu.funkye.clever.benchmark;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BenchmarkApplicationTest {
    @LocalServerPort
    private int port;

    @Test
    void modernMcpListsAndInvokesAllToolsOnVirtualThreads() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            String list = request(client, "tools/list", null, "{}");
            for (String name : List.of("immediate", "sleep_1ms", "sleep_5ms", "sleep_10ms")) {
                assertThat(list).contains("\"name\":\"" + name + "\"");
                String call = request(client, "tools/call", name, "{\"name\":\"" + name + "\",\"arguments\":{}}");
                assertThat(call)
                        .contains("\"resultType\":\"complete\"")
                        .contains("\"isError\":false")
                        .contains("\"text\":\"ok\"");
            }
            var counts = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/benchmark/invocations"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(counts.statusCode()).isEqualTo(200);
            for (String name : List.of("immediate", "sleep_1ms", "sleep_5ms", "sleep_10ms")) {
                assertThat(counts.body()).contains("\"" + name + "\":1");
            }
            var durations = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/benchmark/tool-duration-nanos"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(durations.statusCode()).isEqualTo(200);
            for (String name : List.of("immediate", "sleep_1ms", "sleep_5ms", "sleep_10ms")) {
                assertThat(durations.body()).contains("\"" + name + "\":");
            }
            var dispatch = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/benchmark/http-dispatch"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(dispatch.statusCode()).isEqualTo(200);
            assertThat(dispatch.body()).contains("\"count\":5", "\"duration_nanos\":", "\"async_started\":");
        }
    }

    @Test
    void exposesPrometheusJvmMemoryAndBufferPoolMetrics() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/prometheus"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("content-type").orElse("")).contains("text/plain");
            // GC pause timers are registered only after a GC notification, which may not occur during startup.
            assertThat(response.body())
                    .contains("jvm_memory_used_bytes")
                    .contains("jvm_memory_committed_bytes")
                    .contains("jvm_buffer_memory_used_bytes");
        }
    }

    @Test
    void toolsRejectPlatformThreadsAndWaitAtLeastTheRequestedDuration() throws Exception {
        var tools = new BenchmarkTools();
        assertThatThrownBy(tools::immediate).isInstanceOf(IllegalStateException.class);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls =
                    List.<java.util.concurrent.Callable<String>>of(tools::sleep1ms, tools::sleep5ms, tools::sleep10ms);
            int[] waits = {1, 5, 10};
            for (int i = 0; i < waits.length; i++) {
                final int expectedMillis = waits[i];
                var call = calls.get(i);
                assertThat(executor.submit(() -> {
                                    long start = System.nanoTime();
                                    assertThat(call.call()).isEqualTo("ok");
                                    return System.nanoTime() - start;
                                })
                                .get())
                        .isGreaterThanOrEqualTo(
                                Duration.ofMillis(expectedMillis).toNanos());
            }
            assertThat(tools.toolDurationNanos().get("sleep_10ms"))
                    .isGreaterThanOrEqualTo(Duration.ofMillis(10).toNanos());
        }
    }

    private String request(HttpClient client, String method, String name, String rawParams) throws Exception {
        String params = rawParams.substring(0, rawParams.length() - 1)
                + ("{}".equals(rawParams) ? "" : ",")
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                + "\"io.modelcontextprotocol/clientInfo\":{\"name\":\"benchmark-test\",\"version\":\"1\"},"
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}";
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"" + method + "\",\"params\":" + params + "}";
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", "2026-07-28")
                .header("Mcp-Method", method)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (name != null) builder.header("Mcp-Name", name);
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"id\":\"1\"");
        return response.body();
    }
}
