from pathlib import Path

provider = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcMcpToolProvider.java')
text = provider.read_text()
text = text.replace('if (method.clientStreaming() || method.serverStreaming()) continue;', 'if (method.clientStreaming()) continue;')
if text.count('if (method.clientStreaming()) continue;') != 2:
    raise SystemExit('expected two gRPC method eligibility sites')
old_desc = 'String description = "Invoke gRPC " + binding.method().fullName() + " via " + binding.service().name();'
new_desc = '''String description = binding.method().serverStreaming()
                ? "Start bounded asynchronous gRPC server stream " + binding.method().fullName() + " via " + binding.service().name()
                : "Invoke gRPC " + binding.method().fullName() + " via " + binding.service().name();'''
if old_desc not in text: raise SystemExit('gRPC description anchor missing')
text = text.replace(old_desc, new_desc, 1)
meta_anchor = '        meta.put("clever/grpcOutputType", binding.method().outputType());\n'
if meta_anchor not in text: raise SystemExit('gRPC metadata anchor missing')
text = text.replace(meta_anchor, meta_anchor + '        meta.put("clever/grpcServerStreaming", binding.method().serverStreaming());\n', 1)
provider.write_text(text)

stream = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskService.java')
text = stream.read_text()
anchor = '    public JsonNode start(GrpcMcpToolProvider.Binding tool, JsonNode arguments, JsonNode params,\n'
if anchor not in text: raise SystemExit('GrpcStreamTaskService start anchor missing')
text = text.replace(anchor, '    public boolean available() { return tasks.available() && states.available(); }\n\n' + anchor, 1)
stream.write_text(text)

registry = Path('core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java')
text = registry.read_text()
text = text.replace('import icu.funkye.clever.grpc.GrpcMcpToolProvider;\n',
                    'import icu.funkye.clever.grpc.GrpcMcpToolProvider;\nimport icu.funkye.clever.grpc.GrpcStreamTaskService;\n')
text = text.replace('import icu.funkye.clever.tasks.TaskProxyService;\n',
                    'import icu.funkye.clever.tasks.TaskProxyService;\nimport icu.funkye.clever.tasks.TaskRouterService;\n')
text = text.replace('    private final TaskProxyService tasks;\n',
                    '    private final TaskProxyService mcpTasks;\n    private final TaskRouterService tasks;\n')
text = text.replace('    private final GrpcMcpToolProvider grpcTools;\n',
                    '    private final GrpcMcpToolProvider grpcTools;\n    private final GrpcStreamTaskService grpcStreamTasks;\n')
old_ctor = '''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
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
new_ctor = '''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this(store, upstream, taskStore, serverStore, serverScope, localCatalog, localToolExecutor,
                a2aAgents, a2aExecutor, metrics, grpcTools, null);
    }

    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools,
                                     GrpcStreamTaskService grpcStreamTasks) {
        this.store = store;
        this.upstream = upstream;
        this.mcpTasks = new TaskProxyService(store, taskStore, upstream, serverStore, metrics);
        this.tasks = new TaskRouterService(taskStore, this.mcpTasks, grpcStreamTasks);
        this.tasksAvailable = taskStore.available();
        this.serverScope = serverScope;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.grpcTools = grpcTools;
        this.grpcStreamTasks = grpcStreamTasks;
    }
