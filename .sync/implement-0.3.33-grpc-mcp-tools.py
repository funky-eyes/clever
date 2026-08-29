from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected exactly one anchor in {path}, found {count}")
    p.write_text(text.replace(old, new, 1))


def write_new(path, content):
    p = Path(path)
    if p.exists():
        raise SystemExit(f"refusing to overwrite existing file: {path}")
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)


write_new("core/src/main/java/icu/funkye/clever/grpc/GrpcUnaryInvoker.java", '''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;

/** Narrow invocation boundary used by the MCP data plane and independently testable from grpc-java transport. */
@FunctionalInterface
public interface GrpcUnaryInvoker {
    JsonNode invokeUnary(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                         GrpcMethodDefinition definition, JsonNode arguments) throws Exception;
}
''')

write_new("core/src/main/java/icu/funkye/clever/grpc/GrpcMcpToolProvider.java", '''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Projects fresh durable gRPC reflection snapshots into the unified MCP Tool catalog. */
public final class GrpcMcpToolProvider {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_EXPOSED_METHODS = 4096;
    private static final int MAX_SLUG_CHARS = 28;
    private final GrpcServiceStore store;
    private final GrpcUnaryInvoker invoker;

    public GrpcMcpToolProvider(GrpcServiceStore store, GrpcUnaryInvoker invoker) {
        this.store = Objects.requireNonNull(store, "store");
        this.invoker = Objects.requireNonNull(invoker, "invoker");
    }

    public List<Binding> list(Principal principal) throws Exception {
        if (principal == null || !principal.hasPermission("grpc.read")) return List.of();
        ArrayList<Binding> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (GrpcServiceRecord service : store.list(false)) {
            if (!eligible(service, principal, "grpc.read")) continue;
            Optional<GrpcDiscoverySnapshot> snapshot = freshSnapshot(service);
            if (snapshot.isEmpty()) continue;
            for (GrpcMethodDefinition method : snapshot.get().methods()) {
                if (method.clientStreaming() || method.serverStreaming()) continue;
                if (result.size() >= MAX_EXPOSED_METHODS) {
                    throw new IllegalStateException("gRPC MCP tool catalog exceeds the bounded method limit");
                }
                Binding binding = new Binding(service, snapshot.get(), method, toolName(service, method));
                if (!names.add(binding.toolName())) {
                    throw new IllegalStateException("gRPC MCP tool name collision");
                }
                result.add(binding);
            }
        }
        return List.copyOf(result);
    }

    public Optional<Binding> findForInvoke(String toolName, Principal principal) throws Exception {
        if (toolName == null || toolName.isBlank() || principal == null || !principal.hasPermission("grpc.invoke")) {
            return Optional.empty();
        }
        for (GrpcServiceRecord service : store.list(false)) {
            if (!eligible(service, principal, "grpc.invoke")) continue;
            Optional<GrpcDiscoverySnapshot> snapshot = freshSnapshot(service);
            if (snapshot.isEmpty()) continue;
            for (GrpcMethodDefinition method : snapshot.get().methods()) {
                if (method.clientStreaming() || method.serverStreaming()) continue;
                String candidate = toolName(service, method);
                if (candidate.equals(toolName)) {
                    return Optional.of(new Binding(service, snapshot.get(), method, candidate));
                }
            }
        }
        return Optional.empty();
    }

    public ObjectNode toolJson(Binding binding) {
        ObjectNode node = JSON.createObjectNode();
        node.put("name", binding.toolName());
        String description = "Invoke gRPC " + binding.method().fullName() + " via " + binding.service().name();
        if (binding.service().description() != null && !binding.service().description().isBlank()) {
            description += ": " + binding.service().description();
        }
        node.put("description", description);
        node.set("inputSchema", binding.method().inputSchema() == null
                ? JSON.createObjectNode().put("type", "object") : binding.method().inputSchema().deepCopy());
        if (binding.method().outputSchema() != null) node.set("outputSchema", binding.method().outputSchema().deepCopy());
        ObjectNode meta = node.putObject("_meta");
        meta.put("clever/provider", "grpc");
        meta.put("clever/grpcServiceId", binding.service().id());
        meta.put("clever/grpcServiceName", binding.service().name());
        meta.put("clever/grpcMethod", binding.method().fullName());
        meta.put("clever/grpcInputType", binding.method().inputType());
        meta.put("clever/grpcOutputType", binding.method().outputType());
        return node;
    }

    public JsonNode invoke(Binding binding, JsonNode arguments) throws Exception {
        return invoker.invokeUnary(binding.service(), binding.snapshot(), binding.method(), arguments);
    }

    private Optional<GrpcDiscoverySnapshot> freshSnapshot(GrpcServiceRecord service) throws Exception {
        Optional<GrpcDiscoverySnapshot> snapshot = store.discovery(service.id());
        if (snapshot.isEmpty()) return Optional.empty();
        GrpcDiscoverySnapshot value = snapshot.get();
        if (!value.reachable() || value.configVersion() != service.version()) return Optional.empty();
        return snapshot;
    }

    private static boolean eligible(GrpcServiceRecord service, Principal principal, String permission) {
        return service.enabled() && PermissionPolicy.can(principal, permission,
                service.visibility(), service.teamId(), service.ownerId());
    }

    public static String toolName(GrpcServiceRecord service, GrpcMethodDefinition method) {
        String serviceSlug = slug(service.name(), "service");
        String methodSlug = slug(method.methodName(), "method");
        String digest = digest(service.id() + "\\n" + method.fullName());
        return "grpc_" + serviceSlug + "_" + methodSlug + "_" + digest;
    }

    private static String slug(String value, String fallback) {
        StringBuilder result = new StringBuilder();
        boolean underscore = false;
        if (value != null) {
            for (int i = 0; i < value.length() && result.length() < MAX_SLUG_CHARS; i++) {
                char c = value.charAt(i);
                boolean asciiAlphaNumeric = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9');
                if (asciiAlphaNumeric) {
                    result.append(c);
                    underscore = false;
                } else if (!underscore && result.length() > 0) {
                    result.append('_');
                    underscore = true;
                }
            }
        }
        while (!result.isEmpty() && result.charAt(result.length() - 1) == '_') result.setLength(result.length() - 1);
        return result.isEmpty() ? fallback : result.toString();
    }

    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes, 0, 6);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    public record Binding(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                          GrpcMethodDefinition method, String toolName) {
        public Binding {
            Objects.requireNonNull(service, "service");
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(toolName, "toolName");
        }
    }
}
''')

