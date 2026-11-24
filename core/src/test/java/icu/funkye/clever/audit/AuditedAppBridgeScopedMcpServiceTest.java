package icu.funkye.clever.audit;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserIdentity;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcpapps.AppBridgeScopedMcpService;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditedAppBridgeScopedMcpServiceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void auditsContentAccessAndToolFailureButNotDiscoveryOrSessionPolicyChecks() throws Exception {
        List<Object> records = new java.util.concurrent.CopyOnWriteArrayList<>();
        DataPlaneAuditService audit = audit(records);
        RecordingDelegate delegate = new RecordingDelegate();
        AuditedAppBridgeScopedMcpService service = new AuditedAppBridgeScopedMcpService(delegate, audit, "server-1");
        GatewayRequest request = request(delegatedPrincipal());

        service.listResources(request);
        service.listAppTools(request);
        service.listPrompts(request);
        service.listAppResourceTemplates(request);
        service.validateAppResourceAccess("ui://widgets/main", request);
        assertThat(delegate.resourcePolicyChecks).isEqualTo(1);
        assertThat(records).isEmpty();

        JsonNode resource = service.readAppResource(
                "ui://widgets/main", JSON.createObjectNode().put("uri", "ui://widgets/main"), request);
        assertThat(resource.path("contents").isArray()).isTrue();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (records.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(records).hasSize(1);
        assertThat(recordContains(records.get(0), "resources/read")).isTrue();
        AuditRecord resourceRead = (AuditRecord) records.get(0);
        assertThat(resourceRead.resourceId()).startsWith("sha256:");
        assertThat(resourceRead.resourceId()).doesNotContain("ui://widgets/main");
        assertThat(resourceRead.resourceName()).isNull();
        assertThat(recordContains(records.get(0), "workload-a")).isTrue();
        assertThat(recordContains(records.get(0), "success")).isTrue();

        delegate.failTool = true;
        assertThatThrownBy(() ->
                        service.callAppTool("dangerous", JSON.createObjectNode().putObject("arguments"), request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("tool failed");

        audit.close();
        assertThat(records).hasSize(2);
        AuditRecord toolFailure = (AuditRecord) records.get(1);
        assertThat(recordContains(toolFailure, "tools/call")).isTrue();
        assertThat(toolFailure.resourceName()).isEqualTo("dangerous");
        assertThat(recordContains(toolFailure, "workload-a")).isTrue();
        assertThat(toolFailure.success()).isFalse();
        assertThat(toolFailure.errorMessage()).contains("McpServiceException");
        assertThat(delegate.toolCalls).isEqualTo(1);
    }

    private static DataPlaneAuditService audit(List<Object> records) {
        AuditTrailStore store = (AuditTrailStore) Proxy.newProxyInstance(
                AuditTrailStore.class.getClassLoader(),
                new Class<?>[] {AuditTrailStore.class},
                (proxy, method, args) -> {
                    if ("append".equals(method.getName()) && args != null && args.length > 0) {
                        records.add(args[0]);
                        if (method.getReturnType().isInstance(args[0])) return args[0];
                    }
                    return defaultValue(method.getReturnType());
                });
        IdentityStore identities = (IdentityStore) Proxy.newProxyInstance(
                IdentityStore.class.getClassLoader(),
                new Class<?>[] {IdentityStore.class},
                (proxy, method, args) -> defaultValue(method.getReturnType()));
        AuditTrailService trail = new AuditTrailService(store, identities, new PlatformRuntimeMetrics());
        return new DataPlaneAuditService(trail, new DataPlaneAuditSettings(true));
    }

    private static Object defaultValue(Class<?> type) {
        if (type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        if (type == char.class) return '\0';
        if (Optional.class.isAssignableFrom(type)) return Optional.empty();
        if (List.class.isAssignableFrom(type)) return List.of();
        if (Set.class.isAssignableFrom(type)) return Set.of();
        if (Map.class.isAssignableFrom(type)) return Map.of();
        return null;
    }

    private static boolean recordContains(Object record, String expected) throws Exception {
        if (record == null) return false;
        if (String.valueOf(record).contains(expected)) return true;
        for (var method : record.getClass().getMethods()) {
            if (method.getParameterCount() != 0 || method.getDeclaringClass() == Object.class) continue;
            try {
                Object value = method.invoke(record);
                if (value != null && String.valueOf(value).contains(expected)) return true;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // Probe all record accessors; one inaccessible/computed accessor must not hide the rest.
            }
        }
        return false;
    }

    private static GatewayRequest request(Principal principal) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1}";
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/bridge-1/rpc",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234),
                        Map.of("id", "bridge-1"))
                .withPrincipal(principal);
    }

    private static Principal delegatedPrincipal() {
        UserIdentity user = new UserIdentity("user-1", "user", "user@example.test", "Test User");
        WorkloadIdentity workload =
                new WorkloadIdentity("workload-a", WorkloadKind.AGENT, "agent-a", Set.of("server-1"));
        return new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("resources.read", "tools.execute", "servers.use"),
                Map.of(),
                Set.of(),
                false,
                user,
                workload);
    }

    private static final class RecordingDelegate implements AppBridgeScopedMcpService {
        int toolCalls;
        int resourcePolicyChecks;
        boolean failTool;

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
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
        public ArrayNode listAppResourceTemplates(GatewayRequest request) {
            return JSON.createArrayNode();
        }

        @Override
        public void validateAppResourceAccess(String uri, GatewayRequest request) {
            resourcePolicyChecks++;
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            return resource(uri);
        }

        @Override
        public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) {
            return resource(uri);
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception {
            toolCalls++;
            if (failTool) throw new McpServiceException(-32603, "tool failed");
            return JSON.createObjectNode().put("called", name);
        }

        private static JsonNode resource(String uri) {
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents").addObject();
            content.put("uri", uri);
            content.put("mimeType", "text/html;profile=mcp-app");
            content.put("text", "<html>app</html>");
            return result;
        }
    }
}
