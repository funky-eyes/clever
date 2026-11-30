package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpUpstreamProtocolObservabilityTest {

    @Test
    void malformedHttp200IsAnUpstreamErrorMetricAndErrorSpan() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                byte[] response = "{\"not\":\"json-rpc\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
            List<SpanData> spans = new ArrayList<>();
            TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    metrics,
                    tracer);
            GatewayRecord gateway = new GatewayRecord(
                    "g1",
                    "gateway",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                    "streamable-http",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);

            assertThatThrownBy(() -> client.invoke(gateway, "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("invalid JSON-RPC envelope");

            String prometheus = metrics.prometheus();
            assertThat(prometheus)
                    .contains(
                            "clever_upstream_mcp_requests_total{method=\"tools/list\",status_class=\"2xx\",outcome=\"upstream_error\"} 1");
            assertThat(prometheus)
                    .doesNotContain(
                            "clever_upstream_mcp_requests_total{method=\"tools/list\",status_class=\"2xx\",outcome=\"success\"}");

            assertThat(spans).hasSize(1);
            SpanData span = spans.getFirst();
            assertThat(span.error()).isTrue();
            assertThat(span.attributes()).containsEntry("http.response.status_code", 200L);
            assertThat(span.events()).hasSize(1);
            assertThat(span.events().getFirst().name()).isEqualTo("exception");
            assertThat(span.events().getFirst().attributes())
                    .containsEntry("exception.type", McpServiceException.class.getName());
        } finally {
            server.stop(0);
        }
    }
}
