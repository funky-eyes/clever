package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsAudienceIntegrationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void appOnlyFederatedToolIsHiddenFromModelButDiscoverableByApp() throws Exception {
        ObjectNode meta = (ObjectNode)
                JSON.readTree(
                        """
                {"ui":{"visibility":["app"],"resourceUri":"ui://widgets/helper"}}
                """);
        ToolRecord helper = new ToolRecord(
                "t1",
                "g1",
                "helper",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                meta,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(helper),
                null,
                disabledTasks(),
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true));
        GatewayRequest request = request(Principal.bootstrap());
        assertThat(service.listTools(request)).isEmpty();
        ArrayNode appTools = service.listAppTools(request);
        assertThat(appTools).hasSize(1);
        assertThat(appTools.get(0).path("name").asText()).isEqualTo("helper");
        ObjectNode params = JSON.createObjectNode().put("name", "helper");
        params.set("arguments", JSON.createObjectNode());
        assertThatThrownBy(() -> service.callTool("helper", params, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    @Test
    void appToolRejectsExplicitNonObjectArgumentsBeforeAnyPluginOrUpstreamCall() throws Exception {
        ObjectNode meta = (ObjectNode)
                JSON.readTree(
                        """
                {"ui":{"visibility":["app"],"resourceUri":"ui://widgets/helper"}}
                """);
        ToolRecord tool = new ToolRecord(
                "t1",
                "g1",
                "helper",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                meta,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
        // No upstream client is deliberately supplied: invalid input must be rejected
        // by the service boundary rather than reaching network dispatch.
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(tool),
                null,
                disabledTasks(),
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true));
        GatewayRequest request = request(Principal.bootstrap());
        assertThat(service.listAppTools(request)).hasSize(1);
        ObjectNode params = JSON.createObjectNode().put("name", "helper");
        for (tools.jackson.databind.JsonNode invalid : List.of(
                JSON.createArrayNode(), JSON.getNodeFactory().textNode("invalid"),
                JSON.getNodeFactory().numberNode(42), JSON.nullNode())) {
            params.set("arguments", invalid);
            assertThatThrownBy(() -> service.callAppTool("helper", params, request))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                    .hasMessageContaining("tools/call arguments must be an object");
        }
    }

    @Test
    void descriptorExtensionMetadataControlsFederatedListAndCallAudienceConsistently() throws Exception {
        ObjectNode descriptor = JSON.createObjectNode();
        descriptor.put("name", "descriptorApp");
        descriptor.putObject("inputSchema").put("type", "object");
        ObjectNode ui = descriptor.putObject("extensionMetadata").putObject(McpAppsPolicy.EXTENSION_ID);
        ui.putArray("visibility").add("app");
        ui.put("resourceUri", "ui://widgets/descriptor-app");

        ToolRecord tool = new ToolRecord(
                "td1",
                "g1",
                "descriptorApp",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                descriptor,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);

        CleverPlugin blocker = new CleverPlugin() {
            @Override
            public String name() {
                return "descriptor-metadata-blocker";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                return PluginDecision.deny("blocked by descriptor metadata test");
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(blocker)), new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedRegistry(tool),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            GatewayRequest request = request(Principal.bootstrap());

            assertThat(service.listTools(request)).isEmpty();
            ArrayNode appTools = service.listAppTools(request);
            assertThat(appTools).hasSize(1);
            assertThat(appTools.get(0).path("name").asText()).isEqualTo("descriptorApp");

            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode());
            assertThatThrownBy(() -> service.callTool("descriptorApp", params, request))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Unknown tool");
            assertThatThrownBy(() -> service.callAppTool("descriptorApp", params, request))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("blocked by descriptor metadata test");
        }
    }

    @Test
    void descriptorExtensionMetadataParticipatesInUnlistedAppResourceLinkage() throws Exception {
        ObjectNode descriptor = JSON.createObjectNode();
        descriptor.put("name", "uiProvider");
        descriptor.putObject("inputSchema").put("type", "object");
        ObjectNode ui = descriptor.putObject("extensionMetadata").putObject(McpAppsPolicy.EXTENSION_ID);
        ui.putArray("visibility").add("app");
        ui.put("resourceUri", "ui://widgets/descriptor-only");

        ToolRecord tool = new ToolRecord(
                "td2",
                "g1",
                "uiProvider",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                descriptor,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(tool),
                null,
                disabledTasks(),
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true));

        service.validateAppResourceAccess("ui://widgets/descriptor-only", request(Principal.bootstrap()));
    }

    @Test
    void enforcingPipelineBlocksResolvedFederatedToolBeforeUpstreamAndPreservesAudience() throws Exception {
        ObjectNode modelMeta = (ObjectNode) JSON.readTree("{\"ui\":{\"visibility\":[\"model\"]}}");
        ToolRecord modelTool = new ToolRecord(
                "t1",
                "g1",
                "modelTool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                modelMeta,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
        java.util.concurrent.atomic.AtomicReference<String> audience =
                new java.util.concurrent.atomic.AtomicReference<>();
        CleverPlugin blocker = new CleverPlugin() {
            @Override
            public String name() {
                return "blocker";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                audience.set(context.audience());
                return PluginDecision.deny("blocked by test policy");
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(blocker)), new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedRegistry(modelTool),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            GatewayRequest modelRequest = request(Principal.bootstrap());
            assertThat(service.listAppTools(modelRequest)).isEmpty();
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode());
            assertThatThrownBy(() -> service.callTool("modelTool", params, modelRequest))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("blocked by test policy");
            assertThat(audience).hasValue("model");
        }

        ObjectNode appMeta = (ObjectNode) JSON.readTree("{\"ui\":{\"visibility\":[\"app\"]}}");
        ToolRecord appTool = new ToolRecord(
                "t2",
                "g1",
                "appTool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                appMeta,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(blocker)), new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedRegistry(appTool),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode());
            assertThatThrownBy(() -> service.callAppTool("appTool", params, request(Principal.bootstrap())))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("blocked by test policy");
            assertThat(audience).hasValue("app");
        }
    }

    @Test
    void appToolHeadersAreDerivedAfterPolicyTransformInsteadOfTrustingCallerHeaders() throws Exception {
        ObjectNode appMeta = (ObjectNode) JSON.readTree("{\"ui\":{\"visibility\":[\"app\"]}}");
        ObjectNode inputSchema = (ObjectNode)
                JSON.readTree(
                        """
                {"type":"object","properties":{"tenant":{"type":"string","x-mcp-header":"Tenant"}}}
                """);
        ToolRecord appTool = new ToolRecord(
                "t3",
                "g1",
                "appHeaderTool",
                null,
                inputSchema,
                null,
                null,
                appMeta,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "rewrite-app-header-argument";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                ObjectNode rewritten = (ObjectNode) context.arguments().deepCopy();
                rewritten.put("tenant", "policy-tenant");
                return PluginDecision.allow(rewritten);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(rewrite)), new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            // listGateways keeps the tool active, but the current registration lookup fails after header
            // derivation. The new pre-dispatch fence now rejects missing backend state before credentials
            // are read. Reaching this error proves caller headers were stripped and policy arguments
            // rebound successfully; the prior unsafe path failed with HEADER_MISMATCH (-32020).
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedRegistry(appTool, false),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().put("tenant", "caller-tenant"));
            GatewayRequest spoofed = request(
                    Principal.bootstrap(),
                    Map.of(
                            "mcp-param-tenant", List.of("attacker-tenant"),
                            "mcp-param-unbound", List.of("attacker-controlled")));

            assertThatThrownBy(() -> service.callAppTool("appHeaderTool", params, spoofed))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Federated Tool registration changed during invocation")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32003));
        }
    }

    @Test
    void resourcePolicyReceivesAppAudienceForAppBridgeReads() throws Exception {
        ResourceRecord resource = new ResourceRecord(
                "r1",
                "g1",
                "https://docs.example/app.txt",
                "app",
                null,
                "text/plain",
                null,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
        java.util.concurrent.atomic.AtomicReference<String> audience =
                new java.util.concurrent.atomic.AtomicReference<>();
        CleverPlugin blocker = new CleverPlugin() {
            @Override
            public String name() {
                return "resource-audience-blocker";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                audience.set(context.audience());
                return PluginDecision.deny("blocked by resource audience test");
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(blocker)), new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedResourceRegistry(resource),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            ObjectNode params = JSON.createObjectNode().put("uri", resource.uri());
            GatewayRequest request = request(Principal.bootstrap());

            assertThatThrownBy(() -> service.readAppResource(resource.uri(), params, request))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("blocked by resource audience test");
            assertThat(audience).hasValue("app");

            audience.set(null);
            assertThatThrownBy(() -> service.readResource(resource.uri(), params, request))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("blocked by resource audience test");
            assertThat(audience).hasValue("model");
        }
    }

    @Test
    void discoverCapabilityRequiresCurrentAuthenticatedResourcesPermission() {
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                new FixedRegistry(null),
                null,
                disabledTasks(),
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true));
        ObjectNode authorized = service.capabilities(request(Principal.bootstrap()));
        assertThat(authorized.path("extensions").has(McpAppsPolicy.EXTENSION_ID))
                .isTrue();
        assertThat(service.capabilities(request(Principal.anonymous()))
                        .path("extensions")
                        .has(McpAppsPolicy.EXTENSION_ID))
                .isFalse();
    }

    private static GatewayRequest request(Principal principal) {
        return request(principal, Map.of());
    }

    private static GatewayRequest request(Principal principal, Map<String, List<String>> headers) {
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/bridge-1/rpc",
                        null,
                        headers,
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
        private final ToolRecord tool;
        private final boolean resolveGateway;

        FixedRegistry(ToolRecord tool) {
            this(tool, true);
        }

        FixedRegistry(ToolRecord tool, boolean resolveGateway) {
            this.tool = tool;
            this.resolveGateway = resolveGateway;
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return tool == null ? List.of() : List.of(gateway());
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return resolveGateway ? listGateways().stream().findFirst() : Optional.empty();
        }

        @Override
        public GatewayRecord createGateway(GatewayRecord v) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GatewayRecord updateGateway(GatewayRecord v) {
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
            return tool == null ? List.of() : List.of(tool);
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return listTools();
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tool != null && tool.id().equals(id) ? Optional.of(tool) : Optional.empty();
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
            return tool != null && tool.name().equals(name) ? List.of(tool) : List.of();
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

    private static final class FixedResourceRegistry implements RegistryStore {
        private final ResourceRecord resource;

        FixedResourceRegistry(ResourceRecord resource) {
            this.resource = resource;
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
        public GatewayRecord createGateway(GatewayRecord v) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GatewayRecord updateGateway(GatewayRecord v) {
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
            return List.of(resource);
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return listResources();
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return resource.id().equals(id) ? Optional.of(resource) : Optional.empty();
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
            return resource.uri().equals(uri) ? List.of(resource) : List.of();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }
    }

    private static GatewayRecord gateway() {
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
