package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.CredentialType;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsUnlistedResourceRoutingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String URI = "ui://weather/dashboard";

    @Test
    void appResourceCanResolveThroughUniqueToolLinkageWhenResourcesListOmittedIt() throws Exception {
        ToolRecord linked = tool("tool-1", "gateway-1", URI);
        RegistryMcpGatewayService service = service(
                new FixedRegistry(List.of(gateway("gateway-1")), List.of(linked), List.of()),
                server(Set.of(linked.id()), Set.of()));

        assertThat(service.capabilities().has("resources")).isTrue();
        assertThatCode(() -> service.validateAppResourceAccess(URI, request())).doesNotThrowAnyException();
    }

    @Test
    void linkageOutsideCurrentVirtualServerDoesNotCreateImplicitResourceAccess() throws Exception {
        ToolRecord linked = tool("tool-1", "gateway-1", URI);
        RegistryMcpGatewayService service = service(
                new FixedRegistry(List.of(gateway("gateway-1")), List.of(linked), List.of()),
                server(Set.of(), Set.of()));

        assertUnknown(service);
    }

    @Test
    void knownResourceExcludedFromVirtualServerCannotBeRecoveredThroughToolLinkage() throws Exception {
        ToolRecord linked = tool("tool-1", "gateway-1", URI);
        ResourceRecord known = resource("resource-1", "gateway-1", true);
        RegistryMcpGatewayService service = service(
                new FixedRegistry(List.of(gateway("gateway-1")), List.of(linked), List.of(known)),
                server(Set.of(linked.id()), Set.of()));

        assertUnknown(service);
    }

    @Test
    void inactiveKnownResourceStillPreventsToolLinkageFallback() throws Exception {
        ToolRecord linked = tool("tool-1", "gateway-1", URI);
        ResourceRecord inactive = resource("resource-1", "gateway-1", false);
        RegistryMcpGatewayService service = service(
                new FixedRegistry(List.of(gateway("gateway-1")), List.of(linked), List.of(inactive)),
                server(Set.of(linked.id()), Set.of()));

        assertUnknown(service);
    }

    @Test
    void explicitlyAssociatedKnownResourceKeepsNormalResourceResolution() throws Exception {
        ToolRecord linked = tool("tool-1", "gateway-1", URI);
        ResourceRecord known = resource("resource-1", "gateway-1", true);
        RegistryMcpGatewayService service = service(
                new FixedRegistry(List.of(gateway("gateway-1")), List.of(linked), List.of(known)),
                server(Set.of(linked.id()), Set.of(known.id())));

        assertThatCode(() -> service.validateAppResourceAccess(URI, request())).doesNotThrowAnyException();
    }

    @Test
    void explicitAndUnlistedLinkedProvidersWithSameUriRemainAmbiguous() throws Exception {
        ResourceRecord explicit = resource("resource-1", "gateway-1", true);
        ToolRecord linked = tool("tool-2", "gateway-2", URI);
        RegistryMcpGatewayService service = service(
                new FixedRegistry(
                        List.of(gateway("gateway-1"), gateway("gateway-2")), List.of(linked), List.of(explicit)),
                server(Set.of(linked.id()), Set.of(explicit.id())));

        assertThatThrownBy(() -> service.validateAppResourceAccess(URI, request()))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32002));
    }

    @Test
    void inaccessibleCurrentLinkedGatewayDoesNotCreateFalseAmbiguityForExplicitResource() throws Exception {
        ResourceRecord explicit = resource("resource-1", "gateway-1", true);
        ToolRecord staleLinked = tool("tool-2", "gateway-2", URI);
        GatewayRecord restricted = gateway("gateway-2", Visibility.TEAM, "team-b", "owner-b");
        RegistryMcpGatewayService service = service(
                new FixedRegistry(List.of(gateway("gateway-1"), restricted), List.of(staleLinked), List.of(explicit)),
                server(Set.of(staleLinked.id()), Set.of(explicit.id())));
        Principal principal =
                new Principal("user-1", CredentialType.API_TOKEN, Set.of("resources.read"), Set.of(), false);

        assertThatCode(() -> service.validateAppResourceAccess(URI, request(principal)))
                .doesNotThrowAnyException();
    }

    @Test
    void sameUnlistedUriAcrossTwoLinkedGatewaysRemainsAmbiguous() throws Exception {
        ToolRecord first = tool("tool-1", "gateway-1", URI);
        ToolRecord second = tool("tool-2", "gateway-2", URI);
        RegistryMcpGatewayService service = service(
                new FixedRegistry(
                        List.of(gateway("gateway-1"), gateway("gateway-2")), List.of(first, second), List.of()),
                server(Set.of(first.id(), second.id()), Set.of()));

        assertThatThrownBy(() -> service.validateAppResourceAccess(URI, request()))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32002));
    }

    private static void assertUnknown(RegistryMcpGatewayService service) {
        assertThatThrownBy(() -> service.validateAppResourceAccess(URI, request()))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
    }

    private static RegistryMcpGatewayService service(RegistryStore store, ServerRecord server) {
        return new RegistryMcpGatewayService(
                store,
                null,
                disabledTasks(),
                null,
                server,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true),
                PluginPipeline.disabled());
    }

    private static ToolRecord tool(String id, String gatewayId, String resourceUri) {
        ObjectNode meta = JSON.createObjectNode();
        ObjectNode ui = meta.putObject("ui");
        ui.put("resourceUri", resourceUri);
        ui.putArray("visibility").add("model");
        return new ToolRecord(
                id,
                gatewayId,
                "tool-" + id,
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

    private static ResourceRecord resource(String id, String gatewayId, boolean enabled) {
        return new ResourceRecord(
                id,
                gatewayId,
                URI,
                id,
                null,
                McpAppsPolicy.RESOURCE_MIME_TYPE,
                null,
                enabled,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                1,
                1,
                1);
    }

    private static GatewayRecord gateway(String id) {
        return gateway(id, Visibility.PUBLIC, null, "bootstrap");
    }

    private static GatewayRecord gateway(String id, Visibility visibility, String teamId, String ownerId) {
        return new GatewayRecord(
                id,
                id,
                "http://example.test/mcp",
                "streamable_http",
                "open",
                null,
                true,
                visibility,
                teamId,
                ownerId,
                Map.of(),
                List.of(),
                1,
                1,
                1,
                1,
                0,
                0);
    }

    private static ServerRecord server(Set<String> toolIds, Set<String> resourceIds) {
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
                toolIds,
                resourceIds,
                Set.of(),
                Set.of(),
                1,
                1,
                1);
    }

    private static GatewayRequest request() {
        return request(Principal.bootstrap());
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/bridge-1/rpc",
                        null,
                        Map.of(),
                        new byte[0],
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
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

    private static final class FixedRegistry implements RegistryStore {
        private final List<GatewayRecord> gateways;
        private final List<ToolRecord> tools;
        private final List<ResourceRecord> resources;

        private FixedRegistry(List<GatewayRecord> gateways, List<ToolRecord> tools, List<ResourceRecord> resources) {
            this.gateways = List.copyOf(gateways);
            this.tools = List.copyOf(tools);
            this.resources = List.copyOf(resources);
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return gateways;
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return gateways.stream().filter(gateway -> gateway.id().equals(id)).findFirst();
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
                String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {}

        @Override
        public List<ToolRecord> listTools() {
            return tools.stream().filter(ToolRecord::enabled).toList();
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return includeInactive ? tools : listTools();
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tools.stream().filter(tool -> tool.id().equals(id)).findFirst();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return resources.stream().filter(ResourceRecord::enabled).toList();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return includeInactive ? resources : listResources();
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return resources.stream()
                    .filter(resource -> resource.id().equals(id))
                    .findFirst();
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
            return resources.stream()
                    .filter(ResourceRecord::enabled)
                    .filter(resource -> resource.uri().equals(uri))
                    .toList();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }
    }
}
