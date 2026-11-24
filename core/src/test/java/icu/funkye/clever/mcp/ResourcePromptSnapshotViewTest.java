package icu.funkye.clever.mcp;

import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.AuditTrailStore;
import icu.funkye.clever.audit.AuditedMcpGatewayService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourcePromptSnapshotViewTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void handlerAndAuditWrapperPreserveTheExactInitialViewForAllFourMethods() throws Exception {
        McpSnapshotAccess.View view = view();
        AtomicReference<McpSnapshotAccess.View> observed = new AtomicReference<>();
        AtomicInteger auditWrites = new AtomicInteger();
        AuditTrailStore auditStore = (AuditTrailStore) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {AuditTrailStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("append")) {
                        auditWrites.incrementAndGet();
                        return null;
                    }
                    throw new AssertionError("Unexpected audit operation: " + method.getName());
                });
        var audit =
                new DataPlaneAuditService(new AuditTrailService(auditStore, null), new DataPlaneAuditSettings(true));
        var service = new AuditedMcpGatewayService(new SnapshotService(observed), audit, null);
        var handler = new McpGatewayHandler(
                service,
                null,
                false,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                PluginPipeline.disabled(),
                request -> view);

        for (String method : List.of("resources/list", "prompts/list", "resources/read", "prompts/get")) {
            observed.set(null);
            var response = handler.handle(request(method));
            assertThat(JSON.readTree(response.body()).has("result"))
                    .as(method + ": " + new String(response.body(), StandardCharsets.UTF_8))
                    .isTrue();
            assertThat(observed.get()).as(method).isSameAs(view);
        }
        audit.close();
        assertThat(auditWrites).hasValue(4);
    }

    @Test
    void legacyImplementationsRejectNonNullViewsButKeepNullBehavior() throws Exception {
        var service = McpGatewayService.empty(JSON);
        var request = request("resources/list");
        var view = view();
        assertThat(service.listResources(request, null)).isEmpty();
        assertThat(service.listResourceTemplates(request, null)).isEmpty();
        assertThat(service.listPrompts(request, null)).isEmpty();
        assertThatThrownBy(() -> service.readResource("x", JSON.createObjectNode(), request, null))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.getPrompt("x", JSON.createObjectNode(), request, null))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.listResources(request, view)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.listResourceTemplates(request, view))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.listPrompts(request, view)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.readResource("x", JSON.createObjectNode(), request, view))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.getPrompt("x", JSON.createObjectNode(), request, view))
                .isInstanceOf(IllegalStateException.class);
    }

    private static McpSnapshotAccess.View view() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:resource_prompt_view_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
        var snapshot = new JdbcCompositeSnapshotLoader(
                        dataSource,
                        SecretCipher.fromBase64(Optional.empty()),
                        new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false),
                        false)
                .load();
        return new McpSnapshotAccess.View(snapshot, Principal.bootstrap());
    }

    private static GatewayRequest request(String method) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(
                "_meta",
                Map.of(
                        "io.modelcontextprotocol/protocolVersion",
                        "2026-07-28",
                        "io.modelcontextprotocol/clientCapabilities",
                        Map.of()));
        if (method.equals("resources/read")) params.put("uri", "test://resource");
        if (method.equals("prompts/get")) params.put("name", "example");
        byte[] body = JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params));
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("content-type", List.of("application/json"));
        headers.put("accept", List.of("application/json, text/event-stream"));
        headers.put("mcp-protocol-version", List.of("2026-07-28"));
        headers.put("mcp-method", List.of(method));
        if (method.equals("resources/read")) headers.put("mcp-name", List.of("test://resource"));
        if (method.equals("prompts/get")) headers.put("mcp-name", List.of("example"));
        return new GatewayRequest("POST", "/mcp", "", headers, body, null);
    }

    private static final class SnapshotService implements McpGatewayService {
        private final AtomicReference<McpSnapshotAccess.View> observed;
        private final McpGatewayService legacy = McpGatewayService.empty(JSON);

        SnapshotService(AtomicReference<McpSnapshotAccess.View> observed) {
            this.observed = observed;
        }

        public ObjectNode capabilities() {
            return legacy.capabilities();
        }

        public ArrayNode listTools(GatewayRequest request) throws Exception {
            return legacy.listTools(request);
        }

        public ArrayNode listResources(GatewayRequest request) {
            throw new AssertionError("legacy resource list");
        }

        public ArrayNode listPrompts(GatewayRequest request) {
            throw new AssertionError("legacy prompt list");
        }

        public JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception {
            return legacy.callTool(name, params, request);
        }

        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            throw new AssertionError("legacy resource read");
        }

        public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) {
            throw new AssertionError("legacy prompt read");
        }

        public JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception {
            return legacy.getTask(params, request);
        }

        public JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception {
            return legacy.updateTask(params, request);
        }

        public JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception {
            return legacy.cancelTask(params, request);
        }

        public ArrayNode listResources(GatewayRequest request, McpSnapshotAccess.View view) {
            observed.set(view);
            return JSON.createArrayNode();
        }

        public ArrayNode listPrompts(GatewayRequest request, McpSnapshotAccess.View view) {
            observed.set(view);
            return JSON.createArrayNode();
        }

        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request, McpSnapshotAccess.View view) {
            observed.set(view);
            ObjectNode result = JSON.createObjectNode();
            result.putArray("contents").addObject().put("uri", uri).put("text", "ok");
            return result;
        }

        public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request, McpSnapshotAccess.View view) {
            observed.set(view);
            ObjectNode result = JSON.createObjectNode();
            result.putArray("messages");
            return result;
        }
    }
}
