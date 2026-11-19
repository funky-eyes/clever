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

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RouterMcpIntegrityHeaderTest {

    @Test
    void httpPrePluginCannotRewriteOrInventMcpIntegrityHeaders() {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "rewrite-mcp-integrity";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.put("mcp-protocol-version", "attacker-version");
                headers.put("mcp-method", "resources/read");
                headers.put("mcp-name", "attacker-name");
                headers.put("mcp-param-tenant", "attacker-tenant");
                headers.put("mcp-param-injected", "attacker-injected");
                headers.put("x-plugin-added", "allowed");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4))) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
            GatewayRequest original = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of(
                            "MCP-Protocol-Version", List.of("2026-07-28"),
                            "Mcp-Method", List.of("tools/call"),
                            "Mcp-Name", List.of("helper"),
                            "Mcp-Param-Tenant", List.of("wire-tenant")),
                    new byte[0],
                    null);

            GatewayRequest transformed = router.beforeHttp(original);

            assertThat(transformed.header("mcp-protocol-version")).isEqualTo("2026-07-28");
            assertThat(transformed.header("mcp-method")).isEqualTo("tools/call");
            assertThat(transformed.header("mcp-name")).isEqualTo("helper");
            assertThat(transformed.header("mcp-param-tenant")).isEqualTo("wire-tenant");
            assertThat(transformed.header("mcp-param-injected")).isNull();
            assertThat(transformed.header("x-plugin-added")).isEqualTo("allowed");
        }
    }

    @Test
    void httpPluginCannotReplaceDeleteInventOrRepairDirectProxySelector() {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "rewrite-gateway-selector";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.put("x-context-forge-gateway-id", "attacker-gateway");
                return PluginDecision.allow(headers);
            }
        };
        CleverPlugin delete = new CleverPlugin() {
            @Override
            public String name() {
                return "delete-gateway-selector";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.remove("x-context-forge-gateway-id");
                return PluginDecision.allow(headers);
            }
        };
        for (CleverPlugin plugin : List.of(rewrite, delete)) {
            try (PluginPipeline pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(plugin)),
                    new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4))) {
                Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
                for (String path : List.of("/mcp", "/mcp/", "/servers/server-1/mcp", "/api/example")) {
                    GatewayRequest selected = new GatewayRequest(
                            "POST",
                            path,
                            null,
                            Map.of("X-Context-Forge-Gateway-Id", List.of("trusted-gateway")),
                            new byte[0],
                            null);
                    GatewayRequest transformed = router.beforeHttp(selected);
                    assertThat(transformed.headerValues("x-context-forge-gateway-id"))
                            .as(path)
                            .containsExactly("trusted-gateway");

                    // A missing wire selector cannot be invented by a trusted in-process plugin.
                    GatewayRequest absent = new GatewayRequest("POST", path, null, Map.of(), new byte[0], null);
                    assertThat(router.beforeHttp(absent).headerValues("x-context-forge-gateway-id"))
                            .as(path)
                            .isEmpty();

                    // Multiple wire selectors must remain ambiguous for the strict selector parser.
                    GatewayRequest duplicated = new GatewayRequest(
                            "POST",
                            path,
                            null,
                            Map.of("X-Context-Forge-Gateway-Id", List.of("first", "second")),
                            new byte[0],
                            null);
                    assertThat(router.beforeHttp(duplicated).headerValues("x-context-forge-gateway-id"))
                            .as(path)
                            .containsExactly("first", "second");
                }
            }
        }
    }

    @Test
    void pluginCannotDeleteMultiValueParameterHeaderOrInventAbsentNameHeader() {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "delete-mcp-integrity";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.remove("mcp-param-tag");
                headers.put("mcp-name", "invented-name");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4))) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
            GatewayRequest original = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of(
                            "Mcp-Method", List.of("tools/list"),
                            "Mcp-Param-Tag", List.of("one", "two")),
                    new byte[0],
                    null);

            GatewayRequest transformed = router.beforeHttp(original);

            assertThat(transformed.headerValues("mcp-param-tag")).containsExactly("one", "two");
            assertThat(transformed.header("mcp-name")).isNull();
        }
    }

    @Test
    void mcpRepresentationHeadersRemainWireAuthoritativeAcrossHttpPlugins() {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "rewrite-mcp-representation";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.put("content-type", "text/plain");
                headers.put("accept", "*/*");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4))) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
            for (String path : List.of("/mcp", "/mcp/", "/servers/server-1/mcp", "/servers/server-1/mcp/")) {
                GatewayRequest original = new GatewayRequest(
                        "POST",
                        path,
                        null,
                        Map.of(
                                "Content-Type", List.of("application/json"),
                                "Accept", List.of("application/json", "text/event-stream")),
                        new byte[0],
                        null);

                GatewayRequest transformed = router.beforeHttp(original);

                assertThat(transformed.headerValues("content-type")).as(path).containsExactly("application/json");
                assertThat(transformed.headerValues("accept"))
                        .as(path)
                        .containsExactly("application/json", "text/event-stream");
            }
        }
    }

    @Test
    void httpPluginCannotInventMissingMcpAcceptButNonMcpRoutesRemainTransformable() {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "inject-accept";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                ObjectNode headers = context.headers().deepCopy();
                headers.put("accept", "application/json, text/event-stream");
                headers.put("content-type", "application/json");
                return PluginDecision.allow(headers);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4))) {
            Router router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);

            for (String path : List.of("/mcp", "/mcp/", "/servers/server-1/mcp", "/servers/server-1/mcp/")) {
                GatewayRequest mcp =
                        router.beforeHttp(new GatewayRequest("POST", path, null, Map.of(), new byte[0], null));
                assertThat(mcp.header("accept")).as(path).isNull();
                assertThat(mcp.header("content-type")).as(path).isNull();
            }

            GatewayRequest management =
                    router.beforeHttp(new GatewayRequest("POST", "/api/example", null, Map.of(), new byte[0], null));
            assertThat(management.header("accept")).isEqualTo("application/json, text/event-stream");
            assertThat(management.header("content-type")).isEqualTo("application/json");
        }
    }
}
