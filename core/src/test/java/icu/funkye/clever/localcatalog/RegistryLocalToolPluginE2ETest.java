package icu.funkye.clever.localcatalog;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryLocalToolPluginE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void preAndPostHooksWrapRealRestAdapterAndDenyStopsNetwork() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/tool", exchange -> {
            calls.incrementAndGet();
            received.set(JSON.readTree(exchange.getRequestBody()));
            byte[] response = ("{\"echo\":\"" + received.get().path("injected").asText() + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        http.start();
        try {
            int port = http.getAddress().getPort();
            LocalToolRecord tool = new LocalToolRecord(
                    "l1",
                    "local",
                    null,
                    "http://127.0.0.1:" + port + "/tool",
                    "POST",
                    null,
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    null,
                    null,
                    null,
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            LocalCatalogStore catalog = fixedCatalog(tool);
            LocalToolExecutor executor = new LocalToolExecutor(
                    ApacheHttpTestClients.transport(),
                    Duration.ofSeconds(2),
                    1024 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            CleverPlugin transformer = new CleverPlugin() {
                @Override
                public String name() {
                    return "transform";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE);
                }

                @Override
                public PluginDecision onToolPreInvoke(ToolPreInvokeContext c) {
                    ObjectNode v = (ObjectNode) c.arguments().deepCopy();
                    v.put("injected", "pre");
                    return PluginDecision.allow(v);
                }

                @Override
                public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                    ObjectNode v = (ObjectNode) c.result().deepCopy();
                    v.put("postProcessed", true);
                    return PluginDecision.allow(v);
                }
            };
            try (PluginPipeline pipeline = pipeline(transformer)) {
                RegistryMcpGatewayService service = service(catalog, executor, pipeline);
                var params = JSON.createObjectNode();
                params.set("arguments", JSON.createObjectNode().put("client", "value"));
                JsonNode result = service.callTool("local", params, request());
                assertThat(calls).hasValue(1);
                assertThat(received.get().path("injected").asText()).isEqualTo("pre");
                assertThat(received.get().path("client").asText()).isEqualTo("value");
                assertThat(result.path("structuredContent").path("echo").asText())
                        .isEqualTo("pre");
                assertThat(result.path("postProcessed").asBoolean()).isTrue();
            }
            CleverPlugin blocker = new CleverPlugin() {
                @Override
                public String name() {
                    return "block";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                @Override
                public PluginDecision onToolPreInvoke(ToolPreInvokeContext c) {
                    return PluginDecision.deny("blocked");
                }
            };
            try (PluginPipeline pipeline = pipeline(blocker)) {
                RegistryMcpGatewayService service = service(catalog, executor, pipeline);
                var params = JSON.createObjectNode();
                params.set("arguments", JSON.createObjectNode());
                assertThatThrownBy(() -> service.callTool("local", params, request()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessage("blocked");
                assertThat(calls).hasValue(1);
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void postInvokeTransformCannotBreakLocalToolOutputSchema() throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/schema", exchange -> {
            byte[] response = "{\"echo\":\"valid\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        http.start();
        try {
            int port = http.getAddress().getPort();
            ObjectNode outputSchema = JSON.createObjectNode().put("type", "object");
            outputSchema.putArray("required").add("echo");
            outputSchema.putObject("properties").putObject("echo").put("type", "string");
            LocalToolRecord tool = new LocalToolRecord(
                    "l-schema",
                    "local-schema",
                    null,
                    "http://127.0.0.1:" + port + "/schema",
                    "POST",
                    null,
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    outputSchema,
                    null,
                    null,
                    JSON.createArrayNode(),
                    null,
                    null,
                    null,
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            CleverPlugin breaker = new CleverPlugin() {
                @Override
                public String name() {
                    return "break-output";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                @Override
                public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
                    ObjectNode value = (ObjectNode) context.result().deepCopy();
                    ((ObjectNode) value.path("structuredContent")).put("echo", 42);
                    return PluginDecision.allow(value);
                }
            };

            try (LocalToolExecutor executor = new LocalToolExecutor(
                            ApacheHttpTestClients.transport(),
                            Duration.ofSeconds(2),
                            1024 * 1024,
                            new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
                    PluginPipeline pipeline = pipeline(breaker)) {
                RegistryMcpGatewayService service = service(fixedCatalog(tool), executor, pipeline);
                ObjectNode params = JSON.createObjectNode();
                params.set("arguments", JSON.createObjectNode());

                assertThatThrownBy(() -> service.callTool("local-schema", params, request()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("outputSchema")
                        .hasMessageContaining("$.echo");
            }
        } finally {
            http.stop(0);
        }
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofMillis(500), 4));
    }

    private static RegistryMcpGatewayService service(
            LocalCatalogStore catalog, LocalToolExecutor executor, PluginPipeline p) {
        return new RegistryMcpGatewayService(
                emptyRegistry(),
                null,
                disabledTasks(),
                null,
                null,
                catalog,
                executor,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                p);
    }

    private static GatewayRequest request() {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], new InetSocketAddress("127.0.0.1", 1))
                .withPrincipal(Principal.bootstrap());
    }

    private static LocalCatalogStore fixedCatalog(LocalToolRecord tool) {
        return new LocalCatalogStore() {
            public List<LocalToolRecord> listTools(boolean x) {
                return List.of(tool);
            }

            public Optional<LocalToolRecord> getTool(String id) {
                return Optional.of(tool);
            }

            public Optional<LocalToolRecord> findToolByName(String n) {
                return tool.name().equals(n) ? Optional.of(tool) : Optional.empty();
            }

            public LocalToolRecord createTool(LocalToolRecord v) {
                throw new UnsupportedOperationException();
            }

            public LocalToolRecord updateTool(LocalToolRecord v, long e) {
                throw new UnsupportedOperationException();
            }

            public boolean deleteTool(String id) {
                return false;
            }

            public List<LocalResourceRecord> listResources(boolean x) {
                return List.of();
            }

            public Optional<LocalResourceRecord> getResource(String id) {
                return Optional.empty();
            }

            public Optional<LocalResourceRecord> findResourceByUri(String u) {
                return Optional.empty();
            }

            public LocalResourceRecord createResource(LocalResourceRecord v) {
                throw new UnsupportedOperationException();
            }

            public LocalResourceRecord updateResource(LocalResourceRecord v, long e) {
                throw new UnsupportedOperationException();
            }

            public boolean deleteResource(String id) {
                return false;
            }

            public List<LocalPromptRecord> listPrompts(boolean x) {
                return List.of();
            }

            public Optional<LocalPromptRecord> getPrompt(String id) {
                return Optional.empty();
            }

            public Optional<LocalPromptRecord> findPromptByName(String n) {
                return Optional.empty();
            }

            public LocalPromptRecord createPrompt(LocalPromptRecord v) {
                throw new UnsupportedOperationException();
            }

            public LocalPromptRecord updatePrompt(LocalPromptRecord v, long e) {
                throw new UnsupportedOperationException();
            }

            public boolean deletePrompt(String id) {
                return false;
            }
        };
    }

    private static RegistryStore emptyRegistry() {
        return new RegistryStore() {
            public List<GatewayRecord> listGateways() {
                return List.of();
            }

            public Optional<GatewayRecord> getGateway(String id) {
                return Optional.empty();
            }

            public GatewayRecord createGateway(GatewayRecord v) {
                throw new UnsupportedOperationException();
            }

            public GatewayRecord updateGateway(GatewayRecord v) {
                throw new UnsupportedOperationException();
            }

            public boolean deleteGateway(String id) {
                return false;
            }

            public void replaceSnapshot(String id, List<ToolRecord> t, List<ResourceRecord> r, List<PromptRecord> p) {}

            public List<ToolRecord> listTools() {
                return List.of();
            }

            public List<ToolRecord> listTools(boolean x) {
                return List.of();
            }

            public Optional<ToolRecord> getTool(String id) {
                return Optional.empty();
            }

            public List<ResourceRecord> listResources() {
                return List.of();
            }

            public List<ResourceRecord> listResources(boolean x) {
                return List.of();
            }

            public Optional<ResourceRecord> getResource(String id) {
                return Optional.empty();
            }

            public List<PromptRecord> listPrompts() {
                return List.of();
            }

            public List<PromptRecord> listPrompts(boolean x) {
                return List.of();
            }

            public Optional<PromptRecord> getPrompt(String id) {
                return Optional.empty();
            }

            public List<ToolRecord> findToolsByName(String n) {
                return List.of();
            }

            public List<ResourceRecord> findResourcesByUri(String u) {
                return List.of();
            }

            public List<PromptRecord> findPromptsByName(String n) {
                return List.of();
            }
        };
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            public boolean available() {
                return false;
            }

            public TaskBinding create(TaskBinding v) {
                throw new UnsupportedOperationException();
            }

            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            public boolean delete(String id) {
                return false;
            }

            public boolean acquirePollLease(String id, String o, long l, long n) {
                return false;
            }

            public void updateRuntimeHints(String id, Long e, Long p, long n) {}

            public void completePoll(String id, String o, Long next, long n) {}

            public void failPoll(String id, String o, Long next, long n) {}

            public void updateStatusFingerprint(String id, String f, long n) {}
        };
    }
}
