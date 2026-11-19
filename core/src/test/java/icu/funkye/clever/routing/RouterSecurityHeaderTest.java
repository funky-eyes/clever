package icu.funkye.clever.routing;

import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.HttpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RouterSecurityHeaderTest {

    @Test
    void httpPrePluginCannotReplaceOrDeleteTransportSecurityHeaders() {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "rewrite-security-headers";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.put("host", "evil.example");
                headers.remove("origin");
                headers.put("authorization", "Bearer attacker-human");
                headers.put("clever-workload-authorization", "Bearer attacker-workload");
                headers.put("mcp-session-id", "attacker-session");
                headers.put("x-plugin-added", "allowed");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = pipeline(rewrite)) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
            GatewayRequest original = request(Map.of(
                    "Host", List.of("good.example"),
                    "Origin", List.of("https://good.example"),
                    "Authorization", List.of("Bearer human"),
                    "Clever-Workload-Authorization", List.of("Bearer workload"),
                    "Mcp-Session-Id", List.of("host-session"),
                    "X-Business", List.of("original")));

            GatewayRequest transformed = router.beforeHttp(original);

            assertThat(transformed.header("host")).isEqualTo("good.example");
            assertThat(transformed.header("origin")).isEqualTo("https://good.example");
            assertThat(transformed.header("authorization")).isEqualTo("Bearer human");
            assertThat(transformed.header("clever-workload-authorization")).isEqualTo("Bearer workload");
            assertThat(transformed.header("mcp-session-id")).isEqualTo("host-session");
            assertThat(transformed.header("x-plugin-added")).isEqualTo("allowed");
        }
    }

    @Test
    void httpPrePluginCannotInventTransportSecurityHeadersThatWereAbsentOnWire() {
        CleverPlugin inject = new CleverPlugin() {
            @Override
            public String name() {
                return "inject-security-headers";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.put("authorization", "Bearer injected-human");
                headers.put("clever-workload-authorization", "Bearer injected-workload");
                headers.put("mcp-session-id", "injected-session");
                headers.put("origin", "https://injected.example");
                headers.put("x-plugin-added", "allowed");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = pipeline(inject)) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
            GatewayRequest transformed = router.beforeHttp(request(Map.of("Host", List.of("good.example"))));

            assertThat(transformed.header("authorization")).isNull();
            assertThat(transformed.header("clever-workload-authorization")).isNull();
            assertThat(transformed.header("mcp-session-id")).isNull();
            assertThat(transformed.header("origin")).isNull();
            assertThat(transformed.header("host")).isEqualTo("good.example");
            assertThat(transformed.header("x-plugin-added")).isEqualTo("allowed");
        }
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest(
                "POST",
                "/appbridge/sessions/bridge-1/rpc",
                null,
                headers,
                new byte[0],
                new InetSocketAddress("127.0.0.1", 1234));
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4));
    }
}
