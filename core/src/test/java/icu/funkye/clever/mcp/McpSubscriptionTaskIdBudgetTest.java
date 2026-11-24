package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.subscriptions.SubscriptionFilter;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskCapability;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpSubscriptionTaskIdBudgetTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void ingressAcceptsMaximumTaskIdsButRejectsOneMoreBeforeAnyDispatch() throws Exception {
        McpRequestValidator validator = new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);
        assertThat(validator
                        .validate(request(SubscriptionFilter.MAX_TASK_IDS, false))
                        .method())
                .isEqualTo("subscriptions/listen");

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
    void taskIdLengthIsCheckedAtIngressBeforeAnyDispatcherOrDatabaseWork() throws Exception {
        McpRequestValidator validator = new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);
        String maximal = "t".repeat(SubscriptionFilter.MAX_TASK_ID_CHARS);
        String oversized = maximal + "x";
        assertThat(validator.validate(requestIds(List.of(maximal))).method()).isEqualTo("subscriptions/listen");
        for (List<String> ids :
                List.of(List.of(oversized), List.of("short", oversized), List.of(oversized, oversized))) {
            assertThatThrownBy(() -> validator.validate(requestIds(ids)))
                    .isInstanceOf(McpProtocolException.class)
                    .hasMessageContaining(
                            "taskIds entry exceeds " + SubscriptionFilter.MAX_TASK_ID_CHARS + " characters")
                    .satisfies(error -> {
                        McpProtocolException protocol = (McpProtocolException) error;
                        assertThat(protocol.httpStatus()).isEqualTo(400);
                        assertThat(protocol.rpcCode()).isEqualTo(-32602);
                    });
        }
    }

    @Test
    void internalServiceRejectsOversizedOpaqueIdBeforeTouchingStores() {
        String oversized = "opaque-".repeat(22);
        ObjectNode params = JSON.createObjectNode();
        params.putObject("notifications").putArray("taskIds").add(oversized);
        // No stores exist: a DB query before the length fence would fail
        // differently and expose a new unaudited code path.
        try (SubscriptionService service =
                new SubscriptionService(null, false, null, null, null, null, null, CleverConfig.fromSystem())) {
            assertThatThrownBy(() -> service.listen(
                            JSON.getNodeFactory().textNode("sub-long-id"),
                            params,
                            requestIds(List.of(oversized)).withPrincipal(Principal.bootstrap()),
                            null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining(
                            "taskIds entry exceeds " + SubscriptionFilter.MAX_TASK_ID_CHARS + " characters")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
            assertThat(service.activeSubscriptions()).isZero();
        }
    }

    @Test
    void internalSubscriptionApiRejectsOversizedFilterWithoutAccessingAnyStore() {
        // Deliberately null stores: crossing the resource budget into any
        // Gateway / Task / Journal lookup would fail the test immediately.
        try (SubscriptionService service =
                new SubscriptionService(null, false, null, null, null, null, null, CleverConfig.fromSystem())) {
            for (boolean duplicates : List.of(false, true)) {
                GatewayRequest request =
                        request(SubscriptionFilter.MAX_TASK_IDS + 1, duplicates).withPrincipal(Principal.bootstrap());
                ObjectNode params = JSON.createObjectNode();
                ArrayNode ids = params.putObject("notifications").putArray("taskIds");
                for (int i = 0; i <= SubscriptionFilter.MAX_TASK_IDS; i++) {
                    ids.add(duplicates ? "task-0" : "task-" + i);
                }
                assertThatThrownBy(() ->
                                service.listen(JSON.getNodeFactory().textNode("sub-budget"), params, request, null))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("taskIds exceeds " + SubscriptionFilter.MAX_TASK_IDS)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
            }
            assertThat(service.activeSubscriptions()).isZero();
        }
    }

    private static GatewayRequest request(int count, boolean duplicates) {
        java.util.ArrayList<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) ids.add(duplicates ? "task-0" : "task-" + i);
        return requestIds(ids);
    }

    private static GatewayRequest requestIds(List<String> taskIds) {
        ObjectNode params = JSON.createObjectNode();
        ArrayNode ids = params.putObject("notifications").putArray("taskIds");
        taskIds.forEach(ids::add);

        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putObject(TaskCapability.EXTENSION_ID);

        ObjectNode rpc = JSON.createObjectNode()
                .put("jsonrpc", "2.0")
                .put("id", "sub-budget")
                .put("method", "subscriptions/listen");
        rpc.set("params", params);
        Map<String, List<String>> headers = Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json, text/event-stream"),
                "mcp-protocol-version", List.of(McpGatewayHandler.PROTOCOL_VERSION),
                "mcp-method", List.of("subscriptions/listen"));
        return new GatewayRequest("POST", "/mcp", null, headers, rpc.toString().getBytes(StandardCharsets.UTF_8), null);
    }
}
