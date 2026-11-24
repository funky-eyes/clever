package icu.funkye.clever.localcatalog;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.registry.*;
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
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryPromptResourcePluginE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void localPromptAndResourceRunPreAndPostTransformsAfterResolution() throws Exception {
        LocalPromptRecord prompt = new LocalPromptRecord(
                "p1",
                "hello",
                null,
                "desc",
                "Hello {{name}}",
                JSON.createArrayNode(),
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner",
                1,
                1,
                0);
        LocalResourceRecord original = new LocalResourceRecord(
                "r1",
                "demo://original",
                "original",
                null,
                "text/plain",
                "original-body",
                null,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                "owner",
                1,
                1,
                0);
        LocalResourceRecord rewritten = new LocalResourceRecord(
                "r2",
                "demo://rewritten",
                "rewritten",
                null,
                "text/plain",
                "rewritten-body",
                null,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                "owner",
                1,
                1,
                0);
        AtomicInteger promptHooks = new AtomicInteger();
        AtomicInteger resourceHooks = new AtomicInteger();
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "transform";
            }

            public Set<PluginHook> hooks() {
                return Set.of(
                        PluginHook.PROMPT_PRE_FETCH,
                        PluginHook.PROMPT_POST_FETCH,
                        PluginHook.RESOURCE_PRE_FETCH,
                        PluginHook.RESOURCE_POST_FETCH);
            }

            public PluginDecision onPromptPreFetch(PromptPreFetchContext c) {
                promptHooks.incrementAndGet();
                ObjectNode a = (ObjectNode) c.arguments().deepCopy();
                a.put("name", "plugin");
                return PluginDecision.allow(a);
            }

            public PluginDecision onPromptPostFetch(PromptPostFetchContext c) {
                promptHooks.incrementAndGet();
                ObjectNode r = (ObjectNode) c.result().deepCopy();
                r.put("post", true);
                return PluginDecision.allow(r);
            }

            public PluginDecision onResourcePreFetch(ResourcePreFetchContext c) {
                resourceHooks.incrementAndGet();
                ObjectNode p = c.payload();
                p.put("uri", "demo://rewritten");
                return PluginDecision.allow(p);
            }

            public PluginDecision onResourcePostFetch(ResourcePostFetchContext c) {
                resourceHooks.incrementAndGet();
                ObjectNode v = (ObjectNode) c.content().deepCopy();
                v.put("text", v.path("text").asText() + "-post");
                return PluginDecision.allow(v);
            }
        };
        try (PluginPipeline pipeline = pipeline(plugin)) {
            RegistryMcpGatewayService service =
                    service(catalog(List.of(original, rewritten), List.of(prompt)), pipeline);
            ObjectNode pp = JSON.createObjectNode();
            pp.set("arguments", JSON.createObjectNode().put("name", "client"));
            JsonNode rendered = service.getPrompt("hello", pp, request(Principal.bootstrap()));
            assertThat(rendered.path("messages")
                            .get(0)
                            .path("content")
                            .path("text")
                            .asText())
                    .isEqualTo("Hello plugin");
            assertThat(rendered.path("post").asBoolean()).isTrue();
            JsonNode read =
                    service.readResource("demo://original", JSON.createObjectNode(), request(Principal.bootstrap()));
            assertThat(read.path("contents").get(0).path("uri").asText()).isEqualTo("demo://rewritten");
            assertThat(read.path("contents").get(0).path("text").asText()).isEqualTo("rewritten-body-post");
            assertThat(promptHooks).hasValue(2);
            assertThat(resourceHooks).hasValue(2);
        }
    }

    @Test
    void privateHiddenPromptAndResourceNeverReachPluginsAndUriRewriteCannotBypassVisibility() throws Exception {
        LocalPromptRecord hiddenPrompt = new LocalPromptRecord(
                "p-hidden",
                "secret-prompt",
                null,
                null,
                "secret",
                JSON.createArrayNode(),
                null,
                true,
                Visibility.PRIVATE,
                null,
                "bob",
                1,
                1,
                0);
        LocalResourceRecord visible = new LocalResourceRecord(
                "r-visible",
                "demo://visible",
                "visible",
                null,
                "text/plain",
                "ok",
                null,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                "alice",
                1,
                1,
                0);
        LocalResourceRecord hidden = new LocalResourceRecord(
                "r-hidden",
                "demo://hidden",
                "hidden",
                null,
                "text/plain",
                "secret",
                null,
                JSON.createArrayNode(),
                true,
                Visibility.PRIVATE,
                null,
                "bob",
                1,
                1,
                0);
        AtomicInteger calls = new AtomicInteger();
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "counter";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.PROMPT_PRE_FETCH, PluginHook.RESOURCE_PRE_FETCH);
            }

            public PluginDecision onPromptPreFetch(PromptPreFetchContext c) {
                calls.incrementAndGet();
                return PluginDecision.allow(c.arguments());
            }

            public PluginDecision onResourcePreFetch(ResourcePreFetchContext c) {
                calls.incrementAndGet();
                ObjectNode p = c.payload();
                p.put("uri", "demo://hidden");
                return PluginDecision.allow(p);
            }
        };
        Principal alice = new Principal(
                "alice", CredentialType.API_TOKEN, Set.of("prompts.read", "resources.read"), Set.of(), false);
        try (PluginPipeline pipeline = pipeline(plugin)) {
            RegistryMcpGatewayService service =
                    service(catalog(List.of(visible, hidden), List.of(hiddenPrompt)), pipeline);
            assertThatThrownBy(() -> service.getPrompt("secret-prompt", JSON.createObjectNode(), request(alice)))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Unknown prompt");
            assertThat(calls).hasValue(0);
            assertThatThrownBy(() -> service.readResource("demo://hidden", JSON.createObjectNode(), request(alice)))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Unknown resource");
            assertThat(calls).hasValue(0);
            assertThatThrownBy(() -> service.readResource("demo://visible", JSON.createObjectNode(), request(alice)))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Unknown resource");
            // The visible resource reached pre-hook exactly once, but rewritten hidden URI was re-authorized and never
            // fetched/post-processed.
            assertThat(calls).hasValue(1);
        }
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(800), 4));
    }

    private static RegistryMcpGatewayService service(LocalCatalogStore catalog, PluginPipeline p) {
        return new RegistryMcpGatewayService(
                emptyRegistry(),
                null,
                disabledTasks(),
                null,
                null,
                catalog,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                p);
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], new InetSocketAddress("127.0.0.1", 1))
                .withPrincipal(principal);
    }

    private static LocalCatalogStore catalog(List<LocalResourceRecord> resources, List<LocalPromptRecord> prompts) {
        return new LocalCatalogStore() {
            public List<LocalToolRecord> listTools(boolean x) {
                return List.of();
            }

            public Optional<LocalToolRecord> getTool(String id) {
                return Optional.empty();
            }

            public Optional<LocalToolRecord> findToolByName(String n) {
                return Optional.empty();
            }

            public LocalToolRecord createTool(LocalToolRecord v) {
                throw new UnsupportedOperationException();
            }

            public LocalToolRecord updateTool(LocalToolRecord v, long e) {
                throw new UnsupportedOperationException();
            }

            public boolean deleteTool(String id) {
                return false;
            }

            public List<LocalResourceRecord> listResources(boolean x) {
                return resources;
            }

            public Optional<LocalResourceRecord> getResource(String id) {
                return resources.stream().filter(v -> v.id().equals(id)).findFirst();
            }

            public Optional<LocalResourceRecord> findResourceByUri(String u) {
                return resources.stream().filter(v -> v.uri().equals(u)).findFirst();
            }

            public LocalResourceRecord createResource(LocalResourceRecord v) {
                throw new UnsupportedOperationException();
            }

            public LocalResourceRecord updateResource(LocalResourceRecord v, long e) {
                throw new UnsupportedOperationException();
            }

            public boolean deleteResource(String id) {
                return false;
            }

            public List<LocalPromptRecord> listPrompts(boolean x) {
                return prompts;
            }

            public Optional<LocalPromptRecord> getPrompt(String id) {
                return prompts.stream().filter(v -> v.id().equals(id)).findFirst();
            }

            public Optional<LocalPromptRecord> findPromptByName(String n) {
                return prompts.stream().filter(v -> v.name().equals(n)).findFirst();
            }

            public LocalPromptRecord createPrompt(LocalPromptRecord v) {
                throw new UnsupportedOperationException();
            }

            public LocalPromptRecord updatePrompt(LocalPromptRecord v, long e) {
                throw new UnsupportedOperationException();
            }

            public boolean deletePrompt(String id) {
                return false;
            }
        };
    }

    private static RegistryStore emptyRegistry() {
        return new RegistryStore() {
            public List<GatewayRecord> listGateways() {
                return List.of();
            }

            public Optional<GatewayRecord> getGateway(String id) {
                return Optional.empty();
            }

            public GatewayRecord createGateway(GatewayRecord v) {
                throw new UnsupportedOperationException();
            }

            public GatewayRecord updateGateway(GatewayRecord v) {
                throw new UnsupportedOperationException();
            }

            public boolean deleteGateway(String id) {
                return false;
            }

            public void replaceSnapshot(String id, List<ToolRecord> t, List<ResourceRecord> r, List<PromptRecord> p) {}

            public List<ToolRecord> listTools() {
                return List.of();
            }

            public List<ToolRecord> listTools(boolean x) {
                return List.of();
            }

            public Optional<ToolRecord> getTool(String id) {
                return Optional.empty();
            }

            public List<ResourceRecord> listResources() {
                return List.of();
            }

            public List<ResourceRecord> listResources(boolean x) {
                return List.of();
            }

            public Optional<ResourceRecord> getResource(String id) {
                return Optional.empty();
            }

            public List<PromptRecord> listPrompts() {
                return List.of();
            }

            public List<PromptRecord> listPrompts(boolean x) {
                return List.of();
            }

            public Optional<PromptRecord> getPrompt(String id) {
                return Optional.empty();
            }

            public List<ToolRecord> findToolsByName(String n) {
                return List.of();
            }

            public List<ResourceRecord> findResourcesByUri(String u) {
                return List.of();
            }

            public List<PromptRecord> findPromptsByName(String n) {
                return List.of();
            }
        };
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            public boolean available() {
                return false;
            }

            public TaskBinding create(TaskBinding v) {
                throw new UnsupportedOperationException();
            }

            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            public boolean delete(String id) {
                return false;
            }

            public boolean acquirePollLease(String id, String o, long l, long n) {
                return false;
            }

            public void updateRuntimeHints(String id, Long e, Long p, long n) {}

            public void completePoll(String id, String o, Long next, long n) {}

            public void failPoll(String id, String o, Long next, long n) {}

            public void updateStatusFingerprint(String id, String f, long n) {}
        };
    }
}
