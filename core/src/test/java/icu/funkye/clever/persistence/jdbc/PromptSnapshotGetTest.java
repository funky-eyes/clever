package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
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
import icu.funkye.clever.plugins.PromptPostFetchContext;
import icu.funkye.clever.plugins.PromptPreFetchContext;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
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
import tools.jackson.databind.node.ObjectNode;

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

class PromptSnapshotGetTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void listSnapshotExposesOnlyProvenLocalPromptLookupWithoutChangingLegacyHashHandling() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:prompt_list_lookup_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var local = new JdbcLocalCatalogStore(ds, SecretCipher.fromBase64(Optional.empty()));
        long now = System.currentTimeMillis();
        local.createPrompt(new LocalPromptRecord(
                "p",
                "hello",
                "hello",
                null,
                "Hello",
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                1));
        var current = listView(ds);
        assertThat(current.supportsLocalOnlyPromptGet()).isTrue();
        assertThat(current.findLocalOnlyPromptByName("hello"))
                .contains(local.findPromptByName("hello").orElseThrow());
        assertThat(current.findLocalOnlyPromptByName("HELLO")).isEmpty();
        assertThatThrownBy(() -> current.findLocalPromptByName("hello"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Resource/Prompt snapshot lookup unavailable");

        try (var connection = ds.getConnection();
                var statement = connection.prepareStatement(
                        "UPDATE clever_local_prompt SET name_hash=UPPER(name_hash) WHERE id=?")) {
            statement.setString(1, "p");
            assertThat(statement.executeUpdate()).isOne();
        }
        var noncanonical = listView(ds);
        assertThat(noncanonical.listLocalPrompts(true)).hasSize(1);
        assertThat(noncanonical.supportsLocalOnlyPromptGet()).isFalse();
        assertThatThrownBy(() -> noncanonical.findLocalOnlyPromptByName("hello"))
                .isInstanceOf(IllegalStateException.class);
    }

    private static JdbcResourcePromptSnapshot listView(JdbcDataSource ds) throws Exception {
        try (var connection = ds.getConnection()) {
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_SERIALIZABLE);
            return JdbcResourcePromptSnapshot.loadLists(connection, true);
        }
    }

    @Test
    void localPromptValidatesInputsAndFencesPluginHooksWithoutDatabaseReads() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:prompt_snapshot_get_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var local = new JdbcLocalCatalogStore(ds, cipher);
        long now = System.currentTimeMillis();
        var definitions = JSON.createArrayNode();
        definitions.addObject().put("name", "who").put("required", true);
        local.createPrompt(new LocalPromptRecord(
                "lp",
                "hello",
                "hello",
                null,
                "Hi {{who}}",
                definitions,
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                1));
        local.createPrompt(new LocalPromptRecord(
                "lp2",
                "shared",
                "shared",
                null,
                "x",
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                1));
        local.createPrompt(new LocalPromptRecord(
                "lp3",
                "hidden",
                "hidden",
                null,
                "x",
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                1));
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
                "g", List.of(), List.of(), List.of(prompt("fp", "federated", now), prompt("fp2", "shared", now)));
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
                        Set.of(),
                        Set.of("lp", "lp2", "fp", "fp2"),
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
        try (var c = ds.getConnection();
                var s = c.prepareStatement("UPDATE clever_server SET enabled=FALSE WHERE id=?")) {
            s.setString(1, "s");
            assertThat(s.executeUpdate()).isEqualTo(1);
        }
        var revoked = new McpSnapshotAccess.View(loader.load(), Principal.bootstrap());
        var current = new AtomicReference<>(view);
        var request =
                new GatewayRequest("POST", "/mcp", "", Map.of(), new byte[0], null).withPrincipal(view.principal());
        AtomicBoolean removeRequired = new AtomicBoolean();
        AtomicBoolean invalidType = new AtomicBoolean();
        AtomicBoolean denyPre = new AtomicBoolean();
        AtomicBoolean revokePre = new AtomicBoolean();
        AtomicBoolean revokePost = new AtomicBoolean();
        AtomicBoolean denyPost = new AtomicBoolean();
        AtomicBoolean expired = new AtomicBoolean();
        AtomicBoolean expirePost = new AtomicBoolean();
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "prompt-test";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH);
            }

            public PluginDecision onPromptPreFetch(PromptPreFetchContext context) {
                if (revokePre.get()) current.set(revoked);
                if (denyPre.get()) return PluginDecision.deny("blocked");
                ObjectNode arguments = (ObjectNode) context.arguments().deepCopy();
                if (removeRequired.get()) arguments.remove("who");
                if (invalidType.get()) arguments.put("who", 3);
                return PluginDecision.allow(arguments);
            }

            public PluginDecision onPromptPostFetch(PromptPostFetchContext context) {
                if (revokePost.get()) current.set(revoked);
                if (expirePost.get()) expired.set(true);
                if (denyPost.get()) return PluginDecision.deny("blocked");
                return PluginDecision.allow(context.result());
            }
        };
        try (var pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            McpSnapshotAccess access = ignored -> {
                if (expired.get()) throw new SnapshotUnavailableException();
                return current.get();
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
            ObjectNode params = JSON.createObjectNode();
            params.putObject("arguments").put("who", "Ada");
            assertThat(service.getPrompt("hello", params, request, view)
                            .path("messages")
                            .get(0)
                            .path("content")
                            .path("text")
                            .asText())
                    .isEqualTo("Hi Ada");
            assertThatThrownBy(() -> service.getPrompt("hello", JSON.createObjectNode(), request, view))
                    .isInstanceOf(McpServiceException.class);
            ObjectNode invalid = JSON.createObjectNode();
            invalid.put("arguments", "bad");
            assertThatThrownBy(() -> service.getPrompt("hello", invalid, request, view))
                    .isInstanceOf(McpServiceException.class);
            invalid.putObject("arguments").put("who", 3);
            assertThatThrownBy(() -> service.getPrompt("hello", invalid, request, view))
                    .isInstanceOf(McpServiceException.class);
            removeRequired.set(true);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            removeRequired.set(false);
            invalidType.set(true);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            invalidType.set(false);
            denyPre.set(true);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            denyPre.set(false);
            assertThatThrownBy(() -> service.getPrompt("shared", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            assertThatThrownBy(() -> service.getPrompt("federated", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            assertThatThrownBy(() -> service.getPrompt("hidden", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            denyPost.set(true);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            denyPost.set(false);
            revokePre.set(true);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            revokePre.set(false);
            current.set(view);
            revokePost.set(true);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request, view))
                    .isInstanceOf(McpServiceException.class);
            revokePost.set(false);
            current.set(view);
            expirePost.set(true);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request, view))
                    .isInstanceOf(SnapshotUnavailableException.class);
            assertThatThrownBy(() -> service.getPrompt("hello", params, request))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    private static PromptRecord prompt(String id, String name, long now) {
        return new PromptRecord(
                id, "g", name, null, JSON.createArrayNode(), null, true, Visibility.PUBLIC, null, null, now, now, 1);
    }

    private static <T> T noReads(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            throw new AssertionError("Unexpected " + type.getSimpleName() + " access: " + method.getName());
        }));
    }
}
