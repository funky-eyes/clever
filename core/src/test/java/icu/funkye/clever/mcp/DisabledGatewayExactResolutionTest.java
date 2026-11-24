package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DisabledGatewayExactResolutionTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void directProxySelectorNeverFallsThroughToCollidingCatalogTool() throws Exception {
        GatewayRecord proxy = new GatewayRecord(
                "proxy-1",
                "direct-proxy",
                "http://127.0.0.1:1/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                "system",
                Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
        ToolRecord stale = new ToolRecord(
                "stale-tool",
                proxy.id(),
                "collision",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1L,
                1L,
                0L);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(proxy), List.of(stale), List.of(), List.of()), null, disabledTasks());
        ObjectNode params = JSON.createObjectNode();
        params.putObject("arguments");
        assertThat(service.listTools(request(admin()))).isEmpty();
        GatewayRequest selected =
                request(admin()).withHeaders(Map.of("X-Context-Forge-Gateway-Id", List.of(proxy.id())));
        assertThatThrownBy(() -> service.callTool("collision", params, selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Direct-proxy tools/call is not enabled");
        GatewayRequest duplicate =
                request(admin()).withHeaders(Map.of("X-Context-Forge-Gateway-Id", List.of(proxy.id(), "other")));
        assertThatThrownBy(() -> service.callTool("collision", params, duplicate))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Invalid direct-proxy Gateway selector");
        assertThatThrownBy(() -> service.callTool("collision", params, request(admin())))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    @Test
    void disabledGatewayEntitiesAreUnknownDuringExactResolution() throws Exception {
        ToolRecord tool = new ToolRecord(
                "tool-ghost",
                "g-off",
                "ghost-tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        ResourceRecord resource = new ResourceRecord(
                "resource-ghost",
                "g-off",
                "demo://ghost",
                "ghost-resource",
                null,
                "text/plain",
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        PromptRecord prompt = new PromptRecord(
                "prompt-ghost",
                "g-off",
                "ghost-prompt",
                null,
                JSON.createArrayNode(),
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(gateway("g-off", false)), List.of(tool), List.of(resource), List.of(prompt)),
                null,
                disabledTasks());
        GatewayRequest request = request(admin());
        ObjectNode toolParams = JSON.createObjectNode();
        toolParams.set("arguments", JSON.createObjectNode());

        assertThatThrownBy(() -> service.callTool("ghost-tool", toolParams, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
        assertThatThrownBy(() -> service.readResource("demo://ghost", JSON.createObjectNode(), request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown resource");
        assertThatThrownBy(() -> service.getPrompt("ghost-prompt", JSON.createObjectNode(), request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown prompt");
    }

    @Test
    void parentGatewayScopeRemainsAuthoritativeWhenPersistedChildrenAreTooPermissive() throws Exception {
        GatewayRecord privateGateway = new GatewayRecord(
                "g-private",
                "g-private",
                "http://example.test/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PRIVATE,
                null,
                "gateway-owner",
                Map.of(),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
        ToolRecord leakedTool = new ToolRecord(
                "tool-public",
                privateGateway.id(),
                "public-child-tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        ResourceRecord leakedResource = new ResourceRecord(
                "resource-public",
                privateGateway.id(),
                "demo://public-child",
                "public-child-resource",
                null,
                "text/plain",
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        PromptRecord leakedPrompt = new PromptRecord(
                "prompt-public",
                privateGateway.id(),
                "public-child-prompt",
                null,
                JSON.createArrayNode(),
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);

        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(
                        List.of(privateGateway), List.of(leakedTool), List.of(leakedResource), List.of(leakedPrompt)),
                null,
                disabledTasks());
        Principal nonOwner =
                new Principal("other-user", CredentialType.SESSION, Set.of("*"), Set.of("some-team"), false);
        GatewayRequest request = request(nonOwner);

        assertThat(service.listTools(request)).isEmpty();
        assertThat(service.listResources(request)).isEmpty();
        assertThat(service.listPrompts(request)).isEmpty();

        ObjectNode toolParams = JSON.createObjectNode();
        toolParams.putObject("arguments");
        assertThatThrownBy(() -> service.callTool(leakedTool.name(), toolParams, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
        assertThatThrownBy(() -> service.readResource(leakedResource.uri(), JSON.createObjectNode(), request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown resource");
        assertThatThrownBy(() -> service.getPrompt(leakedPrompt.name(), JSON.createObjectNode(), request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown prompt");
    }

    @Test
    void inactiveFederatedEntitiesAreHiddenAndUnknown() throws Exception {
        ToolRecord tool = new ToolRecord(
                "tool-off",
                "g-on",
                "inactive-tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                JSON.createObjectNode(),
                false,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        ResourceRecord resource = new ResourceRecord(
                "resource-off",
                "g-on",
                "demo://inactive",
                "inactive-resource",
                null,
                "text/plain",
                JSON.createObjectNode(),
                false,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        PromptRecord prompt = new PromptRecord(
                "prompt-off",
                "g-on",
                "inactive-prompt",
                null,
                JSON.createArrayNode(),
                JSON.createObjectNode(),
                false,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(gateway("g-on", true)), List.of(tool), List.of(resource), List.of(prompt)),
                null,
                disabledTasks());
        GatewayRequest request = request(admin());
        ObjectNode toolParams = JSON.createObjectNode();
        toolParams.set("arguments", JSON.createObjectNode());

        assertThat(service.listTools(request)).isEmpty();
        assertThat(service.listResources(request)).isEmpty();
        assertThat(service.listPrompts(request)).isEmpty();
        assertThatThrownBy(() -> service.callTool("inactive-tool", toolParams, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
        assertThatThrownBy(() -> service.readResource("demo://inactive", JSON.createObjectNode(), request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown resource");
        assertThatThrownBy(() -> service.getPrompt("inactive-prompt", JSON.createObjectNode(), request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown prompt");
    }

    @Test
    void legacyNullResourceNameProjectsUriAsRequiredWireName() throws Exception {
        String uri = "demo://legacy-resource";
        ResourceRecord resource = new ResourceRecord(
                "resource-legacy",
                "g-on",
                uri,
                null,
                null,
                "text/plain",
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(gateway("g-on", true)), List.of(), List.of(resource), List.of()),
                null,
                disabledTasks());

        var listed = service.listResources(request(admin()));

        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).path("uri").asText()).isEqualTo(uri);
        assertThat(listed.get(0).path("name").asText()).isEqualTo(uri);
    }

    @Test
    void disabledFederatedResourceDoesNotCollideWithLocalResource() throws Exception {
        String uri = "demo://safe";
        ResourceRecord ghost = new ResourceRecord(
                "resource-ghost",
                "g-off",
                uri,
                "ghost-resource",
                null,
                "text/plain",
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        LocalResourceRecord local = new LocalResourceRecord(
                "resource-local",
                uri,
                "local-resource",
                null,
                "text/plain",
                "local-content",
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(gateway("g-off", false)), List.of(), List.of(ghost), List.of()),
                null,
                disabledTasks(),
                null,
                null,
                new FixedLocalCatalog(local),
                null);
        GatewayRequest request = request(admin());

        assertThat(service.listResources(request)).hasSize(1);
        assertThat(service.readResource(uri, JSON.createObjectNode(), request)
                        .path("contents")
                        .path(0)
                        .path("text")
                        .asText())
                .isEqualTo("local-content");
    }

    @Test
    void inactiveFederatedResourceDoesNotCollideWithLocalResource() throws Exception {
        String uri = "demo://local-wins";
        ResourceRecord ghost = new ResourceRecord(
                "resource-off",
                "g-on",
                uri,
                "inactive-resource",
                null,
                "text/plain",
                JSON.createObjectNode(),
                false,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        LocalResourceRecord local = new LocalResourceRecord(
                "resource-local",
                uri,
                "local-resource",
                null,
                "text/plain",
                "local-content",
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(gateway("g-on", true)), List.of(), List.of(ghost), List.of()),
                null,
                disabledTasks(),
                null,
                null,
                new FixedLocalCatalog(local),
                null);
        GatewayRequest request = request(admin());

        assertThat(service.listResources(request)).hasSize(1);
        assertThat(service.readResource(uri, JSON.createObjectNode(), request)
                        .path("contents")
                        .path(0)
                        .path("text")
                        .asText())
                .isEqualTo("local-content");
    }

    @Test
    void localMcpAppResourceReadPublishesStableUiMetadata() throws Exception {
        String uri = "ui://widgets/local";
        ObjectNode extensionMetadata = JSON.createObjectNode();
        ObjectNode ui = extensionMetadata.putObject(McpAppsPolicy.EXTENSION_ID);
        ui.putObject("csp").putArray("connectDomains").add("https://api.example.test");
        ui.putObject("permissions").putObject("camera");
        ui.put("prefersBorder", true);
        LocalResourceRecord local = new LocalResourceRecord(
                "resource-ui",
                uri,
                "local-ui",
                null,
                McpAppsPolicy.RESOURCE_MIME_TYPE,
                "<html>app</html>",
                extensionMetadata,
                JSON.createObjectNode(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(List.of(), List.of(), List.of(), List.of()),
                null,
                disabledTasks(),
                null,
                null,
                new FixedLocalCatalog(local),
                null);

        var content = service.readResource(uri, JSON.createObjectNode(), request(admin()))
                .path("contents")
                .path(0);
        assertThat(content.path("mimeType").asText()).isEqualTo(McpAppsPolicy.RESOURCE_MIME_TYPE);
        assertThat(content.path("_meta")
                        .path("ui")
                        .path("csp")
                        .path("connectDomains")
                        .path(0)
                        .asText())
                .isEqualTo("https://api.example.test");
        assertThat(content.path("_meta").path("ui").path("permissions").has("camera"))
                .isTrue();
        assertThat(content.path("_meta").path("ui").path("prefersBorder").asBoolean())
                .isTrue();
        assertThat(content.has("extensionMetadata")).isFalse();
    }

    private static GatewayRecord gateway(String id, boolean enabled) {
        return new GatewayRecord(
                id,
                id,
                "http://example.test/mcp",
                "streamable-http",
                "open",
                null,
                enabled,
                Visibility.PUBLIC,
                null,
                "system",
                Map.of(),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
    }

    private static Principal admin() {
        return new Principal("admin", CredentialType.SESSION, Set.of("*"), Set.of(), true);
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], new InetSocketAddress("127.0.0.1", 1234))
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
        private final List<PromptRecord> prompts;

        private FixedRegistry(
                List<GatewayRecord> gateways,
                List<ToolRecord> tools,
                List<ResourceRecord> resources,
                List<PromptRecord> prompts) {
            this.gateways = List.copyOf(gateways);
            this.tools = List.copyOf(tools);
            this.resources = List.copyOf(resources);
            this.prompts = List.copyOf(prompts);
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return gateways;
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return gateways.stream().filter(g -> g.id().equals(id)).findFirst();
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
            return tools;
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return tools;
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tools.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return resources;
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return resources;
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return resources.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        @Override
        public List<PromptRecord> listPrompts() {
            return prompts;
        }

        @Override
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return prompts;
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return prompts.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        @Override
        public List<ToolRecord> findToolsByName(String name) {
            return tools.stream().filter(v -> v.name().equals(name)).toList();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return resources.stream().filter(v -> v.uri().equals(uri)).toList();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return prompts.stream().filter(v -> v.name().equals(name)).toList();
        }
    }

    private static final class FixedLocalCatalog implements LocalCatalogStore {
        private final LocalResourceRecord resource;

        private FixedLocalCatalog(LocalResourceRecord resource) {
            this.resource = resource;
        }

        @Override
        public List<LocalToolRecord> listTools(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<LocalToolRecord> getTool(String id) {
            return Optional.empty();
        }

        @Override
        public Optional<LocalToolRecord> findToolByName(String name) {
            return Optional.empty();
        }

        @Override
        public LocalToolRecord createTool(LocalToolRecord tool) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LocalToolRecord updateTool(LocalToolRecord tool, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteTool(String id) {
            return false;
        }

        @Override
        public List<LocalResourceRecord> listResources(boolean includeInactive) {
            return List.of(resource);
        }

        @Override
        public Optional<LocalResourceRecord> getResource(String id) {
            return resource.id().equals(id) ? Optional.of(resource) : Optional.empty();
        }

        @Override
        public Optional<LocalResourceRecord> findResourceByUri(String uri) {
            return resource.uri().equals(uri) ? Optional.of(resource) : Optional.empty();
        }

        @Override
        public LocalResourceRecord createResource(LocalResourceRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LocalResourceRecord updateResource(LocalResourceRecord value, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteResource(String id) {
            return false;
        }

        @Override
        public List<LocalPromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<LocalPromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        @Override
        public Optional<LocalPromptRecord> findPromptByName(String name) {
            return Optional.empty();
        }

        @Override
        public LocalPromptRecord createPrompt(LocalPromptRecord prompt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LocalPromptRecord updatePrompt(LocalPromptRecord prompt, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deletePrompt(String id) {
            return false;
        }
    }
}