'''
if old_ctor not in text: raise SystemExit('Registry final constructor anchor missing')
text = text.replace(old_ctor, new_ctor, 1)
list_anchor = '''            for (GrpcMcpToolProvider.Binding binding : grpcTools.list(request.principal())) {
                if (!inServer(binding.service().id(), EntityKind.GRPC)) continue;
                ObjectNode node = grpcTools.toolJson(binding);
'''
list_replacement = '''            for (GrpcMcpToolProvider.Binding binding : grpcTools.list(request.principal())) {
                if (!inServer(binding.service().id(), EntityKind.GRPC)) continue;
                if (binding.method().serverStreaming() && !grpcStreamingAvailable()) continue;
                ObjectNode node = grpcTools.toolJson(binding);
'''
if list_anchor not in text: raise SystemExit('Registry gRPC list anchor missing')
text = text.replace(list_anchor, list_replacement, 1)
old_grpc_call = '''        if (grpc.isPresent()) {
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
'''
new_grpc_call = '''        if (grpc.isPresent()) {
            ObjectNode definition = grpcTools.toolJson(grpc.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            if (grpc.get().method().serverStreaming()) {
                if (!grpcStreamingAvailable()) {
                    throw new McpServiceException(-32603, "gRPC stream task runtime is unavailable");
                }
                return grpcStreamTasks.start(grpc.get(), arguments, params, request, serverScopeId());
            }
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
'''
if old_grpc_call not in text: raise SystemExit('Registry gRPC call anchor missing')
text = text.replace(old_grpc_call, new_grpc_call, 1)
text = text.replace('return tasks.bindToolResultIfTask(tool, result, request, serverScopeId());',
                    'return mcpTasks.bindToolResultIfTask(tool, result, request, serverScopeId());', 1)
helper_anchor = '    private void requireTasksAvailable() {\n'
if helper_anchor not in text: raise SystemExit('Registry tasks helper anchor missing')
text = text.replace(helper_anchor,
'''    private boolean grpcStreamingAvailable() {
        return tasksAvailable && grpcStreamTasks != null && grpcStreamTasks.available();
    }

''' + helper_anchor, 1)
registry.write_text(text)

Path('core/src/test/java/icu/funkye/clever/mcp/RegistryMcpGrpcStreamingIntegrationTest.java').write_text(r'''package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServerStreamingInvoker;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcStreamTaskService;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStateStore;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RegistryMcpGrpcStreamingIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HikariDataSource dataSource;
    private RegistryMcpGatewayService gateway;
    private RecordingStreamInvoker streaming;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:registry-grpc-stream-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
        SecretCipher cipher = cipher();
        JdbcTaskStore tasks = new JdbcTaskStore(dataSource, cipher);
        JdbcGrpcStreamTaskStateStore states = new JdbcGrpcStreamTaskStateStore(dataSource, cipher);
        JdbcGrpcServiceStore services = new JdbcGrpcServiceStore(dataSource, cipher);
        GrpcServiceRecord grpc = services.create(new GrpcServiceRecord(
                "grpc-stream-1", "streaming", "example.test:443", "streaming test", true, true,
                null, null, null, List.of(), 5_000L, 1024L * 1024L, true,
                Visibility.PRIVATE, null, "bootstrap", 1L, 1L, 0L));
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
        GrpcMethodDefinition watch = new GrpcMethodDefinition(
                "demo.Stream", "Watch", "demo.Stream.Watch", "demo.Request", "demo.Response",
                false, true, schema, schema);
        services.saveDiscovery(new GrpcDiscoverySnapshot(
                grpc.id(), grpc.version(), true, 1, List.of(watch), "unused-by-fake-stream-invoker", 2L));
        GrpcMcpToolProvider provider = new GrpcMcpToolProvider(services,
                (service, snapshot, method, arguments) -> { throw new AssertionError("unary path must not run"); });
        streaming = new RecordingStreamInvoker();
        GrpcStreamTaskService streamTasks = new GrpcStreamTaskService(tasks, states, services, null, streaming);
        gateway = new RegistryMcpGatewayService(emptyRegistry(), null, tasks, null, null,
                null, null, null, null, PlatformRuntimeMetrics.disabled(), provider, streamTasks);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void listsServerStreamingToolAndRoutesCallThroughProviderTaskRouter() throws Exception {
        GatewayRequest request = request();
        JsonNode definition = gateway.listTools(request).get(0);
        assertThat(definition.path("_meta").path("clever/grpcServerStreaming").asBoolean()).isTrue();
        assertThat(definition.path("description").asText()).contains("bounded asynchronous gRPC server stream");
        String name = definition.path("name").asText();

        ObjectNode call = taskParams();
        call.put("name", name);
        call.set("arguments", JSON.createObjectNode().put("service", "payments"));
        JsonNode created = gateway.callTool(name, call, request);
        assertThat(created.path("resultType").asText()).isEqualTo("task");
        assertThat(created.path("status").asText()).isEqualTo("working");
        String taskId = created.path("taskId").asText();

        streaming.next(JSON.createObjectNode().put("status", "SERVING"));
        streaming.complete();

        ObjectNode get = taskParams();
        get.put("taskId", taskId);
        JsonNode completed = gateway.getTask(get, request);
        assertThat(completed.path("status").asText()).isEqualTo("completed");
        assertThat(completed.path("result").path("messageCount").asInt()).isEqualTo(1);
        assertThat(completed.path("result").path("messages").get(0).path("status").asText()).isEqualTo("SERVING");
    }

    private static ObjectNode taskParams() {
        ObjectNode root = JSON.createObjectNode();
        root.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions").putObject(TaskCapability.EXTENSION_ID);
        return root;
    }

    private static GatewayRequest request() {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0],
                new InetSocketAddress("127.0.0.1", 12345)).withPrincipal(Principal.bootstrap());
    }

    private static SecretCipher cipher() {
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
    }

    private static RegistryStore emptyRegistry() {
        return new RegistryStore() {
            @Override public List<GatewayRecord> listGateways() { return List.of(); }
            @Override public Optional<GatewayRecord> getGateway(String id) { return Optional.empty(); }
            @Override public GatewayRecord createGateway(GatewayRecord gateway) { throw new UnsupportedOperationException(); }
            @Override public GatewayRecord updateGateway(GatewayRecord gateway) { throw new UnsupportedOperationException(); }
            @Override public boolean deleteGateway(String id) { throw new UnsupportedOperationException(); }
            @Override public void replaceSnapshot(String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) { }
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

    private static final class RecordingStreamInvoker implements GrpcServerStreamingInvoker {
        private Listener listener;
        @Override
        public StreamCall invokeServerStream(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                                             GrpcMethodDefinition definition, JsonNode arguments, Listener listener) {
            this.listener = listener;
            return () -> { };
        }
        void next(JsonNode value) { listener.onNext(value); }
        void complete() { listener.onCompleted(); }
    }
}
''')
