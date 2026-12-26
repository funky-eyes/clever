package icu.funkye.clever.audit;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserIdentity;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.McpGatewayService;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataPlaneAuditServiceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void handlerAuditsDelegatedOperationsButNotInvalidEnvelopes() throws Exception {
        CapturingStore store = new CapturingStore();
        DataPlaneAuditService audit =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(true));
        McpGatewayHandler handler = new McpGatewayHandler(
                new AuditedMcpGatewayService(failingDelegate(), audit, "server-finance"),
                null,
                false,
                null,
                "server-finance");
        try {
            var listed = handler.handle(mcpRequest("tools/list", "{}", null, "list-1"));
            assertThat(listed.status()).isEqualTo(200);
            var failed = handler.handle(mcpRequest("tools/call", "{\"name\":\"dangerous\"}", "dangerous", "call-1"));
            assertThat(JSON.readTree(failed.body()).path("error").path("code").asInt())
                    .isEqualTo(-32603);
            var invalid = handler.handle(
                    mcpRequest("tools/call", "{\"name\":\"dangerous\",\"arguments\":42}", "dangerous", "invalid-1"));
            assertThat(JSON.readTree(invalid.body()).path("error").path("code").asInt())
                    .isEqualTo(-32602);
        } finally {
            audit.close();
        }
        assertThat(store.records).hasSize(2);
        assertThat(store.records.get(0).correlationId()).isEqualTo("list-1");
        assertThat(store.records.get(0).action()).isEqualTo(AuditAction.READ);
        assertThat(store.records.get(0).success()).isTrue();
        assertThat(store.records.get(1).correlationId()).isEqualTo("call-1");
        assertThat(store.records.get(1).resourceName()).isEqualTo("dangerous");
        assertThat(store.records.get(1).success()).isFalse();
        assertThat(store.records.get(1).errorMessage()).isEqualTo("MCP operation failed: IllegalStateException");
        assertThat(store.records.toString()).doesNotContain("invalid-1", "top-secret-token");
    }

    @Test
    void returnedToolErrorIsStillRecordedAsADelegateSuccess() throws Exception {
        CapturingStore store = new CapturingStore();
        DataPlaneAuditService audit =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(true));
        McpGatewayHandler handler = new McpGatewayHandler(
                new AuditedMcpGatewayService(successfulDelegate(), audit, "server-finance"),
                null,
                false,
                null,
                "server-finance");
        try {
            var response =
                    handler.handle(mcpRequest("tools/call", "{\"name\":\"dangerous\"}", "dangerous", "tool-error"));
            assertThat(response.status()).isEqualTo(200);
            assertThat(JSON.readTree(response.body())
                            .path("result")
                            .path("isError")
                            .asBoolean())
                    .isTrue();
        } finally {
            audit.close();
        }
        assertThat(store.records).hasSize(1);
        assertThat(store.records.getFirst().success()).isTrue();
        assertThat(store.records.getFirst().correlationId()).isEqualTo("tool-error");
    }

    private static GatewayRequest mcpRequest(String method, String params, String name, String correlation)
            throws Exception {
        ObjectNode body =
                JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", method);
        ObjectNode arguments = (ObjectNode) JSON.readTree(params);
        arguments
                .putObject("_meta")
                .put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                .putObject("io.modelcontextprotocol/clientCapabilities");
        body.set("params", arguments);
        var headers = new java.util.LinkedHashMap<String, List<String>>();
        headers.put("content-type", List.of("application/json"));
        headers.put("accept", List.of("application/json, text/event-stream"));
        headers.put("mcp-protocol-version", List.of("2026-07-28"));
        headers.put("mcp-method", List.of(method));
        headers.put("x-correlation-id", List.of(correlation));
        if (name != null) headers.put("mcp-name", List.of(name));
        return new GatewayRequest("POST", "/mcp", null, headers, body.toString().getBytes(StandardCharsets.UTF_8), null)
                .withPrincipal(delegatedRequest().principal());
    }

    @Test
    void recordsAuthoritativeUserAndWorkloadWithoutMcpArguments() throws Exception {
        CapturingStore store = new CapturingStore();
        DataPlaneAuditService dataPlane =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(true));
        McpGatewayService service = new AuditedMcpGatewayService(successfulDelegate(), dataPlane, "server-finance");
        ObjectNode params = JSON.createObjectNode();
        params.putObject("arguments").put("employee", "alice").put("password", "must-never-enter-audit");

        service.callTool("finance.payroll.read", params, delegatedRequest());

        dataPlane.close();

        assertThat(store.records).hasSize(1);
        AuditRecord record = store.records.getFirst();
        assertThat(record.action()).isEqualTo(AuditAction.EXECUTE);
        assertThat(record.resourceType()).isEqualTo("tool");
        assertThat(record.resourceName()).isEqualTo("finance.payroll.read");
        assertThat(record.userId()).isEqualTo("user-1");
        JsonNode context = JSON.readTree(record.contextJson());
        assertThat(context.path("mcp_method").asText()).isEqualTo("tools/call");
        assertThat(context.path("server_id").asText()).isEqualTo("server-finance");
        assertThat(context.path("_actor").path("delegated").asBoolean()).isTrue();
        assertThat(context.path("_actor").path("user").path("id").asText()).isEqualTo("user-1");
        assertThat(context.path("_actor").path("workload").path("id").asText()).isEqualTo("workload-finance");
        assertThat(context.path("_actor").path("workload").path("kind").asText())
                .isEqualTo("agent");
        assertThat(record.contextJson()).doesNotContain("must-never-enter-audit", "\"arguments\"");
    }

    @Test
    void failureAuditNeverCopiesExceptionMessageOrSecretArguments() {
        CapturingStore store = new CapturingStore();
        DataPlaneAuditService dataPlane =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(true));
        McpGatewayService service = new AuditedMcpGatewayService(failingDelegate(), dataPlane, null);
        ObjectNode params = JSON.createObjectNode();
        params.putObject("arguments").put("token", "top-secret-token");

        assertThatThrownBy(() -> service.callTool("dangerous", params, delegatedRequest()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("top-secret-token");

        dataPlane.close();

        AuditRecord record = store.records.getFirst();
        assertThat(record.success()).isFalse();
        assertThat(record.errorMessage()).isEqualTo("MCP operation failed: IllegalStateException");
        assertThat(record.contextJson()).doesNotContain("top-secret-token");
    }

    @Test
    void resourceAuditStoresOnlyUriFingerprint() throws Exception {
        CapturingStore store = new CapturingStore();
        DataPlaneAuditService dataPlane =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(true));
        McpGatewayService service = new AuditedMcpGatewayService(successfulDelegate(), dataPlane, null);
        String uri = "https://internal.example/employees/alice?token=secret";

        service.readResource(uri, JSON.createObjectNode(), delegatedRequest());

        dataPlane.close();

        AuditRecord record = store.records.getFirst();
        assertThat(record.resourceId()).startsWith("sha256:");
        assertThat(record.resourceName()).isNull();
        assertThat(record.contextJson()).doesNotContain(uri, "token=secret");
    }

    @Test
    void disabledAuditAddsNoDurableWrites() throws Exception {
        CapturingStore store = new CapturingStore();
        DataPlaneAuditService dataPlane =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(false));
        new AuditedMcpGatewayService(successfulDelegate(), dataPlane, null).listTools(delegatedRequest());
        dataPlane.close();
        assertThat(store.records).isEmpty();
    }

    @Test
    void capacityReservationRetriesFromTheWitnessAndStopsAtCapacity() {
        var pending = new java.util.concurrent.atomic.AtomicInteger(1);
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        // The caller sampled 0 while the count is already 1. The exchange returns 1 as its witness.
        // With one slot there is no room behind the witness, so the reservation is refused.
        assertThat(DataPlaneAuditService.reserve(pending, 1, 0, closed)).isFalse();
        assertThat(pending).hasValue(1);
        // With two slots the retry reserves from the witnessed count.
        assertThat(DataPlaneAuditService.reserve(pending, 2, 0, closed)).isTrue();
        assertThat(pending).hasValue(2);
        // A later reservation at capacity is refused and leaves the count unchanged.
        assertThat(DataPlaneAuditService.reserve(pending, 2, 0, closed)).isFalse();
        assertThat(pending).hasValue(2);
    }

    @Test
    void capacityReservationRefusesOnceClosedWithoutChangingTheCount() {
        var pending = new java.util.concurrent.atomic.AtomicInteger();
        var closed = new java.util.concurrent.atomic.AtomicBoolean(true);
        assertThat(DataPlaneAuditService.reserve(pending, 4, 0, closed)).isFalse();
        assertThat(pending).hasValue(0);
        closed.set(false);
        assertThat(DataPlaneAuditService.reserve(pending, 4, 0, closed)).isTrue();
        assertThat(pending).hasValue(1);
        closed.set(true);
        assertThat(DataPlaneAuditService.reserve(pending, 4, 1, closed)).isFalse();
        assertThat(pending).hasValue(1);
    }

    private static GatewayRequest delegatedRequest() {
        Principal principal = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("tools.execute", "resources.read"),
                Map.of(),
                Set.of("finance"),
                false,
                new UserIdentity("user-1", "alice", "alice@example.com", "Alice"),
                new WorkloadIdentity(
                        "workload-finance", WorkloadKind.AGENT, "finance-agent", Set.of("server-finance")));
        return new GatewayRequest(
                        "POST",
                        "/servers/server-finance/mcp",
                        null,
                        Map.of(
                                "authorization",
                                List.of("Bearer user-secret"),
                                "clever-workload-authorization",
                                List.of("Bearer workload-secret")),
                        new byte[0],
                        null)
                .withPrincipal(principal);
    }

    private static McpGatewayService successfulDelegate() {
        return new McpGatewayService() {
            @Override
            public ObjectNode capabilities() {
                ObjectNode capabilities = JSON.createObjectNode();
                capabilities.putObject("tools");
                return capabilities;
            }

            @Override
            public ArrayNode listTools(GatewayRequest request) {
                return JSON.createArrayNode();
            }

            @Override
            public ArrayNode listResources(GatewayRequest request) {
                return JSON.createArrayNode();
            }

            @Override
            public ArrayNode listPrompts(GatewayRequest request) {
                return JSON.createArrayNode();
            }

            @Override
            public JsonNode callTool(String name, JsonNode params, GatewayRequest request) {
                ObjectNode result = JSON.createObjectNode().put("isError", true);
                result.putArray("content").addObject().put("type", "text").put("text", "Tool failed");
                return result;
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
                return complete();
            }

            @Override
            public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) {
                return complete();
            }

            @Override
            public JsonNode getTask(JsonNode params, GatewayRequest request) {
                return complete();
            }

            @Override
            public JsonNode updateTask(JsonNode params, GatewayRequest request) {
                return complete();
            }

            @Override
            public JsonNode cancelTask(JsonNode params, GatewayRequest request) {
                return complete();
            }
        };
    }

    private static McpGatewayService failingDelegate() {
        McpGatewayService base = successfulDelegate();
        return new McpGatewayService() {
            @Override
            public ObjectNode capabilities() {
                return base.capabilities();
            }

            @Override
            public ArrayNode listTools(GatewayRequest request) throws Exception {
                return base.listTools(request);
            }

            @Override
            public ArrayNode listResources(GatewayRequest request) throws Exception {
                return base.listResources(request);
            }

            @Override
            public ArrayNode listPrompts(GatewayRequest request) throws Exception {
                return base.listPrompts(request);
            }

            @Override
            public JsonNode callTool(String name, JsonNode params, GatewayRequest request) {
                throw new IllegalStateException("upstream failed with token=top-secret-token");
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
                return base.readResource(uri, params, request);
            }

            @Override
            public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
                return base.getPrompt(name, params, request);
            }

            @Override
            public JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception {
                return base.getTask(params, request);
            }

            @Override
            public JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception {
                return base.updateTask(params, request);
            }

            @Override
            public JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception {
                return base.cancelTask(params, request);
            }
        };
    }

    private static ObjectNode complete() {
        return JSON.createObjectNode().put("resultType", "complete");
    }

    private static final class CapturingStore implements AuditTrailStore {
        private final List<AuditRecord> records = new ArrayList<>();

        @Override
        public void append(AuditRecord record) {
            records.add(record);
        }

        @Override
        public Optional<AuditRecord> get(String id) {
            return records.stream().filter(record -> record.id().equals(id)).findFirst();
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.copyOf(records);
        }
    }
}
