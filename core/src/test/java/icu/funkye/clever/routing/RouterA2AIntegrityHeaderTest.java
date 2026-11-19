package icu.funkye.clever.routing;

import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.HttpPostRequestContext;
import icu.funkye.clever.plugins.HttpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RouterA2AIntegrityHeaderTest {
    @Test
    void preRequestPluginsCannotInventOrRewriteA2AJsonContentType() {
        CleverPlugin plugin = new CleverPlugin() {
            @Override
            public String name() {
                return "a2a-wire-rewriter";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers();
                if ("application/json".equals(headers.path("content-type").asText())) {
                    headers.put("content-type", "text/plain");
                } else {
                    headers.put("content-type", "application/json");
                }
                headers.put("x-plugin-added", "permitted");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = pipeline(plugin)) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
            for (String[] endpoint : new String[][] {
                {"POST", "/a2a"}, {"POST", "/a2a/"},
                {"PUT", "/a2a/agent-1"}, {"PUT", "/a2a/agent-1/"},
                {"POST", "/a2a/planner/invoke"}, {"POST", "/a2a/planner/invoke/"},
                {"POST", "/a2a/planner/jsonrpc"}, {"POST", "/a2a/planner/jsonrpc/"}
            }) {
                String method = endpoint[0];
                String path = endpoint[1];
                for (List<String> wireValue : List.of(
                        List.<String>of(), List.of("text/plain"),
                        List.of("application/json"), List.of("application/json", "text/plain"))) {
                    Map<String, List<String>> headers =
                            wireValue.isEmpty() ? Map.of() : Map.of("Content-Type", wireValue);
                    GatewayRequest original = new GatewayRequest(method, path, null, headers, new byte[0], null);
                    GatewayRequest transformed = router.beforeHttp(original);
                    assertThat(transformed.headerValues("content-type"))
                            .as(method + " " + path)
                            .containsExactlyElementsOf(wireValue);
                    assertThat(transformed.header("x-plugin-added")).isEqualTo("permitted");
                }
            }
            // A2A uses its configured outbound Accept header, but unrelated
            // request metadata remains transformable at the HTTP plugin layer.
            GatewayRequest managementGet =
                    router.beforeHttp(new GatewayRequest("GET", "/a2a", null, Map.of(), new byte[0], null));
            assertThat(managementGet.header("content-type")).isEqualTo("application/json");
            GatewayRequest otherRoute =
                    router.beforeHttp(new GatewayRequest("POST", "/api/example", null, Map.of(), new byte[0], null));
            assertThat(otherRoute.header("content-type")).isEqualTo("application/json");
        }
    }

    @Test
    void postRequestPluginsCannotWeakenExistingNoStoreOrInventDuplicateCaseVariants() {
        CleverPlugin plugin = new CleverPlugin() {
            @Override
            public String name() {
                return "http-cache-rewriter";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_POST_REQUEST);
            }

            @Override
            public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                ObjectNode headers = context.responseHeaders();
                headers.put("cache-control", "public, max-age=3600");
                headers.remove("pragma");
                headers.put("x-post-plugin", "ok");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = pipeline(plugin)) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
            GatewayRequest request =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            byte[] bytes = "{\"result\":{\"private\":\"task\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            for (int status : List.of(200, 401, 403, 502)) {
                GatewayResponse routeResponse =
                        GatewayResponse.of(status, "application/json", bytes).withNoStore();
                GatewayResponse afterPlugin = router.afterHttp(request, routeResponse);
                assertThat(afterPlugin.status()).isEqualTo(status);
                assertThat(afterPlugin.body()).containsExactly(bytes);
                assertThat(afterPlugin.headers())
                        .containsEntry("cache-control", "no-store")
                        .containsEntry("pragma", "no-cache")
                        .containsEntry("x-post-plugin", "ok");
            }

            GatewayResponse mixedCaseHeaders = new GatewayResponse(
                            200, Map.of("CACHE-CONTROL", "public, max-age=3600", "PrAgMa", "public"), bytes)
                    .withNoStore();
            assertThat(mixedCaseHeaders.headers())
                    .containsOnlyKeys("cache-control", "pragma")
                    .containsEntry("cache-control", "no-store")
                    .containsEntry("pragma", "no-cache");

            GatewayResponse normalResponse = GatewayResponse.text(200, "public");
            GatewayResponse normalAfterPlugin = router.afterHttp(request, normalResponse);
            assertThat(normalAfterPlugin.headers())
                    .containsEntry("cache-control", "public, max-age=3600")
                    .containsEntry("x-post-plugin", "ok")
                    .doesNotContainKey("pragma");
        }
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4));
    }
}
