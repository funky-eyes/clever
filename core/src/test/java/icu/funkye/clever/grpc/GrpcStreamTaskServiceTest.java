package icu.funkye.clever.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStateStore;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GrpcStreamTaskServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HikariDataSource dataSource;
    private JdbcTaskStore tasks;
    private JdbcGrpcStreamTaskStateStore states;
    private JdbcGrpcServiceStore services;
    private RecordingStreamInvoker invoker;
    private GrpcStreamTaskService service;
    private GrpcMcpToolProvider.Binding binding;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:grpc-stream-service-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        config.setUsername("sa"); config.setPassword(""); config.setMaximumPoolSize(3);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
        SecretCipher cipher = cipher();
        tasks = new JdbcTaskStore(dataSource, cipher);
        states = new JdbcGrpcStreamTaskStateStore(dataSource, cipher);
        services = new JdbcGrpcServiceStore(dataSource, cipher);
        GrpcServiceRecord grpc = services.create(new GrpcServiceRecord(
                "grpc-1", "demo", "example.test:443", "demo stream", true, true,
                null, null, null, List.of(), 5_000L, 1024L * 1024L, true,
                Visibility.PRIVATE, null, "user-1", 100L, 100L, 0L));
        GrpcMethodDefinition method = new GrpcMethodDefinition("demo.Stream", "Watch", "demo.Stream/Watch",
                "demo.Request", "demo.Response", false, true,
                JSON.createObjectNode().put("type", "object"), JSON.createObjectNode().put("type", "object"));
        GrpcDiscoverySnapshot snapshot = new GrpcDiscoverySnapshot(grpc.id(), grpc.version(), true, 1,
                List.of(method), "descriptor-not-used-by-fake", 100L);
        binding = new GrpcMcpToolProvider.Binding(grpc, snapshot, method, GrpcMcpToolProvider.toolName(grpc, method));
        invoker = new RecordingStreamInvoker();
        service = new GrpcStreamTaskService(tasks, states, services, null, invoker);
    }

    @AfterEach void tearDown() { if (dataSource != null) dataSource.close(); }

    @Test
    void serverStreamBecomesBoundedDurableTaskAndCompletesWithEncryptedResult() throws Exception {
        JsonNode created = service.start(binding, JSON.createObjectNode().put("query", "x"), taskParams(), request("user-1"), null);
        String taskId = created.path("taskId").asText();
        assertThat(created.path("resultType").asText()).isEqualTo("task");
        assertThat(created.path("status").asText()).isEqualTo("working");
        TaskBinding stored = tasks.get(taskId).orElseThrow();
        assertThat(stored.providerType()).isEqualTo(TaskBinding.PROVIDER_GRPC);
        assertThat(stored.providerId()).isEqualTo("grpc-1");
        assertThat(stored.requiredPermission()).isEqualTo("grpc.invoke");

        invoker.next(JSON.createObjectNode().put("value", 1));
        invoker.next(JSON.createObjectNode().put("value", 2));
        JsonNode working = service.get(taskParams(taskId), request("user-1"), null);
        assertThat(working.path("status").asText()).isEqualTo("working");
        assertThat(working.path("statusMessage").asText()).contains("2");

        invoker.complete();
        JsonNode completed = service.get(taskParams(taskId), request("user-1"), null);
        assertThat(completed.path("resultType").asText()).isEqualTo("complete");
        assertThat(completed.path("status").asText()).isEqualTo("completed");
        assertThat(completed.path("result").path("messageCount").asInt()).isEqualTo(2);
        assertThat(completed.path("result").path("messages").size()).isEqualTo(2);
    }

    @Test
    void messageLimitFailsClosedAndCancelsTransportWithoutPersistingPartialPayload() throws Exception {
        JsonNode created = service.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        String taskId = created.path("taskId").asText();
        for (int i = 0; i <= GrpcStreamTaskService.MAX_STREAM_MESSAGES; i++) {
            invoker.next(JSON.createObjectNode().put("index", i));
        }
        JsonNode failed = service.get(taskParams(taskId), request("user-1"), null);
        assertThat(failed.path("status").asText()).isEqualTo("failed");
        assertThat(failed.path("error").path("data").path("grpcStatus").asText()).isEqualTo("RESOURCE_EXHAUSTED");
        assertThat(invoker.cancelled.get()).isTrue();
        assertThat(states.get(taskId).orElseThrow().result()).isNull();
    }

    @Test
    void activeStreamCapacityRejectsExcessAndIsReclaimedAfterCompletion() throws Exception {
        GrpcStreamTaskService bounded = new GrpcStreamTaskService(tasks, states, services, null, invoker, 1);
        JsonNode first = bounded.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        assertThat(first.path("status").asText()).isEqualTo("working");

        assertThatThrownBy(() -> bounded.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("gRPC stream task capacity exceeded");

        invoker.complete();
        JsonNode next = bounded.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        assertThat(next.path("status").asText()).isEqualTo("working");
        bounded.cancel(taskParams(next.path("taskId").asText()), request("user-1"), null);
    }

    @Test
    void cancelIsIdempotentAndTaskHandleCannotCrossCreatorBoundary() throws Exception {
        JsonNode created = service.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        String taskId = created.path("taskId").asText();
        assertThatThrownBy(() -> service.get(taskParams(taskId), request("other-user"), null))
                .isInstanceOf(McpServiceException.class).hasMessage("Task not found");
        assertThat(service.cancel(taskParams(taskId), request("user-1"), null).path("resultType").asText())
                .isEqualTo("complete");
        assertThat(invoker.cancelled.get()).isTrue();
        assertThat(service.get(taskParams(taskId), request("user-1"), null).path("status").asText())
                .isEqualTo("cancelled");
        assertThat(service.cancel(taskParams(taskId), request("user-1"), null).path("resultType").asText())
                .isEqualTo("complete");
    }

    private static GatewayRequest request(String subject) {
        Principal principal = new Principal(subject, CredentialType.SESSION, Set.of("grpc.invoke"), Set.of("team-a"), false);
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(principal);
    }

    private static JsonNode taskParams() {
        var root = JSON.createObjectNode();
        root.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions").putObject(TaskCapability.EXTENSION_ID);
        return root;
    }

    private static JsonNode taskParams(String taskId) {
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) taskParams();
        root.put("taskId", taskId);
        return root;
    }

    private static SecretCipher cipher() {
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
    }

    private static final class RecordingStreamInvoker implements GrpcServerStreamingInvoker {
        private Listener listener;
        private final AtomicBoolean cancelled = new AtomicBoolean();

        @Override
        public StreamCall invokeServerStream(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                                             GrpcMethodDefinition definition, JsonNode arguments, Listener listener) {
            this.listener = listener;
            return () -> cancelled.set(true);
        }

        void next(JsonNode value) { listener.onNext(value); }
        void complete() { listener.onCompleted(); }
    }
}
