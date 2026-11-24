package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class McpAppsBoundedResourceLookupTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String URI = "ui://weather/dashboard";

    @Test
    void scopedFallbackUsesIndexedUriLookupAndServerToolIdsInsteadOfGlobalCatalogScans() throws Exception {
        GatewayRecord gateway = gateway();
        ToolRecord tool = tool(gateway.id());
        AtomicInteger inactiveUriLookups = new AtomicInteger();
        AtomicInteger toolLookups = new AtomicInteger();
        RegistryStore store = new RegistryStore() {
            @Override
            public List<GatewayRecord> listGateways() {
                return List.of(gateway);
            }

            @Override
            public Optional<GatewayRecord> getGateway(String id) {
                return gateway.id().equals(id) ? Optional.of(gateway) : Optional.empty();
            }

            @Override
            public GatewayRecord createGateway(GatewayRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public GatewayRecord updateGateway(GatewayRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean deleteGateway(String id) {
                return false;
            }

            @Override
            public void replaceSnapshot(
                    String gatewayId,
                    List<ToolRecord> tools,
                    List<ResourceRecord> resources,
                    List<PromptRecord> prompts) {}

            @Override
            public List<ToolRecord> listTools() {
                throw new AssertionError("scoped AppBridge fallback must not scan all tools");
            }

            @Override
            public List<ToolRecord> listTools(boolean includeInactive) {
                throw new AssertionError("scoped AppBridge fallback must not scan all tools");
            }

            @Override
            public Optional<ToolRecord> getTool(String id) {
                toolLookups.incrementAndGet();
                return tool.id().equals(id) ? Optional.of(tool) : Optional.empty();
            }

            @Override
            public List<ResourceRecord> listResources() {
                throw new AssertionError("scoped AppBridge fallback must not scan all resources");
            }

            @Override
            public List<ResourceRecord> listResources(boolean includeInactive) {
                throw new AssertionError("scoped AppBridge fallback must not scan all resources");
            }

            @Override
            public Optional<ResourceRecord> getResource(String id) {
                return Optional.empty();
            }

            @Override
            public List<PromptRecord> listPrompts() {
                return List.of();
            }

            @Override
            public List<PromptRecord> listPrompts(boolean includeInactive) {
                return List.of();
            }

            @Override
            public Optional<PromptRecord> getPrompt(String id) {
                return Optional.empty();
            }

            @Override
            public List<ToolRecord> findToolsByName(String name) {
                return List.of();
            }

            @Override
            public List<ResourceRecord> findResourcesByUri(String uri) {
                return List.of();
            }

            @Override
            public List<ResourceRecord> findResourcesByUri(String uri, boolean includeInactive) {
                assertThat(includeInactive).isTrue();
                assertThat(uri).isEqualTo(URI);
                inactiveUriLookups.incrementAndGet();
                return List.of();
            }

            @Override
            public List<PromptRecord> findPromptsByName(String name) {
                return List.of();
            }
        };

        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                store,
                null,
                disabledTasks(),
                null,
                server(tool.id()),
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true),
                PluginPipeline.disabled());

        assertThatCode(() -> service.validateAppResourceAccess(URI, request())).doesNotThrowAnyException();
        assertThat(inactiveUriLookups).hasValue(1);
        assertThat(toolLookups).hasValue(1);
    }

    private static GatewayRecord gateway() {
        return new GatewayRecord(
                "gateway-1",
                "gateway",
                "http://example.test/mcp",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                Map.of(),
                List.of(),
                1,
                1,
                1,
                1,
                0,
                0);
    }

    private static ToolRecord tool(String gatewayId) {
        ObjectNode meta = JSON.createObjectNode();
        meta.putObject("ui").put("resourceUri", URI);
        return new ToolRecord(
                "tool-1",
                gatewayId,
                "weather",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                meta,
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                1,
                1,
                1);
    }

    private static ServerRecord server(String toolId) {
        return new ServerRecord(
                "server-1",
                "app-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                Set.of(toolId),
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
    }

    private static GatewayRequest request() {
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/bridge-1/rpc",
                        null,
                        Map.of(),
                        new byte[0],
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(Principal.bootstrap());
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }
}
