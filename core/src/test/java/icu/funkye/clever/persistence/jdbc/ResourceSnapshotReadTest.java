package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;
import icu.funkye.clever.tasks.TaskStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourceSnapshotReadTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void listSnapshotOffersOnlyCanonicalLocalResourcesWithoutChangingPromptOrListBehavior() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:resource_local_lookup_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var local = new JdbcLocalCatalogStore(ds, cipher);
        long now = System.currentTimeMillis();
        local.createResource(resource("local", "test://local", now));
        var snapshot = listView(ds);
        assertThat(snapshot.supportsLocalOnlyResourceRead()).isTrue();
        assertThat(snapshot.findLocalOnlyResourceByUri("test://local"))
                .contains(local.findResourceByUri("test://local").orElseThrow());
        assertThat(snapshot.findLocalOnlyResourceByUri("test://LOCAL")).isEmpty();
        assertThatThrownBy(() -> snapshot.findLocalResourceByUri("test://local"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Resource/Prompt snapshot lookup unavailable");
        assertThat(snapshot.supportsLocalOnlyPromptGet()).isTrue();

        try (var connection = ds.getConnection();
                var statement = connection.prepareStatement(
                        "UPDATE clever_local_resource SET uri_hash=UPPER(uri_hash) WHERE id=?")) {
            statement.setString(1, "local");
            assertThat(statement.executeUpdate()).isOne();
        }
        var noncanonical = listView(ds);
        assertThat(noncanonical.listLocalResources(true)).hasSize(1);
        assertThat(noncanonical.supportsLocalOnlyResourceRead()).isFalse();
        assertThat(noncanonical.supportsLocalOnlyPromptGet()).isTrue();
        assertThatThrownBy(() -> noncanonical.findLocalOnlyResourceByUri("test://local"))
                .isInstanceOf(IllegalStateException.class);

        var registry = new JdbcRegistryStore(ds, cipher);
        registry.createGateway(new GatewayRecord(
                "g",
                "gateway",
                "https://example.invalid/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                now,
                now,
                1,
                0,
                0,
                0));
        registry.replaceSnapshot(
                "g",
                List.of(),
                List.of(new ResourceRecord(
                        "f",
                        "g",
                        "test://local",
                        "f",
                        null,
                        "text/plain",
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        now,
                        now,
                        1)),
                List.of());
        var federated = listView(ds);
        assertThat(federated.supportsLocalOnlyResourceRead()).isFalse();
        assertThat(federated.supportsLocalOnlyPromptGet()).isTrue();
        assertThat(federated.listResources(true)).hasSize(1);
    }

    private static JdbcResourcePromptSnapshot listView(JdbcDataSource ds) throws Exception {
        try (var connection = ds.getConnection()) {
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_SERIALIZABLE);
            return JdbcResourcePromptSnapshot.loadLists(connection, true);
        }
    }

    @Test
    void pluginRewritesAreReauthorizedAndPostFetchExpiryDoesNotReturnData() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:resource_snapshot_read_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var local = new JdbcLocalCatalogStore(ds, cipher);
        long now = System.currentTimeMillis();
        local.createResource(resource("r1", "test://allowed", now));
        local.createResource(resource("r2", "test://other", now));
        local.createResource(resource("r3", "test://shared", now));
        var registry = new JdbcRegistryStore(ds, cipher);
        registry.createGateway(new GatewayRecord(
                "g",
                "gateway",
                "https://example.invalid/mcp",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                now,
                now,
                1,
                0,
                0,
                0));
        registry.replaceSnapshot(
                "g",
                List.of(),
                List.of(new ResourceRecord(
                        "rf",
                        "g",
                        "test://shared",
                        "shared",
                        null,
                        "text/plain",
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        now,
                        now,
                        1)),
                List.of());
        ServerRecord server = new JdbcServerStore(ds)
                .create(new ServerRecord(
                        "s",
                        "server",
                        null,
                        null,
                        List.of(),
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        Set.of(),
                        Set.of("r1", "r3", "rf"),
                        Set.of(),
                        Set.of(),
                        Set.of(),
                        now,
                        now,
                        1));
        var loader = new JdbcCompositeSnapshotLoader(
                ds,
                cipher,
                new JdbcToolDiscoverySnapshotData.Capabilities(true, false, false),
                false,
                new JdbcPluginPolicySnapshotLoader.Capabilities(true, false, false),
                null,
                true);
        var view = new McpSnapshotAccess.View(loader.load(), Principal.bootstrap());
        try (var connection = ds.getConnection();
                var statement = connection.prepareStatement("UPDATE clever_server SET enabled=FALSE WHERE id=?")) {
            statement.setString(1, "s");
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
        var revokedView = new McpSnapshotAccess.View(loader.load(), Principal.bootstrap());
        AtomicReference<McpSnapshotAccess.View> currentView = new AtomicReference<>(view);
        var request =
                new GatewayRequest("POST", "/mcp", "", Map.of(), new byte[0], null).withPrincipal(view.principal());
        AtomicReference<String> rewritten = new AtomicReference<>();
        AtomicBoolean expireDuringPost = new AtomicBoolean();
        AtomicBoolean alterReservedMetadata = new AtomicBoolean();
        AtomicBoolean denyPost = new AtomicBoolean();
        AtomicBoolean revokeDuringPre = new AtomicBoolean();
        AtomicBoolean revokeDuringPost = new AtomicBoolean();
        AtomicBoolean expired = new AtomicBoolean();
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "resource-test";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);
            }

            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                if (revokeDuringPre.get()) currentView.set(revokedView);
                var payload = context.payload();
                if (rewritten.get() != null) payload.put("uri", rewritten.get());
                if (alterReservedMetadata.get()) {
                    ((tools.jackson.databind.node.ObjectNode) payload.get("metadata"))
                            .put("io.modelcontextprotocol/protocolVersion", "tampered");
                }
                return PluginDecision.allow(payload);
            }

            public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
                if (revokeDuringPost.get()) currentView.set(revokedView);
                if (expireDuringPost.get()) expired.set(true);
                if (denyPost.get()) return PluginDecision.deny("blocked");
                return PluginDecision.allow(context.content());
            }
        };
        try (var pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            McpSnapshotAccess access = ignored -> {
                if (expired.get()) throw new SnapshotUnavailableException();
                return currentView.get();
            };
            TaskStore tasks = (TaskStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {TaskStore.class}, (proxy, method, args) -> {
                        if (method.getName().equals("available")) return false;
                        throw new AssertionError("Unexpected task access");
                    });
            var service = new RegistryMcpGatewayService(
                    noReads(RegistryStore.class),
                    null,
                    tasks,
                    null,
                    server,
                    noReads(LocalCatalogStore.class),
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    pipeline,
                    false,
                    false,
                    null,
                    access);
            var params = JSON.createObjectNode();
            assertThat(service.readResource("test://allowed", params, request, view)
                            .path("contents")
                            .get(0)
                            .path("text")
                            .asText())
                    .isEqualTo("secret-r1");
            rewritten.set("test://other");
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            rewritten.set("test://shared");
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            rewritten.set(null);
            alterReservedMetadata.set(true);
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            alterReservedMetadata.set(false);
            denyPost.set(true);
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            denyPost.set(false);
            revokeDuringPre.set(true);
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            revokeDuringPre.set(false);
            currentView.set(view);
            revokeDuringPost.set(true);
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            revokeDuringPost.set(false);
            currentView.set(view);
            expireDuringPost.set(true);
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request, view))
                    .isInstanceOf(SnapshotUnavailableException.class);
            assertThatThrownBy(() -> service.readResource("test://allowed", params, request))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    private static LocalResourceRecord resource(String id, String uri, long now) {
        return new LocalResourceRecord(
                id,
                uri,
                id,
                null,
                "text/plain",
                "secret-" + id,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                1);
    }

    private static <T> T noReads(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            throw new AssertionError("Unexpected " + type.getSimpleName() + " access: " + method.getName());
        }));
    }
}
