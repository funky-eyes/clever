package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.subscriptions.NotificationEvent;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import icu.funkye.clever.subscriptions.NotificationJournal;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayRegistryRefreshE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void refreshReportsExactDeltasAndFailureNeverDestroysCommittedSnapshot() throws Exception {
        AtomicBoolean malformedTools = new AtomicBoolean();
        try (CatalogServer server = new CatalogServer(malformedTools)) {
            MemoryStore store = new MemoryStore(openGateway("g1", server.url()));
            GatewayRegistryService registry = new GatewayRegistryService(store, client());

            GatewayRegistryService.RefreshResult result = registry.refreshCatalog("g1", null);
            assertThat(result.refreshed()).isTrue();
            assertThat(result.toolsAdded()).isEqualTo(1);
            assertThat(result.resourcesAdded()).isEqualTo(1);
            assertThat(result.promptsAdded()).isEqualTo(1);
            assertThat(result.toolsUpdated()
                            + result.toolsRemoved()
                            + result.resourcesUpdated()
                            + result.resourcesRemoved()
                            + result.promptsUpdated()
                            + result.promptsRemoved())
                    .isZero();
            assertThat(store.listTools(true)).extracting(ToolRecord::name).containsExactly("weather");
            assertThat(store.listResources(true))
                    .extracting(ResourceRecord::uri)
                    .containsExactly("demo://one");
            assertThat(store.listPrompts(true)).extracting(PromptRecord::name).containsExactly("hello");
            assertThat(store.listTools(true)
                            .getFirst()
                            .descriptor()
                            .path("title")
                            .asText())
                    .isEqualTo("Weather display");
            assertThat(store.listTools(true)
                            .getFirst()
                            .descriptor()
                            .path("icons")
                            .get(0)
                            .path("theme")
                            .asText())
                    .isEqualTo("dark");
            assertThat(store.listResources(true)
                            .getFirst()
                            .descriptor()
                            .path("size")
                            .asInt())
                    .isEqualTo(1234);
            assertThat(store.listResources(true)
                            .getFirst()
                            .descriptor()
                            .path("annotations")
                            .path("priority")
                            .asDouble())
                    .isEqualTo(0.8);
            assertThat(store.listPrompts(true)
                            .getFirst()
                            .descriptor()
                            .path("title")
                            .asText())
                    .isEqualTo("Greeting display");

            malformedTools.set(true);
            assertThatThrownBy(() -> registry.refreshCatalog("g1", null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("inputSchema");

            // Parsing is completed before replaceSnapshot, so a bad discovery response cannot erase the last
            // authoritative catalog that callers are already using.
            assertThat(store.listTools(true)).extracting(ToolRecord::name).containsExactly("weather");
            assertThat(store.listResources(true))
                    .extracting(ResourceRecord::uri)
                    .containsExactly("demo://one");
            assertThat(store.listPrompts(true)).extracting(PromptRecord::name).containsExactly("hello");
        }
    }

    @Test
    void inactiveTombstonesDoNotRepeatRemovalAndRecoveryIsVisibleAddition() throws Exception {
        AtomicBoolean malformed = new AtomicBoolean();
        AtomicReference<PaginationMode> pagination = new AtomicReference<>(PaginationMode.EMPTY);
        try (CatalogServer server = new CatalogServer(malformed, pagination)) {
            GatewayRecord gateway = openGateway("g-tombstone", server.url());
            MemoryStore store = new MemoryStore(gateway);

            String toolId = UUID.nameUUIDFromBytes((gateway.id() + "\ntool\nweather").getBytes(StandardCharsets.UTF_8))
                    .toString();
            String resourceId = UUID.nameUUIDFromBytes(
                            (gateway.id() + "\nresource\ndemo://one").getBytes(StandardCharsets.UTF_8))
                    .toString();
            String promptId = UUID.nameUUIDFromBytes(
                            (gateway.id() + "\nprompt\nhello").getBytes(StandardCharsets.UTF_8))
                    .toString();
            store.tools = List.of(new ToolRecord(
                    toolId,
                    gateway.id(),
                    "weather",
                    "Weather",
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    false,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    2L));
            store.resources = List.of(new ResourceRecord(
                    resourceId,
                    gateway.id(),
                    "demo://one",
                    "one",
                    null,
                    null,
                    null,
                    false,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    2L));
            store.prompts = List.of(new PromptRecord(
                    promptId,
                    gateway.id(),
                    "hello",
                    null,
                    JSON.createArrayNode(),
                    null,
                    false,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    2L));

            GatewayRegistryService registry = new GatewayRegistryService(store, client());

            GatewayRegistryService.RefreshResult stable = registry.refreshCatalog(gateway.id(), null);
            assertThat(stable.toolsAdded()
                            + stable.toolsUpdated()
                            + stable.toolsRemoved()
                            + stable.resourcesAdded()
                            + stable.resourcesUpdated()
                            + stable.resourcesRemoved()
                            + stable.promptsAdded()
                            + stable.promptsUpdated()
                            + stable.promptsRemoved())
                    .isZero();

            pagination.set(PaginationMode.NONE);
            GatewayRegistryService.RefreshResult recovered = registry.refreshCatalog(gateway.id(), null);
            assertThat(recovered.toolsAdded()).isEqualTo(1);
            assertThat(recovered.resourcesAdded()).isEqualTo(1);
            assertThat(recovered.promptsAdded()).isEqualTo(1);
            assertThat(recovered.toolsUpdated()
                            + recovered.toolsRemoved()
                            + recovered.resourcesUpdated()
                            + recovered.resourcesRemoved()
                            + recovered.promptsUpdated()
                            + recovered.promptsRemoved())
                    .isZero();
        }
    }

    @Test
    void refreshExhaustsAllCatalogPagesBeforeReplacingSnapshot() throws Exception {
        AtomicBoolean malformed = new AtomicBoolean();
        AtomicReference<PaginationMode> pagination = new AtomicReference<>(PaginationMode.TWO_PAGES);
        try (CatalogServer server = new CatalogServer(malformed, pagination)) {
            MemoryStore store = new MemoryStore(openGateway("g-pages", server.url()));
            GatewayRegistryService registry = new GatewayRegistryService(store, client());

            GatewayRegistryService.RefreshResult result = registry.refreshCatalog("g-pages", null);

            assertThat(result.toolsAdded()).isEqualTo(2);
            assertThat(result.resourcesAdded()).isEqualTo(2);
            assertThat(result.promptsAdded()).isEqualTo(2);
            assertThat(store.listTools(true))
                    .extracting(ToolRecord::name)
                    .containsExactlyInAnyOrder("weather", "forecast");
            assertThat(store.listResources(true))
                    .extracting(ResourceRecord::uri)
                    .containsExactlyInAnyOrder("demo://one", "demo://two");
            assertThat(store.listPrompts(true))
                    .extracting(PromptRecord::name)
                    .containsExactlyInAnyOrder("hello", "goodbye");
        }
    }

    @Test
    void repeatedCatalogCursorFailsBeforeReplacingCommittedSnapshot() throws Exception {
        AtomicBoolean malformed = new AtomicBoolean();
        AtomicReference<PaginationMode> pagination = new AtomicReference<>(PaginationMode.NONE);
        try (CatalogServer server = new CatalogServer(malformed, pagination)) {
            MemoryStore store = new MemoryStore(openGateway("g-loop", server.url()));
            GatewayRegistryService registry = new GatewayRegistryService(store, client());
            registry.refreshCatalog("g-loop", null);
            assertThat(store.listTools(true)).extracting(ToolRecord::name).containsExactly("weather");

            pagination.set(PaginationMode.REPEAT_CURSOR);
            assertThatThrownBy(() -> registry.refreshCatalog("g-loop", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("repeated nextCursor");

            assertThat(store.listTools(true)).extracting(ToolRecord::name).containsExactly("weather");
            assertThat(store.listResources(true))
                    .extracting(ResourceRecord::uri)
                    .containsExactly("demo://one");
            assertThat(store.listPrompts(true)).extracting(PromptRecord::name).containsExactly("hello");
        }
    }

    @Test
    void committedRefreshSurvivesServerImpactLookupFailureAndStillPublishesGlobalInvalidations() throws Exception {
        AtomicBoolean malformed = new AtomicBoolean();
        try (CatalogServer server = new CatalogServer(malformed)) {
            MemoryStore store = new MemoryStore(openGateway("g-impact-failure", server.url()));
            RecordingJournal journal = new RecordingJournal();
            ServerStore failingServers = (ServerStore) Proxy.newProxyInstance(
                    ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (proxy, method, args) -> {
                        if ("list".equals(method.getName())) {
                            throw new IllegalStateException("synthetic Server impact lookup failure");
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
            RegistryChangePublisher changes = new RegistryChangePublisher(journal, store, failingServers);
            GatewayRegistryService registry = new GatewayRegistryService(store, client(), changes);

            GatewayRegistryService.RefreshResult result = registry.refreshCatalog("g-impact-failure", null);

            assertThat(result.refreshed()).isTrue();
            assertThat(result.toolsAdded()).isEqualTo(1);
            assertThat(result.resourcesAdded()).isEqualTo(1);
            assertThat(result.promptsAdded()).isEqualTo(1);
            assertThat(journal.events)
                    .extracting(NotificationEventDraft::type)
                    .containsExactly(
                            NotificationEventType.TOOLS_LIST_CHANGED,
                            NotificationEventType.RESOURCES_LIST_CHANGED,
                            NotificationEventType.PROMPTS_LIST_CHANGED);
            assertThat(journal.events)
                    .allSatisfy(event -> assertThat(event.serverIds()).isEmpty());
        }
    }

    @Test
    void callerScopedGatewayNeverRefreshesInBackgroundWithoutCallerIdentity() throws Exception {
        AtomicBoolean malformed = new AtomicBoolean();
        try (CatalogServer server = new CatalogServer(malformed)) {
            ObjectNode oauth = JSON.createObjectNode().put("grant_type", "authorization_code");
            GatewayRecord gateway = new GatewayRecord(
                    "g2",
                    "g2",
                    server.url(),
                    "STREAMABLEHTTP",
                    "oauth",
                    oauth,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "alice",
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    0,
                    0,
                    0,
                    0);
            MemoryStore store = new MemoryStore(gateway);
            GatewayRegistryService registry = new GatewayRegistryService(store, client());

            GatewayRegistryService.RefreshResult result = registry.refreshCatalog("g2", null);
            assertThat(result.refreshed()).isFalse();
            assertThat(server.requests()).isZero();
            assertThat(store.listTools(true)).isEmpty();
        }
    }

    private static GatewayRecord openGateway(String id, String url) {
        return new GatewayRecord(
                id,
                id,
                url,
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
    }

    private static McpUpstreamClient client() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1_048_576, 0, policy);
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1_048_576, policy, oauth);
    }

    private enum PaginationMode {
        NONE,
        TWO_PAGES,
        REPEAT_CURSOR,
        EMPTY
    }

    private static final class CatalogServer implements AutoCloseable {
        private final HttpServer server;
        private final AtomicBoolean malformedTools;
        private final AtomicReference<PaginationMode> pagination;
        private final AtomicInteger requests = new AtomicInteger();

        CatalogServer(AtomicBoolean malformedTools) throws Exception {
            this(malformedTools, new AtomicReference<>(PaginationMode.NONE));
        }

        CatalogServer(AtomicBoolean malformedTools, AtomicReference<PaginationMode> pagination) throws Exception {
            this.malformedTools = malformedTools;
            this.pagination = pagination;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", this::handle);
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        int requests() {
            return requests.get();
        }

        private void handle(HttpExchange exchange) {
            try {
                requests.incrementAndGet();
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                ObjectNode result = JSON.createObjectNode();
                result.put("resultType", "complete");
                result.put("ttlMs", 0);
                result.put("cacheScope", "private");
                String cursor = request.path("params").path("cursor").isTextual()
                        ? request.path("params").path("cursor").asText()
                        : null;
                boolean secondPage = "page-2".equals(cursor) || "loop".equals(cursor);
                PaginationMode mode = pagination.get();
                switch (method) {
                    case "server/discover" -> {
                        result.putArray("supportedVersions").add("2026-07-28");
                        ObjectNode caps = result.putObject("capabilities");
                        caps.putObject("tools");
                        caps.putObject("resources");
                        caps.putObject("prompts");
                    }
                    case "tools/list" -> {
                        var tools = result.putArray("tools");
                        if (mode != PaginationMode.EMPTY) {
                            String name = mode == PaginationMode.TWO_PAGES && secondPage ? "forecast" : "weather";
                            ObjectNode tool =
                                    tools.addObject().put("name", name).put("description", "Weather");
                            tool.put("title", "Weather display");
                            tool.putArray("icons")
                                    .addObject()
                                    .put("src", "data:image/png;base64,AQID")
                                    .put("theme", "dark");
                            tool.putObject("x-vendor").put("preserve", true);
                            if (!malformedTools.get())
                                tool.putObject("inputSchema").put("type", "object");
                        }
                        appendCursor(result, mode, secondPage);
                    }
                    case "resources/list" -> {
                        var resources = result.putArray("resources");
                        if (mode != PaginationMode.EMPTY) {
                            ObjectNode resource = resources
                                    .addObject()
                                    .put(
                                            "uri",
                                            mode == PaginationMode.TWO_PAGES && secondPage
                                                    ? "demo://two"
                                                    : "demo://one")
                                    .put("name", mode == PaginationMode.TWO_PAGES && secondPage ? "two" : "one")
                                    .put("title", "Resource display")
                                    .put("size", 1234);
                            resource.putObject("annotations").put("priority", 0.8);
                            resource.putArray("icons").addObject().put("src", "data:image/png;base64,AQID");
                        }
                        appendCursor(result, mode, secondPage);
                    }
                    case "prompts/list" -> {
                        var prompts = result.putArray("prompts");
                        if (mode != PaginationMode.EMPTY) {
                            ObjectNode prompt = prompts.addObject()
                                    .put("name", mode == PaginationMode.TWO_PAGES && secondPage ? "goodbye" : "hello")
                                    .put("title", "Greeting display");
                            prompt.putArray("arguments");
                            prompt.putArray("icons")
                                    .addObject()
                                    .put("src", "data:image/png;base64,AQID")
                                    .put("theme", "light");
                        }
                        appendCursor(result, mode, secondPage);
                    }
                    default -> throw new IllegalArgumentException("unexpected method " + method);
                }
                ObjectNode envelope = JSON.createObjectNode();
                envelope.put("jsonrpc", "2.0");
                envelope.set("id", request.get("id"));
                envelope.set("result", result);
                byte[] payload = JSON.writeValueAsBytes(envelope);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } catch (Exception e) {
                try {
                    exchange.sendResponseHeaders(500, -1);
                } catch (Exception ignored) {
                }
            } finally {
                exchange.close();
            }
        }

        private static void appendCursor(ObjectNode result, PaginationMode mode, boolean secondPage) {
            if (mode == PaginationMode.TWO_PAGES && !secondPage) {
                result.put("nextCursor", "page-2");
            } else if (mode == PaginationMode.REPEAT_CURSOR) {
                result.put("nextCursor", "loop");
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static final class RecordingJournal implements NotificationJournal {
        private final List<NotificationEventDraft> events = new ArrayList<>();

        @Override
        public long publish(NotificationEventDraft event) {
            events.add(event);
            return events.size();
        }

        @Override
        public List<NotificationEvent> readAfter(long sequence, int limit) {
            return List.of();
        }

        @Override
        public long latestSequence() {
            return events.size();
        }

        @Override
        public int deleteOlderThan(long createdAtExclusive) {
            return 0;
        }
    }

    private static final class MemoryStore implements RegistryStore {
        private GatewayRecord gateway;
        private List<ToolRecord> tools = new ArrayList<>();
        private List<ResourceRecord> resources = new ArrayList<>();
        private List<PromptRecord> prompts = new ArrayList<>();

        MemoryStore(GatewayRecord gateway) {
            this.gateway = gateway;
        }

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
            gateway = value;
            return value;
        }

        @Override
        public GatewayRecord updateGateway(GatewayRecord value) {
            gateway = value;
            return value;
        }

        @Override
        public boolean deleteGateway(String id) {
            return false;
        }

        @Override
        public void replaceSnapshot(
                String gatewayId,
                List<ToolRecord> newTools,
                List<ResourceRecord> newResources,
                List<PromptRecord> newPrompts) {
            tools = List.copyOf(newTools);
            resources = List.copyOf(newResources);
            prompts = List.copyOf(newPrompts);
            gateway = new GatewayRecord(
                    gateway.id(),
                    gateway.name(),
                    gateway.url(),
                    gateway.transport(),
                    gateway.authType(),
                    gateway.oauthConfig(),
                    gateway.enabled(),
                    gateway.visibility(),
                    gateway.teamId(),
                    gateway.ownerId(),
                    gateway.addHeaders(),
                    gateway.removeHeaders(),
                    gateway.createdAt(),
                    System.currentTimeMillis(),
                    gateway.version() + 1,
                    tools.size(),
                    prompts.size(),
                    resources.size());
        }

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
        public Optional<ResourceRecord> getResource(String id) {
            return resources.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return resources;
        }

        @Override
        public List<PromptRecord> listPrompts() {
            return prompts;
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return prompts.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        @Override
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return prompts;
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
}
