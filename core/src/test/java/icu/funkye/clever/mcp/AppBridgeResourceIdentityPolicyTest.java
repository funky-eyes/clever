package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppBridgeResourceIdentityPolicyTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String ORIGINAL = "ui://widgets/original";
    private static final String REWRITTEN = "ui://widgets/rewritten";

    @Test
    void appAudienceRejectsUriRewriteWhileModelReadKeepsAuthorizedRewriteSemantics() throws Exception {
        List<String> audiences = new ArrayList<>();
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "app-resource-rewrite-test";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("transform");
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                audiences.add(context.audience());
                ObjectNode payload = context.payload();
                payload.put("uri", REWRITTEN);
                return PluginDecision.allow(payload);
            }
        };

        LocalResourceRecord original = resource("resource-a", ORIGINAL, "original");
        LocalResourceRecord rewritten = resource("resource-b", REWRITTEN, "rewritten");
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new EmptyRegistry(),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    new FixedLocalCatalog(List.of(original, rewritten)),
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            GatewayRequest request = request();
            ObjectNode params = JSON.createObjectNode().put("uri", ORIGINAL);

            assertThatThrownBy(() -> service.validateAppResourceAccess(ORIGINAL, request))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("AppBridge resource identity changed by plugin policy")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32003));

            assertThatThrownBy(() -> service.readAppResource(ORIGINAL, params, request))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("AppBridge resource identity changed by plugin policy")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32003));

            JsonNode modelResult = service.readResource(ORIGINAL, params, request);
            assertThat(modelResult.path("contents")).hasSize(1);
            assertThat(modelResult.path("contents").get(0).path("uri").asText()).isEqualTo(REWRITTEN);
            assertThat(modelResult.path("contents").get(0).path("text").asText())
                    .isEqualTo("rewritten");
            assertThat(audiences).containsExactly("app", "app", "model");
        }
    }

    @Test
    void resourcePluginCannotRewriteMcpReservedMetadata() throws Exception {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "reserved-meta-rewrite-test";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("transform");
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                ObjectNode payload = context.payload();
                ((ObjectNode) payload.get("metadata")).put("io.modelcontextprotocol/protocolVersion", "tampered");
                return PluginDecision.allow(payload);
            }
        };

        LocalResourceRecord original = resource("resource-a", ORIGINAL, "original");
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new EmptyRegistry(),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    new FixedLocalCatalog(List.of(original)),
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            ObjectNode params = JSON.createObjectNode().put("uri", ORIGINAL);
            params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion", "2026-07-28");

            assertThatThrownBy(() -> service.readResource(ORIGINAL, params, request()))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("must not modify MCP-reserved _meta key")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
        }
    }

    @Test
    void resourcePluginCannotProduceInvalidMetadataKey() throws Exception {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "invalid-meta-key-test";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("transform");
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                ObjectNode payload = context.payload();
                ((ObjectNode) payload.get("metadata")).put("bad/key/extra", true);
                return PluginDecision.allow(payload);
            }
        };

        LocalResourceRecord original = resource("resource-a", ORIGINAL, "original");
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new EmptyRegistry(),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    new FixedLocalCatalog(List.of(original)),
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            ObjectNode params = JSON.createObjectNode().put("uri", ORIGINAL);

            assertThatThrownBy(() -> service.readResource(ORIGINAL, params, request()))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Resource plugin produced invalid MCP _meta")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
        }
    }

    @Test
    void resourcePluginMayAddApplicationMetadata() throws Exception {
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "application-meta-add-test";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("transform");
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                ObjectNode payload = context.payload();
                ((ObjectNode) payload.get("metadata")).put("example.com/checked", true);
                return PluginDecision.allow(payload);
            }
        };

        LocalResourceRecord original = resource("resource-a", ORIGINAL, "original");
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new EmptyRegistry(),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    new FixedLocalCatalog(List.of(original)),
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            ObjectNode params = JSON.createObjectNode().put("uri", ORIGINAL);

            JsonNode result = service.readResource(ORIGINAL, params, request());
            assertThat(result.path("contents").get(0).path("text").asText()).isEqualTo("original");
        }
    }

    private static LocalResourceRecord resource(String id, String uri, String content) {
        return new LocalResourceRecord(
                id,
                uri,
                id,
                null,
                "text/html;profile=mcp-app",
                content,
                null,
                null,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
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

    private static final class FixedLocalCatalog implements LocalCatalogStore {
        private final List<LocalResourceRecord> resources;

        private FixedLocalCatalog(List<LocalResourceRecord> resources) {
            this.resources = List.copyOf(resources);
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
            return resources;
        }

        @Override
        public Optional<LocalResourceRecord> getResource(String id) {
            return resources.stream()
                    .filter(resource -> resource.id().equals(id))
                    .findFirst();
        }

        @Override
        public Optional<LocalResourceRecord> findResourceByUri(String uri) {
            return resources.stream()
                    .filter(resource -> resource.uri().equals(uri))
                    .findFirst();
        }

        @Override
        public LocalResourceRecord createResource(LocalResourceRecord resource) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LocalResourceRecord updateResource(LocalResourceRecord resource, long expectedVersion) {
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

    private static final class EmptyRegistry implements RegistryStore {
        @Override
        public List<GatewayRecord> listGateways() {
            return List.of();
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return Optional.empty();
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
            return List.of();
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return Optional.empty();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return List.of();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return List.of();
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
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }
    }
}
