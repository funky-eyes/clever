package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcInvocationException;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RegistryMcpGrpcIntegrationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void listsFreshUnaryGrpcMethodsAndDispatchesThroughUnifiedToolCall() throws Exception {
        Fixture fixture = fixture((service, snapshot, method, arguments) -> JSON.createObjectNode()
                .put("status", arguments.path("service").asText().equals("payments") ? "SERVING" : "UNKNOWN"));
        RegistryMcpGatewayService gateway = service(fixture.provider());
        GatewayRequest request = request();

        ArrayNode tools = gateway.listTools(request);
        assertThat(tools).hasSize(1);
        ObjectNode definition = (ObjectNode) tools.get(0);
        String name = definition.path("name").asText();
        assertThat(name).startsWith("grpc_health_Check_");
        assertThat(definition.path("_meta").path("clever/provider").asText()).isEqualTo("grpc");
        assertThat(definition.path("_meta").path("clever/grpcMethod").asText())
                .isEqualTo("grpc.health.v1.Health.Check");
        assertThat(definition.path("inputSchema").path("type").asText()).isEqualTo("object");
        assertThat(definition.path("outputSchema").path("type").asText()).isEqualTo("object");

        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", JSON.createObjectNode().put("service", "payments"));
        JsonNode result = gateway.callTool(name, params, request);
        assertThat(result.path("isError").asBoolean()).isFalse();
        assertThat(result.path("structuredContent").path("status").asText()).isEqualTo("SERVING");
        assertThat(result.path("content").get(0).path("text").asText()).contains("SERVING");
    }

    @Test
    void rejectsPluginMutatedGrpcArgumentsThatViolateAdvertisedInputSchemaBeforeInvoke() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Fixture fixture = fixture((service, snapshot, method, arguments) -> {
            calls.incrementAndGet();
            return JSON.createObjectNode().put("status", "SERVING");
        });
        String name = service(fixture.provider())
                .listTools(request())
                .get(0)
                .path("name")
                .asText();
        CleverPlugin transformer = new CleverPlugin() {
            @Override
            public String name() {
                return "invalid-grpc-transform";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                ObjectNode value = (ObjectNode) context.arguments().deepCopy();
                value.put("service", 42);
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(transformer)),
                new PluginExecutionSettings(Duration.ofMillis(500), 4))) {
            RegistryMcpGatewayService gateway = service(fixture.provider(), null, pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.put("name", name);
            params.set("arguments", JSON.createObjectNode().put("service", "payments"));

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.callTool(name, params, request()))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                    .hasMessageContaining("gRPC tool arguments do not satisfy inputSchema");
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void rejectsGrpcStructuredContentThatViolatesAdvertisedOutputSchema() throws Exception {
        Fixture fixture = fixture((service, snapshot, method, arguments) ->
                JSON.createObjectNode().put("status", 42));
        RegistryMcpGatewayService gateway = service(fixture.provider());
        String name = gateway.listTools(request()).get(0).path("name").asText();
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", JSON.createObjectNode().put("service", "payments"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.callTool(name, params, request()))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                .hasMessageContaining("gRPC Tool result violates outputSchema");
    }

    @Test
    void pluginPipelineTransformsGrpcArgumentsAndResultAndDenyStopsInvoker() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        Fixture fixture = fixture((service, snapshot, method, arguments) -> {
            calls.incrementAndGet();
            received.set(arguments.deepCopy());
            return JSON.createObjectNode()
                    .put("status", arguments.path("service").asText());
        });
        String name = service(fixture.provider())
                .listTools(request())
                .get(0)
                .path("name")
                .asText();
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
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                ObjectNode value = (ObjectNode) context.arguments().deepCopy();
                value.put("service", "pre");
                return PluginDecision.allow(value);
            }

            @Override
            public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
                ObjectNode value = (ObjectNode) context.result().deepCopy();
                value.put("postProcessed", true);
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(transformer)),
                new PluginExecutionSettings(Duration.ofMillis(500), 4))) {
            RegistryMcpGatewayService gateway = service(fixture.provider(), null, pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().put("service", "client"));
            JsonNode result = gateway.callTool(name, params, request());
            assertThat(calls).hasValue(1);
            assertThat(received.get().path("service").asText()).isEqualTo("pre");
            assertThat(result.path("structuredContent").path("status").asText()).isEqualTo("pre");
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
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                return PluginDecision.deny("blocked");
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(blocker)), new PluginExecutionSettings(Duration.ofMillis(500), 4))) {
            RegistryMcpGatewayService gateway = service(fixture.provider(), null, pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().put("service", "client"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.callTool(name, params, request()))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("blocked");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void convertsSanitizedGrpcStatusFailuresIntoToolErrors() throws Exception {
        Fixture fixture = fixture((service, snapshot, method, arguments) -> {
            throw new GrpcInvocationException("UNAVAILABLE", "do not expose upstream description", null);
        });
        RegistryMcpGatewayService gateway = service(fixture.provider());
        GatewayRequest request = request();
        String name = gateway.listTools(request).get(0).path("name").asText();
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", JSON.createObjectNode());

        JsonNode result = gateway.callTool(name, params, request);
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(result.path("structuredContent").path("grpcStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(result.toString()).doesNotContain("do not expose upstream description");
    }

    @Test
    void virtualServerOnlyExposesAssociatedGrpcServices() throws Exception {
        Fixture fixture = fixture((service, snapshot, method, arguments) ->
                JSON.createObjectNode().put("status", "SERVING"));
        String name = service(fixture.provider())
                .listTools(request())
                .get(0)
                .path("name")
                .asText();
        ServerRecord associated = new ServerRecord(
                "server-1",
                "server",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("g1"),
                1,
                2,
                0);
        ServerRecord empty = new ServerRecord(
                "server-2",
                "server-empty",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                2,
                0);

        RegistryMcpGatewayService scoped = service(fixture.provider(), associated);
        assertThat(scoped.listTools(request())).hasSize(1);
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", JSON.createObjectNode());
        assertThat(scoped.callTool(name, params, request()).path("isError").asBoolean())
                .isFalse();
        assertThat(service(fixture.provider(), empty).listTools(request())).isEmpty();
    }

    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc) {
        return service(grpc, null);
    }

    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc, ServerRecord server) {
        return new RegistryMcpGatewayService(
                emptyRegistry(),
                null,
                disabledTasks(),
                null,
                server,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                grpc);
    }

    private static RegistryMcpGatewayService service(
            GrpcMcpToolProvider grpc, ServerRecord server, PluginPipeline plugins) {
        return new RegistryMcpGatewayService(
                emptyRegistry(),
                null,
                disabledTasks(),
                null,
                server,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                grpc,
                new McpAppsPolicy(false),
                plugins);
    }

    private static GatewayRequest request() {
        return new GatewayRequest(
                        "POST", "/mcp", null, Map.of(), new byte[0], new InetSocketAddress("127.0.0.1", 12345))
                .withPrincipal(Principal.bootstrap());
    }

    private static Fixture fixture(icu.funkye.clever.grpc.GrpcUnaryInvoker invoker) {
        ObjectNode input = JSON.createObjectNode().put("type", "object");
        input.putObject("properties").putObject("service").put("type", "string");
        ObjectNode output = JSON.createObjectNode().put("type", "object");
        output.putObject("properties").putObject("status").put("type", "string");
        GrpcMethodDefinition unary = new GrpcMethodDefinition(
                "grpc.health.v1.Health",
                "Check",
                "grpc.health.v1.Health.Check",
                "grpc.health.v1.HealthCheckRequest",
                "grpc.health.v1.HealthCheckResponse",
                false,
                false,
                input,
                output);
        GrpcMethodDefinition streaming = new GrpcMethodDefinition(
                "grpc.health.v1.Health",
                "Watch",
                "grpc.health.v1.Health.Watch",
                "grpc.health.v1.HealthCheckRequest",
                "grpc.health.v1.HealthCheckResponse",
                false,
                true,
                input,
                output);
        GrpcServiceRecord service = new GrpcServiceRecord(
                "g1",
                "health",
                "127.0.0.1:50051",
                "health service",
                true,
                false,
                null,
                null,
                null,
                List.of(),
                5_000L,
                4L * 1024 * 1024,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1L,
                1L,
                7L);
        GrpcDiscoverySnapshot snapshot = new GrpcDiscoverySnapshot(
                service.id(), service.version(), true, 1, List.of(unary, streaming), "unused", 2L);
        FixedGrpcStore store = new FixedGrpcStore(service, snapshot);
        return new Fixture(new GrpcMcpToolProvider(store, invoker));
    }

    private static RegistryStore emptyRegistry() {
        return new RegistryStore() {
            @Override
            public List<GatewayRecord> listGateways() {
                return List.of();
            }

            @Override
            public Optional<GatewayRecord> getGateway(String id) {
                return Optional.empty();
            }

            @Override
            public GatewayRecord createGateway(GatewayRecord gateway) {
                throw new UnsupportedOperationException();
            }

            @Override
            public GatewayRecord updateGateway(GatewayRecord gateway) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean deleteGateway(String id) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void replaceSnapshot(
                    String gatewayId,
                    List<ToolRecord> tools,
                    List<ResourceRecord> resources,
                    List<PromptRecord> prompts) {}

            @Override
            public List<ToolRecord> listTools() {
                return List.of();
            }

            @Override
            public List<ToolRecord> listTools(boolean includeInactive) {
                return List.of();
            }

            @Override
            public Optional<ToolRecord> getTool(String id) {
                return Optional.empty();
            }

            @Override
            public List<ResourceRecord> listResources() {
                return List.of();
            }

            @Override
            public Optional<ResourceRecord> getResource(String id) {
                return Optional.empty();
            }

            @Override
            public List<ResourceRecord> listResources(boolean includeInactive) {
                return List.of();
            }

            @Override
            public List<PromptRecord> listPrompts() {
                return List.of();
            }

            @Override
            public Optional<PromptRecord> getPrompt(String id) {
                return Optional.empty();
            }

            @Override
            public List<PromptRecord> listPrompts(boolean includeInactive) {
                return List.of();
            }

            @Override
            public List<ToolRecord> findToolsByName(String name) {
                return List.of();
            }

            @Override
            public List<ResourceRecord> findResourcesByUri(String uri) {
                return List.of();
            }

            @Override
            public List<PromptRecord> findPromptsByName(String name) {
                return List.of();
            }
        };
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding binding) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }

    private record Fixture(GrpcMcpToolProvider provider) {}

    private static final class FixedGrpcStore implements GrpcServiceStore {
        private final GrpcServiceRecord service;
        private final GrpcDiscoverySnapshot snapshot;

        private FixedGrpcStore(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot) {
            this.service = service;
            this.snapshot = snapshot;
        }

        @Override
        public List<GrpcServiceRecord> list(boolean includeInactive) {
            return List.of(service);
        }

        @Override
        public Optional<GrpcServiceRecord> get(String id) {
            return service.id().equals(id) ? Optional.of(service) : Optional.empty();
        }

        @Override
        public Optional<GrpcServiceRecord> findByName(String name) {
            return service.name().equals(name) ? Optional.of(service) : Optional.empty();
        }

        @Override
        public GrpcServiceRecord create(GrpcServiceRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GrpcServiceRecord update(GrpcServiceRecord value, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean delete(String id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<GrpcDiscoverySnapshot> discovery(String serviceId) {
            return service.id().equals(serviceId) ? Optional.of(snapshot) : Optional.empty();
        }

        @Override
        public GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot value) {
            throw new UnsupportedOperationException();
        }
    }
}
