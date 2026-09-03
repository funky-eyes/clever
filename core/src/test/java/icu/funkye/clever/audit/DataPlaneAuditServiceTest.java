package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AgentPrincipal;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpGatewayService;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DataPlaneAuditServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void recordsAuthoritativeHumanAndAgentWithoutMcpArguments() throws Exception {
        CapturingStore store = new CapturingStore();
        AuditTrailService trail = new AuditTrailService(store, null);
        DataPlaneAuditService dataPlane = new DataPlaneAuditService(trail, new DataPlaneAuditSettings(true));
        McpGatewayService service = new AuditedMcpGatewayService(successfulDelegate(), dataPlane, "server-finance");
        GatewayRequest request = dualRequest();
        ObjectNode params = JSON.createObjectNode();
        params.putObject("arguments")
                .put("employee", "alice")
                .put("password", "must-never-enter-audit");

        service.callTool("finance.payroll.read", params, request);

        assertThat(store.records).hasSize(1);
        AuditRecord record = store.records.getFirst();
        assertThat(record.action()).isEqualTo(AuditAction.EXECUTE);
        assertThat(record.resourceType()).isEqualTo("tool");
        assertThat(record.resourceName()).isEqualTo("finance.payroll.read");
        assertThat(record.userId()).isEqualTo("user-1");
        assertThat(record.agentId()).isEqualTo("agent-jti-1");
        assertThat(record.agentName()).isEqualTo("finance-agent");

        JsonNode context = JSON.readTree(record.contextJson());
        assertThat(context.path("mcp_method").asText()).isEqualTo("tools/call");
        assertThat(context.path("server_id").asText()).isEqualTo("server-finance");
        assertThat(context.path("agent_id").asText()).isEqualTo("agent-jti-1");
        assertThat(context.path("agent_name").asText()).isEqualTo("finance-agent");
        assertThat(context.path("identity_mode").asText()).isEqualTo("dual");
        assertThat(record.contextJson()).doesNotContain("alice", "must-never-enter-audit", "arguments");
    }

    @Test
    void failureAuditDoesNotCopyExceptionMessageOrSecretPayload() {
        CapturingStore store = new CapturingStore();
        AuditTrailService trail = new AuditTrailService(store, null);
        DataPlaneAuditService dataPlane = new DataPlaneAuditService(trail, new DataPlaneAuditSettings(true));
        McpGatewayService service = new AuditedMcpGatewayService(failingDelegate(), dataPlane, null);
        ObjectNode params = JSON.createObjectNode();
        params.putObject("arguments").put("token", "top-secret-token");

        assertThatThrownBy(() -> service.callTool("dangerous", params, dualRequest()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("top-secret-token");

        assertThat(store.records).hasSize(1);
        AuditRecord record = store.records.getFirst();
        assertThat(record.success()).isFalse();
        assertThat(record.errorMessage()).isEqualTo("MCP operation failed: IllegalStateException");
        assertThat(record.contextJson()).doesNotContain("top-secret-token");
    }

    @Test
    void disabledDataPlaneAuditAddsNoDurableWrites() throws Exception {
        CapturingStore store = new CapturingStore();
        AuditTrailService trail = new AuditTrailService(store, null);
        DataPlaneAuditService dataPlane = new DataPlaneAuditService(trail, new DataPlaneAuditSettings(false));
        McpGatewayService service = new AuditedMcpGatewayService(successfulDelegate(), dataPlane, null);

        service.listTools(dualRequest());

        assertThat(store.records).isEmpty();
    }

    private static GatewayRequest dualRequest() {
        Principal human = new Principal("user-1", CredentialType.SESSION,
                Set.of("tools.execute"), Set.of("finance"), false);
        AgentPrincipal agent = new AgentPrincipal("agent-jti-1", "finance-agent", "issuer-user",
                Set.of("tools.execute"), Set.of("finance"), 10, 20);
        return new GatewayRequest("POST", "/servers/server-finance/mcp", null,
                Map.of("authorization", List.of("Bearer human-secret"),
                        "x-clever-agent-authorization", List.of("Bearer agent-secret")),
                new byte[0], null).withPrincipal(human).withAgentPrincipal(agent);
    }

    private static McpGatewayService successfulDelegate() {
        return new McpGatewayService() {
            @Override public ObjectNode capabilities() { return JSON.createObjectNode(); }
            @Override public ArrayNode listTools(GatewayRequest request) { return JSON.createArrayNode(); }
            @Override public ArrayNode listResources(GatewayRequest request) { return JSON.createArrayNode(); }
            @Override public ArrayNode listPrompts(GatewayRequest request) { return JSON.createArrayNode(); }
            @Override public JsonNode callTool(String name, JsonNode params, GatewayRequest request) {
                return JSON.createObjectNode().put("resultType", "complete");
            }
            @Override public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
                return JSON.createObjectNode().put("resultType", "complete");
            }
            @Override public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) {
                return JSON.createObjectNode().put("resultType", "complete");
            }
            @Override public JsonNode getTask(JsonNode params, GatewayRequest request) {
                return JSON.createObjectNode().put("resultType", "complete");
            }
            @Override public JsonNode updateTask(JsonNode params, GatewayRequest request) {
                return JSON.createObjectNode().put("resultType", "complete");
            }
            @Override public JsonNode cancelTask(JsonNode params, GatewayRequest request) {
                return JSON.createObjectNode().put("resultType", "complete");
            }
        };
    }

    private static McpGatewayService failingDelegate() {
        McpGatewayService base = successfulDelegate();
        return new McpGatewayService() {
            @Override public ObjectNode capabilities() { return base.capabilities(); }
            @Override public ArrayNode listTools(GatewayRequest request) throws Exception { return base.listTools(request); }
            @Override public ArrayNode listResources(GatewayRequest request) throws Exception { return base.listResources(request); }
            @Override public ArrayNode listPrompts(GatewayRequest request) throws Exception { return base.listPrompts(request); }
            @Override public JsonNode callTool(String name, JsonNode params, GatewayRequest request) {
                throw new IllegalStateException("upstream failed with token=top-secret-token");
            }
            @Override public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
                return base.readResource(uri, params, request);
            }
            @Override public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
                return base.getPrompt(name, params, request);
            }
            @Override public JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception { return base.getTask(params, request); }
            @Override public JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception { return base.updateTask(params, request); }
            @Override public JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception { return base.cancelTask(params, request); }
        };
    }

    private static final class CapturingStore implements AuditTrailStore {
        private final List<AuditRecord> records = new ArrayList<>();
        @Override public void append(AuditRecord record) { records.add(record); }
        @Override public Optional<AuditRecord> get(String id) {
            return records.stream().filter(record -> record.id().equals(id)).findFirst();
        }
        @Override public List<AuditRecord> search(AuditQuery query) { return List.copyOf(records); }
    }
}
