package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourcePromptSnapshotListTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void snapshotListsMatchLegacyAndEnforceServerScopeWithoutStoreReads() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:resource_prompt_list_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var store = new JdbcRegistryStore(ds, cipher);
        var local = new JdbcLocalCatalogStore(ds, cipher);
        long now = System.currentTimeMillis();
        store.createGateway(new GatewayRecord(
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
        store.replaceSnapshot(
                "g",
                List.of(),
                List.of(
                        resource("r1", "test://one", true, now),
                        resource("r2", "test://duplicate", true, now),
                        resource("r3", "test://disabled", false, now)),
                List.of(
                        prompt("p1", "one", true, now),
                        prompt("p2", "duplicate", true, now),
                        prompt("p3", "disabled", false, now)));
        local.createResource(new LocalResourceRecord(
                "lr",
                "test://duplicate",
                "local",
                null,
                "text/plain",
                "body",
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                1));
        local.createPrompt(new LocalPromptRecord(
                "lp",
                "duplicate",
                "local",
                null,
                "template",
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                1));
        var serverStore = new JdbcServerStore(ds);
        ServerRecord server = serverStore.create(new ServerRecord(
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
                Set.of("r1"),
                Set.of("p1"),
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
                null,
                null,
                true);
        var snapshot = loader.load();
        var principal = Principal.bootstrap();
        var view = new McpSnapshotAccess.View(snapshot, principal);
        var request = new GatewayRequest("POST", "/mcp", "", Map.of(), new byte[0], null).withPrincipal(principal);
        var legacy = service(store, local, null, null);
        var guarded = service(noReads(RegistryStore.class), noReads(LocalCatalogStore.class), null, ignored -> view);
        assertThat(guarded.listResources(request, view)).isEqualTo(legacy.listResources(request));
        assertThat(guarded.listPrompts(request, view)).isEqualTo(legacy.listPrompts(request));
        assertThat(guarded.listResources(request, view)).hasSize(1);
        assertThat(guarded.listPrompts(request, view)).hasSize(1);
        assertThatThrownBy(() -> guarded.listResources(request)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> guarded.listPrompts(request)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> guarded.listResources(request, null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> guarded.listPrompts(request, null)).isInstanceOf(IllegalStateException.class);

        var scoped = service(noReads(RegistryStore.class), noReads(LocalCatalogStore.class), server, ignored -> view);
        assertThat(scoped.listResources(request, view)).hasSize(1);
        assertThat(scoped.listResources(request, view).get(0).path("uri").asText())
                .isEqualTo("test://one");
        assertThat(scoped.listPrompts(request, view)).hasSize(1);
        assertThat(scoped.listPrompts(request, view).get(0).path("name").asText())
                .isEqualTo("one");

        var unprivileged =
                new Principal("limited", CredentialType.SESSION, Set.of(), Map.of(), Set.of(), false, null, null);
        var deniedView = new McpSnapshotAccess.View(snapshot, unprivileged);
        var deniedRequest = request.withPrincipal(unprivileged);
        var denied =
                service(noReads(RegistryStore.class), noReads(LocalCatalogStore.class), null, ignored -> deniedView);
        assertThatThrownBy(() -> denied.listResources(deniedRequest, deniedView))
                .isInstanceOf(McpServiceException.class);
        assertThatThrownBy(() -> denied.listPrompts(deniedRequest, deniedView)).isInstanceOf(McpServiceException.class);

        var missing = new JdbcCompositeSnapshotLoader(
                        ds, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(true, false, false), false)
                .load();
        var missingView = new McpSnapshotAccess.View(missing, principal);
        var noCatalog =
                service(noReads(RegistryStore.class), noReads(LocalCatalogStore.class), null, ignored -> missingView);
        assertThatThrownBy(() -> noCatalog.listResources(request, missingView))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> noCatalog.listPrompts(request, missingView)).isInstanceOf(IllegalStateException.class);

        AtomicInteger calls = new AtomicInteger();
        var expired = service(noReads(RegistryStore.class), noReads(LocalCatalogStore.class), null, ignored -> {
            if (calls.incrementAndGet() == 2) throw new SnapshotUnavailableException();
            return view;
        });
        assertThatThrownBy(() -> expired.listResources(request, view)).isInstanceOf(SnapshotUnavailableException.class);
        calls.set(0);
        assertThatThrownBy(() -> expired.listPrompts(request, view)).isInstanceOf(SnapshotUnavailableException.class);
        calls.set(0);
        var changed = service(
                noReads(RegistryStore.class),
                noReads(LocalCatalogStore.class),
                null,
                ignored -> calls.incrementAndGet() == 1 ? view : missingView);
        assertThatThrownBy(() -> changed.listResources(request, view)).isInstanceOf(McpServiceException.class);
        calls.set(0);
        assertThatThrownBy(() -> changed.listPrompts(request, view)).isInstanceOf(McpServiceException.class);
    }

    private static RegistryMcpGatewayService service(
            RegistryStore registry, LocalCatalogStore local, ServerRecord server, McpSnapshotAccess access) {
        TaskStore tasks = (TaskStore) Proxy.newProxyInstance(
                ResourcePromptSnapshotListTest.class.getClassLoader(),
                new Class<?>[] {TaskStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("available")) return false;
                    throw new AssertionError("Unexpected task access: " + method.getName());
                });
        return new RegistryMcpGatewayService(
                registry,
                null,
                tasks,
                null,
                server,
                local,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                PluginPipeline.disabled(),
                false,
                false,
                null,
                access);
    }

    private static <T> T noReads(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            throw new AssertionError("Unexpected " + type.getSimpleName() + " access: " + method.getName());
        }));
    }

    private static ResourceRecord resource(String id, String uri, boolean enabled, long now) {
        return new ResourceRecord(
                id, "g", uri, id, null, "text/plain", null, enabled, Visibility.PUBLIC, null, null, now, now, 1);
    }

    private static PromptRecord prompt(String id, String name, boolean enabled, long now) {
        return new PromptRecord(
                id, "g", name, null, JSON.createArrayNode(), null, enabled, Visibility.PUBLIC, null, null, now, now, 1);
    }
}