replace_once(
    "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java",
    "public final class GrpcDynamicInvoker {",
    "public final class GrpcDynamicInvoker implements GrpcUnaryInvoker {")
replace_once(
    "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java",
    "    public JsonNode invokeUnary(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,\n",
    "    @Override\n    public JsonNode invokeUnary(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,\n")

replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    "import icu.funkye.clever.auth.Principal;\n",
    "import icu.funkye.clever.auth.Principal;\nimport icu.funkye.clever.grpc.GrpcInvocationException;\nimport icu.funkye.clever.grpc.GrpcMcpToolProvider;\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    "    private final A2AExecutor a2aExecutor;\n",
    "    private final A2AExecutor a2aExecutor;\n    private final GrpcMcpToolProvider grpcTools;\n")

old_ctor = '''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics) {
        this.store = store;
        this.upstream = upstream;
        this.tasks = new TaskProxyService(store, taskStore, upstream, serverStore, metrics);
        this.tasksAvailable = taskStore.available();
        this.serverScope = serverScope;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
    }
'''
new_ctor = '''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics) {
        this(store, upstream, taskStore, serverStore, serverScope, localCatalog, localToolExecutor,
                a2aAgents, a2aExecutor, metrics, null);
    }

    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this.store = store;
        this.upstream = upstream;
        this.tasks = new TaskProxyService(store, taskStore, upstream, serverStore, metrics);
        this.tasksAvailable = taskStore.available();
        this.serverScope = serverScope;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.grpcTools = grpcTools;
    }
'''
replace_once("core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java", old_ctor, new_ctor)

