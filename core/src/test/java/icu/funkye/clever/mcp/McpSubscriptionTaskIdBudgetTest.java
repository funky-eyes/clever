package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.subscriptions.SubscriptionFilter;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskCapability;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpSubscriptionTaskIdBudgetTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void ingressAcceptsMaximumTaskIdsButRejectsOneMoreBeforeAnyDispatch() throws Exception {
        McpRequestValidator validator = new McpRequestValidator(
                JSON, McpGatewayHandler.PROTOCOL_VERSION);
        assertThat(validator.validate(request(SubscriptionFilter.MAX_TASK_IDS, false))
                .method()).isEqualTo("subscriptions/listen");

        for (boolean duplicates : List.of(false, true)) {
            GatewayRequest tooMany = request(SubscriptionFilter.MAX_TASK_IDS + 1, duplicates);
            assertThatThrownBy(() -> validator.validate(tooMany))
                    .isInstanceOf(McpProtocolException.class)
                    .hasMessageContaining("taskIds exceeds " + SubscriptionFilter.MAX_TASK_IDS)
                    .satisfies(error -> {
                        McpProtocolException protocol = (McpProtocolException) error;
                        assertThat(protocol.httpStatus()).isEqualTo(400);
                        assertThat(protocol.rpcCode()).isEqualTo(-32602);
                    });
        }
    }

    @Test
    void internalSubscriptionApiRejectsOversizedFilterWithoutAccessingAnyStore() {
        // Deliberately null stores: crossing the resource budget into any
        // Gateway / Task / Journal lookup would fail the test immediately.
        try (SubscriptionService service = new SubscriptionService(
                null, false, null, null, null, null, null, CleverConfig.fromSystem())) {
            for (boolean duplicates : List.of(false, true)) {
                GatewayRequest request = request(SubscriptionFilter.MAX_TASK_IDS + 1, duplicates)
                        .withPrincipal(Principal.bootstrap());
                ObjectNode params = JSON.createObjectNode();
                ArrayNode ids = params.putObject("notifications").putArray("taskIds");
                for (int i = 0; i <= SubscriptionFilter.MAX_TASK_IDS; i++) {
                    ids.add(duplicates ? "task-0" : "task-" + i);
                }
                assertThatThrownBy(() -> service.listen(
                        JSON.getNodeFactory().textNode("sub-budget"), params, request, null))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("taskIds exceeds " + SubscriptionFilter.MAX_TASK_IDS)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
            }
            assertThat(service.activeSubscriptions()).isZero();
        }
    }

    private static GatewayRequest request(int count, boolean duplicates) {
        ObjectNode params = JSON.createObjectNode();
        ArrayNode ids = params.putObject("notifications").putArray("taskIds");
        for (int i = 0; i < count; i++) ids.add(duplicates ? "task-0" : "task-" + i);

        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions").putObject(TaskCapability.EXTENSION_ID);

        ObjectNode rpc = JSON.createObjectNode().put("jsonrpc", "2.0")
                .put("id", "sub-budget").put("method", "subscriptions/listen");
        rpc.set("params", params);
        Map<String, List<String>> headers = Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json, text/event-stream"),
                "mcp-protocol-version", List.of(McpGatewayHandler.PROTOCOL_VERSION),
                "mcp-method", List.of("subscriptions/listen"));
        return new GatewayRequest("POST", "/mcp", null, headers,
                rpc.toString().getBytes(StandardCharsets.UTF_8), null);
    }
}
