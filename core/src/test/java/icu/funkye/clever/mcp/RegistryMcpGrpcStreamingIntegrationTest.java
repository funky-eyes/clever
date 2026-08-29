package icu.funkye.clever.mcp;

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