old_list_tail = '''        if (a2aAgents != null && request.principal().hasPermission("a2a.read")) {
            for (A2AAgentRecord agent : a2aAgents.list(false)) {
                if (!inServer(agent.id(), EntityKind.A2A)) continue;
                if (!PermissionPolicy.can(request.principal(), "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId())) continue;
                ObjectNode node = a2aToolJson(agent);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        return result;
'''
new_list_tail = '''        if (a2aAgents != null && request.principal().hasPermission("a2a.read")) {
            for (A2AAgentRecord agent : a2aAgents.list(false)) {
                if (!inServer(agent.id(), EntityKind.A2A)) continue;
                if (!PermissionPolicy.can(request.principal(), "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId())) continue;
                ObjectNode node = a2aToolJson(agent);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        if (grpcTools != null && serverScope == null && request.principal().hasPermission("grpc.read")) {
            for (GrpcMcpToolProvider.Binding binding : grpcTools.list(request.principal())) {
                ObjectNode node = grpcTools.toolJson(binding);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        return result;
'''
replace_once("core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java", old_list_tail, new_list_tail)

old_a2a_lookup = '''        if (a2aAgents != null && name != null && name.startsWith("a2a_") && request.principal().hasPermission("a2a.invoke")) {
            String agentName = name.substring("a2a_".length());
            a2a = a2aAgents.findByName(agentName)
                    .filter(A2AAgentRecord::enabled)
                    .filter(value -> inServer(value.id(), EntityKind.A2A))
                    .filter(value -> PermissionPolicy.can(request.principal(), "a2a.invoke", value.visibility(), value.teamId(), value.ownerId()));
        }
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0) + (a2a.isPresent() ? 1 : 0), "tool", name);
'''
new_a2a_lookup = '''        if (a2aAgents != null && name != null && name.startsWith("a2a_") && request.principal().hasPermission("a2a.invoke")) {
            String agentName = name.substring("a2a_".length());
            a2a = a2aAgents.findByName(agentName)
                    .filter(A2AAgentRecord::enabled)
                    .filter(value -> inServer(value.id(), EntityKind.A2A))
                    .filter(value -> PermissionPolicy.can(request.principal(), "a2a.invoke", value.visibility(), value.teamId(), value.ownerId()));
        }
        Optional<GrpcMcpToolProvider.Binding> grpc = grpcTools == null || serverScope != null
                ? Optional.empty() : grpcTools.findForInvoke(name, request.principal());
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0) + (a2a.isPresent() ? 1 : 0)
                + (grpc.isPresent() ? 1 : 0), "tool", name);
'''
replace_once("core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java", old_a2a_lookup, new_a2a_lookup)

replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    '''        JsonNode arguments = params.path("arguments");
        if (!arguments.isObject()) arguments = JSON.createObjectNode();
        if (a2a.isPresent()) {
''',
    '''        JsonNode arguments = params.path("arguments");
        if (!arguments.isObject()) arguments = JSON.createObjectNode();
        if (grpc.isPresent()) {
            ObjectNode definition = grpcTools.toolJson(grpc.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            try {
                return grpcToolResult(grpcTools.invoke(grpc.get(), arguments));
            } catch (GrpcInvocationException failure) {
                return grpcToolFailure(failure.statusCode());
            } catch (IllegalArgumentException failure) {
                throw new McpServiceException(-32602, "Invalid gRPC tool arguments");
            } catch (IllegalStateException failure) {
                throw new McpServiceException(-32603, "gRPC tool metadata is unavailable");
            }
        }
        if (a2a.isPresent()) {
''')

replace_once(
    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
    '''    private JsonNode invokeA2ATool(A2AAgentRecord agent, JsonNode arguments, GatewayRequest request) throws Exception {
''',
    '''    private static ObjectNode grpcToolResult(JsonNode payload) {
        JsonNode value = payload == null ? JSON.nullNode() : payload;
        ObjectNode result = JSON.createObjectNode();
        ObjectNode content = result.putArray("content").addObject();
        content.put("type", "text");
        String text = value.isTextual() ? value.asText() : value.toString();
        content.put("text", text.length() <= 65_536 ? text : "gRPC response is available in structuredContent");
        result.set("structuredContent", value.deepCopy());
        result.put("isError", false);
        return result;
    }

    private static ObjectNode grpcToolFailure(String statusCode) {
        String status = statusCode == null || statusCode.isBlank() ? "UNKNOWN" : statusCode;
        ObjectNode result = JSON.createObjectNode();
        ObjectNode content = result.putArray("content").addObject();
        content.put("type", "text");
        content.put("text", "gRPC call failed with status " + status);
        result.putObject("structuredContent").put("grpcStatus", status);
        result.put("isError", true);
        return result;
    }

    private JsonNode invokeA2ATool(A2AAgentRecord agent, JsonNode arguments, GatewayRequest request) throws Exception {
''')

replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    "import icu.funkye.clever.grpc.GrpcManagementApi;\n",
    "import icu.funkye.clever.grpc.GrpcDynamicInvoker;\nimport icu.funkye.clever.grpc.GrpcManagementApi;\nimport icu.funkye.clever.grpc.GrpcMcpToolProvider;\n")
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        A2AExecutor a2aExecutor = a2aAgents == null ? null : new A2AExecutor(config, platformMetrics, telemetry);

        Router router = new Router(platformMetrics, telemetry);
''',
    '''        A2AExecutor a2aExecutor = a2aAgents == null ? null : new A2AExecutor(config, platformMetrics, telemetry);
        UpstreamTargetPolicy grpcTargets = grpcServices == null ? null : new UpstreamTargetPolicy(
                config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        GrpcMcpToolProvider grpcTools = grpcServices == null ? null
                : new GrpcMcpToolProvider(grpcServices, new GrpcDynamicInvoker(grpcTargets));

        Router router = new Router(platformMetrics, telemetry);
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''                new RegistryMcpGatewayService(store, upstream, taskStore, serverStore, null, localCatalog,
                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics), auth,
''',
    '''                new RegistryMcpGatewayService(store, upstream, taskStore, serverStore, null, localCatalog,
                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools), auth,
''')
replace_once(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        if (grpcServices != null) {
            UpstreamTargetPolicy grpcTargets = new UpstreamTargetPolicy(
                    config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
            GrpcReflectionService grpcReflection = new GrpcReflectionService(
''',
    '''        if (grpcServices != null) {
            GrpcReflectionService grpcReflection = new GrpcReflectionService(
''')

