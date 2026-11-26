package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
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
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsResourceAccessClosureTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void policyOnlySessionRevalidationUsesAppAudienceAndFailsClosedOnDeny() throws Exception {
        ResourceRecord resource = resource("r1", "https://docs.example/app.txt");
        AtomicReference<String> audience = new AtomicReference<>();
        CleverPlugin blocker = new CleverPlugin() {
            @Override
            public String name() {
                return "app-resource-session-blocker";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                audience.set(context.audience());
                return PluginDecision.deny("session resource policy revoked");
            }
        };

        try (PluginPipeline pipeline = pipeline(blocker)) {
            RegistryMcpGatewayService service = service(List.of(resource), server(Set.of(resource.id())), pipeline);

            assertThatThrownBy(() -> service.validateAppResourceAccess(resource.uri(), request()))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("session resource policy revoked")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32003));
            assertThat(audience).hasValue("app");
        }
    }

    @Test
    void appResourceRewriteIsRejectedWithoutRevealingTargetServerScope() throws Exception {
        ResourceRecord original = resource("r1", "https://docs.example/original.txt");
        ResourceRecord rewritten = resource("r2", "https://docs.example/rewritten.txt");
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "app-resource-session-rewrite";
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
                payload.put("uri", rewritten.uri());
                return PluginDecision.allow(payload);
            }
        };

        try (PluginPipeline pipeline = pipeline(rewrite)) {
            RegistryMcpGatewayService outsideScope =
                    service(List.of(original, rewritten), server(Set.of(original.id())), pipeline);
            assertIdentityRewriteDenied(outsideScope, original.uri());

            RegistryMcpGatewayService insideScope =
                    service(List.of(original, rewritten), server(Set.of(original.id(), rewritten.id())), pipeline);
            assertIdentityRewriteDenied(insideScope, original.uri());
        }
    }

    private static void assertIdentityRewriteDenied(RegistryMcpGatewayService service, String uri) {
        assertThatThrownBy(() -> service.validateAppResourceAccess(uri, request()))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("AppBridge resource identity changed by plugin policy")
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32003));
    }

    private static RegistryMcpGatewayService service(
            List<ResourceRecord> resources, ServerRecord server, PluginPipeline pipeline) {
        return new RegistryMcpGatewayService(
                new FixedResourceRegistry(resources),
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
                pipeline);
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(2), 4));
    }

    private static ResourceRecord resource(String id, String uri) {
        return new ResourceRecord(
                id, "g1", uri, id, null, "text/plain", null, true, Visibility.PRIVATE, null, "bootstrap", 1, 1, 0);
    }

    private static ServerRecord server(Set<String> resourceIds) {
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
                Set.of(),
                resourceIds,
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

    private static final class FixedResourceRegistry implements RegistryStore {
        private final List<ResourceRecord> resources;

        private FixedResourceRegistry(List<ResourceRecord> resources) {
            this.resources = List.copyOf(resources);
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return List.of(gateway());
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return "g1".equals(id) ? Optional.of(gateway()) : Optional.empty();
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
            return resources;
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return resources;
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
                    .filter(resource -> resource.uri().equals(uri))
                    .toList();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }

        private GatewayRecord gateway() {
            return new GatewayRecord(
                    "g1",
                    "g",
                    "http://example.test/mcp",
                    "streamable_http",
                    "open",
                    null,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "bootstrap",
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    0,
                    1,
                    0,
                    0);
        }
    }
}