write_new("core/src/test/java/icu/funkye/clever/mcp/RegistryMcpGrpcIntegrationTest.java", '''package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcInvocationException;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RegistryMcpGrpcIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void listsFreshUnaryGrpcMethodsAndDispatchesThroughUnifiedToolCall() throws Exception {
        Fixture fixture = fixture((service, snapshot, method, arguments) ->
                JSON.createObjectNode().put("status", arguments.path("service").asText().equals("payments") ? "SERVING" : "UNKNOWN"));
        RegistryMcpGatewayService gateway = service(fixture.provider());
        GatewayRequest request = request();

        ArrayNode tools = gateway.listTools(request);
        assertThat(tools).hasSize(1);
        ObjectNode definition = (ObjectNode) tools.get(0);
        String name = definition.path("name").asText();
        assertThat(name).startsWith("grpc_health_Check_");
        assertThat(definition.path("_meta").path("clever/provider").asText()).isEqualTo("grpc");
        assertThat(definition.path("_meta").path("clever/grpcMethod").asText()).isEqualTo("grpc.health.v1.Health.Check");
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

    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc) {
        return new RegistryMcpGatewayService(emptyRegistry(), null, disabledTasks(), null, null,
                null, null, null, null, PlatformRuntimeMetrics.disabled(), grpc);
    }

    private static GatewayRequest request() {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0],
                new InetSocketAddress("127.0.0.1", 12345)).withPrincipal(Principal.bootstrap());
    }

    private static Fixture fixture(icu.funkye.clever.grpc.GrpcUnaryInvoker invoker) {
        ObjectNode input = JSON.createObjectNode().put("type", "object");
        input.putObject("properties").putObject("service").put("type", "string");
        ObjectNode output = JSON.createObjectNode().put("type", "object");
        output.putObject("properties").putObject("status").put("type", "string");
        GrpcMethodDefinition unary = new GrpcMethodDefinition(
                "grpc.health.v1.Health", "Check", "grpc.health.v1.Health.Check",
                "grpc.health.v1.HealthCheckRequest", "grpc.health.v1.HealthCheckResponse",
                false, false, input, output);
        GrpcMethodDefinition streaming = new GrpcMethodDefinition(
                "grpc.health.v1.Health", "Watch", "grpc.health.v1.Health.Watch",
                "grpc.health.v1.HealthCheckRequest", "grpc.health.v1.HealthCheckResponse",
                false, true, input, output);
        GrpcServiceRecord service = new GrpcServiceRecord(
                "g1", "health", "127.0.0.1:50051", "health service", true, false,
                null, null, null, List.of(), 5_000L, 4L * 1024 * 1024, true,
                Visibility.PRIVATE, null, "bootstrap", 1L, 1L, 7L);
        GrpcDiscoverySnapshot snapshot = new GrpcDiscoverySnapshot(
                service.id(), service.version(), true, 1, List.of(unary, streaming), "unused", 2L);
        FixedGrpcStore store = new FixedGrpcStore(service, snapshot);
        return new Fixture(new GrpcMcpToolProvider(store, invoker));
    }

    private static RegistryStore emptyRegistry() {
        return new RegistryStore() {
            @Override public List<GatewayRecord> listGateways() { return List.of(); }
            @Override public Optional<GatewayRecord> getGateway(String id) { return Optional.empty(); }
            @Override public GatewayRecord createGateway(GatewayRecord gateway) { throw new UnsupportedOperationException(); }
            @Override public GatewayRecord updateGateway(GatewayRecord gateway) { throw new UnsupportedOperationException(); }
            @Override public boolean deleteGateway(String id) { throw new UnsupportedOperationException(); }
            @Override public void replaceSnapshot(String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {}
            @Override public List<ToolRecord> listTools() { return List.of(); }
            @Override public List<ToolRecord> listTools(boolean includeInactive) { return List.of(); }
            @Override public Optional<ToolRecord> getTool(String id) { return Optional.empty(); }
            @Override public List<ResourceRecord> listResources() { return List.of(); }
            @Override public Optional<ResourceRecord> getResource(String id) { return Optional.empty(); }
            @Override public List<ResourceRecord> listResources(boolean includeInactive) { return List.of(); }
            @Override public List<PromptRecord> listPrompts() { return List.of(); }
            @Override public Optional<PromptRecord> getPrompt(String id) { return Optional.empty(); }
            @Override public List<PromptRecord> listPrompts(boolean includeInactive) { return List.of(); }
            @Override public List<ToolRecord> findToolsByName(String name) { return List.of(); }
            @Override public List<ResourceRecord> findResourcesByUri(String uri) { return List.of(); }
            @Override public List<PromptRecord> findPromptsByName(String name) { return List.of(); }
        };
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            @Override public boolean available() { return false; }
            @Override public TaskBinding create(TaskBinding binding) { throw new UnsupportedOperationException(); }
            @Override public Optional<TaskBinding> get(String id) { return Optional.empty(); }
            @Override public boolean delete(String id) { throw new UnsupportedOperationException(); }
            @Override public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) { return false; }
            @Override public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}
            @Override public void completePoll(String id, String owner, Long pollIntervalMs, Long nextPollAt, long now) {}
            @Override public void failPoll(String id, String owner, Long nextPollAt, long now) {}
            @Override public void updateStatusFingerprint(String id, String fingerprint, long now) {}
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
        @Override public List<GrpcServiceRecord> list(boolean includeInactive) { return List.of(service); }
        @Override public Optional<GrpcServiceRecord> get(String id) { return service.id().equals(id) ? Optional.of(service) : Optional.empty(); }
        @Override public Optional<GrpcServiceRecord> findByName(String name) { return service.name().equals(name) ? Optional.of(service) : Optional.empty(); }
        @Override public GrpcServiceRecord create(GrpcServiceRecord value) { throw new UnsupportedOperationException(); }
        @Override public GrpcServiceRecord update(GrpcServiceRecord value, long expectedVersion) { throw new UnsupportedOperationException(); }
        @Override public boolean delete(String id) { throw new UnsupportedOperationException(); }
        @Override public Optional<GrpcDiscoverySnapshot> discovery(String serviceId) {
            return service.id().equals(serviceId) ? Optional.of(snapshot) : Optional.empty();
        }
        @Override public GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot value) { throw new UnsupportedOperationException(); }
    }
}
''')
