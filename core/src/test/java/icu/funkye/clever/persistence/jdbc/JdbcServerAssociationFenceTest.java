package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.auth.IdentityConflictException;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerAssociationSnapshot;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcServerAssociationFenceTest {
    private HikariDataSource dataSource;
    private JdbcLocalCatalogStore localStore;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:server-association-fence;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(6);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        localStore = new JdbcLocalCatalogStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void concurrentServerAssociationWinsBeforeLocalDeleteCanObserveUnreferencedState() throws Exception {
        LocalToolRecord tool = localStore.createTool(tool(UUID.randomUUID().toString(), "race-tool"));

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch deleteLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release Server association write");
                }
            }
        });
        DataSource deleteDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery")
                    && sql.contains("SELECT version FROM clever_local_tool WHERE id=? FOR UPDATE")) {
                deleteLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcLocalCatalogStore deletingStore =
                new JdbcLocalCatalogStore(deleteDataSource, SecretCipher.fromBase64(Optional.empty()));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ServerRecord> create = executor.submit(() ->
                    serverStore.create(server(UUID.randomUUID().toString(), Set.of(tool.id()), Set.of(), Set.of())));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Boolean> delete =
                    executor.submit(() -> deletingStore.deleteToolIfVersion(tool.id(), tool.version()));

            assertThat(deleteLockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(delete.isDone())
                    .as("DELETE must wait for the Server transaction holding the local Tool row lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            ServerRecord created = create.get(5, TimeUnit.SECONDS);
            assertThat(created.toolIds()).containsExactly(tool.id());

            assertThatThrownBy(() -> delete.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("Tool is associated with a Virtual Server");
            assertThat(localStore.getTool(tool.id())).isPresent();
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void serverAssociationLocksFederatedChildrenInGlobalTypeOrder() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-lock-order",
                "gateway-lock-order",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);

        ToolRecord tool = new ToolRecord(
                "lock-order-tool",
                gateway.id(),
                "lock-order-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        icu.funkye.clever.registry.ResourceRecord resource = new icu.funkye.clever.registry.ResourceRecord(
                "lock-order-resource",
                gateway.id(),
                "demo://lock-order",
                "lock-order-resource",
                null,
                "text/plain",
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        icu.funkye.clever.registry.PromptRecord prompt = new icu.funkye.clever.registry.PromptRecord(
                "lock-order-prompt",
                gateway.id(),
                "lock-order-prompt",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode(),
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));

        java.util.concurrent.CopyOnWriteArrayList<String> lockedTables =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        DataSource orderedDataSource = intercept(dataSource, (sql, method) -> {
            if (!method.equals("executeQuery") || !sql.contains(" WHERE id=? FOR UPDATE")) return;
            if (sql.contains("FROM clever_tool ")) lockedTables.add("tool");
            else if (sql.contains("FROM clever_resource ")) lockedTables.add("resource");
            else if (sql.contains("FROM clever_prompt ")) lockedTables.add("prompt");
        });

        JdbcServerStore serverStore = new JdbcServerStore(orderedDataSource);
        List<ServerAssociationSnapshot> reverseSnapshots = List.of(
                new ServerAssociationSnapshot(
                        ServerAssociationSnapshot.EntityType.PROMPT,
                        prompt.id(),
                        ServerAssociationSnapshot.Provider.FEDERATED,
                        prompt.version(),
                        prompt.visibility(),
                        prompt.teamId(),
                        prompt.ownerId()),
                new ServerAssociationSnapshot(
                        ServerAssociationSnapshot.EntityType.RESOURCE,
                        resource.id(),
                        ServerAssociationSnapshot.Provider.FEDERATED,
                        resource.version(),
                        resource.visibility(),
                        resource.teamId(),
                        resource.ownerId()),
                new ServerAssociationSnapshot(
                        ServerAssociationSnapshot.EntityType.TOOL,
                        tool.id(),
                        ServerAssociationSnapshot.Provider.FEDERATED,
                        tool.version(),
                        tool.visibility(),
                        tool.teamId(),
                        tool.ownerId()));

        serverStore.create(
                server(UUID.randomUUID().toString(), Set.of(tool.id()), Set.of(resource.id()), Set.of(prompt.id())),
                reverseSnapshots);

        assertThat(lockedTables).containsExactly("tool", "resource", "prompt");
    }

    @Test
    void concurrentServerAssociationWinsBeforeGatewayScopeNarrowing() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-scope-race",
                "gateway-scope-race",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);
        ToolRecord tool = new ToolRecord(
                "gateway-scope-race-tool",
                gateway.id(),
                "gateway-scope-race-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(tool), List.of(), List.of());

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch scopeChildLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release Gateway scope race association");
                }
            }
        });
        DataSource updateDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery")
                    && sql.contains("SELECT id FROM clever_tool WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
                scopeChildLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcRegistryStore updatingStore = new JdbcRegistryStore(updateDataSource, cipher);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        String serverId = UUID.randomUUID().toString();
        try {
            Future<ServerRecord> create =
                    executor.submit(() -> serverStore.create(server(serverId, Set.of(tool.id()), Set.of(), Set.of())));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            GatewayRecord persisted = registry.getGateway(gateway.id()).orElseThrow();
            GatewayRecord narrowed = new GatewayRecord(
                    persisted.id(),
                    persisted.name(),
                    persisted.url(),
                    persisted.transport(),
                    persisted.authType(),
                    persisted.oauthConfig(),
                    persisted.enabled(),
                    Visibility.PRIVATE,
                    null,
                    "owner-b",
                    persisted.addHeaders(),
                    persisted.removeHeaders(),
                    persisted.createdAt(),
                    2L,
                    persisted.version(),
                    persisted.toolCount(),
                    persisted.promptCount(),
                    persisted.resourceCount());

            Future<GatewayRecord> update = executor.submit(() -> updatingStore.updateGateway(narrowed));

            assertThat(scopeChildLockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(update.isDone())
                    .as("Gateway scope mutation must wait for the Server transaction holding the Tool row lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            assertThat(create.get(5, TimeUnit.SECONDS).toolIds()).containsExactly(tool.id());
            assertThatThrownBy(() -> update.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class)
                    .hasRootCauseMessage("Gateway scope mutation would invalidate Virtual Server association: gateway="
                            + gateway.id() + ", entity_type=tool, entity_id=" + tool.id()
                            + ", server=" + serverId);

            assertThat(registry.getGateway(gateway.id()).orElseThrow().visibility())
                    .isEqualTo(Visibility.PUBLIC);
            assertThat(registry.getTool(tool.id()).orElseThrow().visibility()).isEqualTo(Visibility.PUBLIC);
            assertThat(serverStore.get(serverId).orElseThrow().toolIds()).containsExactly(tool.id());
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentServerAssociationWinsBeforeGatewayDisable() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-enabled-race",
                "gateway-enabled-race",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);
        ToolRecord candidate = new ToolRecord(
                "gateway-enabled-race-tool",
                gateway.id(),
                "gateway-enabled-race-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(candidate), List.of(), List.of());
        ToolRecord authorized = registry.getTool(candidate.id()).orElseThrow();

        ServerAssociationSnapshot snapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.TOOL,
                authorized.id(),
                ServerAssociationSnapshot.Provider.FEDERATED,
                authorized.version(),
                authorized.visibility(),
                authorized.teamId(),
                authorized.ownerId(),
                gateway.id());

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch gatewayLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release Gateway enabled race association");
                }
            }
        });
        DataSource updateDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery") && sql.contains("FROM clever_gateway WHERE id=? FOR UPDATE")) {
                gatewayLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcRegistryStore updatingStore = new JdbcRegistryStore(updateDataSource, cipher);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        String serverId = UUID.randomUUID().toString();
        try {
            Future<ServerRecord> create = executor.submit(() -> serverStore.create(
                    server(serverId, Set.of(authorized.id()), Set.of(), Set.of()), List.of(snapshot)));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            GatewayRecord persisted = registry.getGateway(gateway.id()).orElseThrow();
            GatewayRecord disabled = new GatewayRecord(
                    persisted.id(),
                    persisted.name(),
                    persisted.url(),
                    persisted.transport(),
                    persisted.authType(),
                    persisted.oauthConfig(),
                    false,
                    persisted.visibility(),
                    persisted.teamId(),
                    persisted.ownerId(),
                    persisted.addHeaders(),
                    persisted.removeHeaders(),
                    persisted.createdAt(),
                    2L,
                    persisted.version(),
                    persisted.toolCount(),
                    persisted.promptCount(),
                    persisted.resourceCount());

            Future<GatewayRecord> update = executor.submit(() -> updatingStore.updateGateway(disabled));

            assertThat(gatewayLockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(update.isDone())
                    .as("Gateway disable must wait for the Server transaction holding the parent Gateway lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            assertThat(create.get(5, TimeUnit.SECONDS).toolIds()).containsExactly(authorized.id());
            assertThat(update.get(5, TimeUnit.SECONDS).enabled()).isFalse();
            assertThat(serverStore.get(serverId).orElseThrow().toolIds()).containsExactly(authorized.id());
            assertThat(registry.getGateway(gateway.id()).orElseThrow().enabled())
                    .isFalse();
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void gatewayDisableWinningBeforeServerAssociationInvalidatesStaleAvailabilitySnapshot() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-disabled-first",
                "gateway-disabled-first",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);
        ToolRecord candidate = new ToolRecord(
                "gateway-disabled-first-tool",
                gateway.id(),
                "gateway-disabled-first-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(candidate), List.of(), List.of());
        ToolRecord authorized = registry.getTool(candidate.id()).orElseThrow();

        ServerAssociationSnapshot staleSnapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.TOOL,
                authorized.id(),
                ServerAssociationSnapshot.Provider.FEDERATED,
                authorized.version(),
                authorized.visibility(),
                authorized.teamId(),
                authorized.ownerId(),
                gateway.id());

        GatewayRecord persisted = registry.getGateway(gateway.id()).orElseThrow();
        GatewayRecord disabled = new GatewayRecord(
                persisted.id(),
                persisted.name(),
                persisted.url(),
                persisted.transport(),
                persisted.authType(),
                persisted.oauthConfig(),
                false,
                persisted.visibility(),
                persisted.teamId(),
                persisted.ownerId(),
                persisted.addHeaders(),
                persisted.removeHeaders(),
                persisted.createdAt(),
                2L,
                persisted.version(),
                persisted.toolCount(),
                persisted.promptCount(),
                persisted.resourceCount());
        registry.updateGateway(disabled);

        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        String serverId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        server(serverId, Set.of(authorized.id()), Set.of(), Set.of()), List.of(staleSnapshot)))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining(
                        "Associated federated gateway became unavailable before Server persistence: " + gateway.id());

        assertThat(serverStore.get(serverId)).isEmpty();
        assertThat(registry.getTool(authorized.id()).orElseThrow().enabled()).isTrue();
        assertThat(registry.getGateway(gateway.id()).orElseThrow().enabled()).isFalse();
    }

    @Test
    void gatewayScopeNarrowingWinningBeforeServerAssociationInvalidatesStaleSnapshot() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-scope-first",
                "gateway-scope-first",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);
        ToolRecord candidate = new ToolRecord(
                "gateway-scope-first-tool",
                gateway.id(),
                "gateway-scope-first-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(candidate), List.of(), List.of());
        ToolRecord authorized = registry.getTool(candidate.id()).orElseThrow();

        ServerAssociationSnapshot staleSnapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.TOOL,
                authorized.id(),
                ServerAssociationSnapshot.Provider.FEDERATED,
                authorized.version(),
                authorized.visibility(),
                authorized.teamId(),
                authorized.ownerId());

        GatewayRecord persisted = registry.getGateway(gateway.id()).orElseThrow();
        GatewayRecord narrowed = new GatewayRecord(
                persisted.id(),
                persisted.name(),
                persisted.url(),
                persisted.transport(),
                persisted.authType(),
                persisted.oauthConfig(),
                persisted.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-b",
                persisted.addHeaders(),
                persisted.removeHeaders(),
                persisted.createdAt(),
                2L,
                persisted.version(),
                persisted.toolCount(),
                persisted.promptCount(),
                persisted.resourceCount());
        registry.updateGateway(narrowed);

        ToolRecord narrowedTool = registry.getTool(authorized.id()).orElseThrow();
        assertThat(narrowedTool.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(narrowedTool.version()).isGreaterThan(authorized.version());

        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        String serverId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        server(serverId, Set.of(authorized.id()), Set.of(), Set.of()), List.of(staleSnapshot)))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("authorization snapshot changed before Server persistence");

        assertThat(serverStore.get(serverId)).isEmpty();
    }

    @Test
    void concurrentServerAssociationWinsBeforeGatewayDelete() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-delete-race",
                "gateway-delete-race",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);
        ToolRecord tool = new ToolRecord(
                "gateway-delete-race-tool",
                gateway.id(),
                "gateway-delete-race-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(tool), List.of(), List.of());

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch deleteChildLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release Gateway delete race association");
                }
            }
        });
        DataSource deleteDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery")
                    && sql.contains("SELECT id FROM clever_tool WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
                deleteChildLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcRegistryStore deletingStore = new JdbcRegistryStore(deleteDataSource, cipher);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        String serverId = UUID.randomUUID().toString();
        try {
            Future<ServerRecord> create =
                    executor.submit(() -> serverStore.create(server(serverId, Set.of(tool.id()), Set.of(), Set.of())));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Boolean> delete =
                    executor.submit(() -> deletingStore.deleteGatewayIfVersion(gateway.id(), gateway.version()));

            assertThat(deleteChildLockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(delete.isDone())
                    .as("Gateway DELETE must wait for the Server transaction holding the Tool row lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            assertThat(create.get(5, TimeUnit.SECONDS).toolIds()).containsExactly(tool.id());
            assertThatThrownBy(() -> delete.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class)
                    .hasRootCauseMessage("Gateway cannot be deleted while Virtual Server references tool: gateway="
                            + gateway.id() + ", entity_id=" + tool.id() + ", server=" + serverId);

            assertThat(registry.getGateway(gateway.id())).isPresent();
            assertThat(registry.getTool(tool.id())).isPresent();
            assertThat(serverStore.get(serverId).orElseThrow().toolIds()).containsExactly(tool.id());
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void gatewayDeleteWinningBeforeServerAssociationLeavesNoDanglingReference() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-delete-first",
                "gateway-delete-first",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);
        ToolRecord tool = new ToolRecord(
                "gateway-delete-first-tool",
                gateway.id(),
                "gateway-delete-first-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(tool), List.of(), List.of());

        assertThat(registry.deleteGatewayIfVersion(gateway.id(), gateway.version()))
                .isTrue();
        assertThat(registry.getGateway(gateway.id())).isEmpty();
        assertThat(registry.getTool(tool.id())).isEmpty();

        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        String serverId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(server(serverId, Set.of(tool.id()), Set.of(), Set.of())))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Associated tool disappeared before Server persistence");
        assertThat(serverStore.get(serverId)).isEmpty();
    }

    @Test
    void concurrentServerAssociationWinsBeforeFederatedRefreshCanRemoveTool() throws Exception {
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        JdbcRegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-race",
                "gateway-race",
                "https://example.com/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
        registry.createGateway(gateway);
        ToolRecord tool = new ToolRecord(
                "federated-race-tool",
                gateway.id(),
                "race-tool",
                null,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode()
                        .put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        registry.replaceSnapshot(gateway.id(), List.of(tool), List.of(), List.of());

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch refreshLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release federated Server association write");
                }
            }
        });
        DataSource refreshDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery")
                    && sql.contains("SELECT * FROM clever_tool WHERE gateway_id=? ORDER BY id FOR UPDATE")) {
                refreshLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcRegistryStore refreshingStore = new JdbcRegistryStore(refreshDataSource, cipher);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        String serverId = UUID.randomUUID().toString();
        try {
            Future<ServerRecord> create =
                    executor.submit(() -> serverStore.create(server(serverId, Set.of(tool.id()), Set.of(), Set.of())));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> refresh = executor.submit(() -> {
                refreshingStore.replaceSnapshot(gateway.id(), List.of(), List.of(), List.of());
                return null;
            });

            assertThat(refreshLockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(refresh.isDone())
                    .as("federated refresh must wait for Server transaction holding the Tool row lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            assertThat(create.get(5, TimeUnit.SECONDS).toolIds()).containsExactly(tool.id());
            refresh.get(5, TimeUnit.SECONDS);

            ToolRecord tombstone = registry.getTool(tool.id()).orElseThrow();
            assertThat(tombstone.enabled()).isFalse();
            assertThat(tombstone.version()).isEqualTo(tool.version() + 1);
            assertThat(serverStore.get(serverId).orElseThrow().toolIds()).containsExactly(tool.id());
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentServerAssociationWinsBeforeA2AAndGrpcDelete() throws Exception {
        assertConcurrentA2ADeleteBlockedByServerAssociation();
        assertConcurrentGrpcDeleteBlockedByServerAssociation();
    }

    @Test
    void staleAuthorizedVersionCannotDeleteNewerA2AOrGrpcState() throws Exception {
        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        JdbcGrpcServiceStore grpcStore =
                new JdbcGrpcServiceStore(dataSource, SecretCipher.fromBase64(Optional.empty()));

        A2AAgentRecord a2a = a2aStore.create(
                a2aAgent(UUID.randomUUID().toString(), "delete-version-a2a", Visibility.PUBLIC, null, null, 0L));
        A2AAgentRecord a2aV2 = a2aStore.update(
                new A2AAgentRecord(
                        a2a.id(),
                        a2a.name() + "-v2",
                        a2a.endpointUrl(),
                        a2a.agentType(),
                        a2a.protocolVersion(),
                        a2a.description(),
                        a2a.passthroughHeaders(),
                        a2a.authType(),
                        a2a.authConfig(),
                        a2a.tags(),
                        a2a.timeoutMs(),
                        a2a.enabled(),
                        a2a.visibility(),
                        a2a.teamId(),
                        a2a.ownerId(),
                        a2a.createdAt(),
                        2L,
                        a2a.version()),
                a2a.version());

        assertThatThrownBy(() -> a2aStore.deleteIfVersion(a2a.id(), a2a.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("A2A agent version conflict before delete");
        assertThat(a2aStore.get(a2a.id()).orElseThrow().version()).isEqualTo(a2aV2.version());

        GrpcServiceRecord grpc = grpcStore.create(
                grpcService(UUID.randomUUID().toString(), "delete-version-grpc", Visibility.PUBLIC, null, null, 0L));
        GrpcServiceRecord grpcV2 = grpcStore.update(
                new GrpcServiceRecord(
                        grpc.id(),
                        grpc.name() + "-v2",
                        grpc.target(),
                        grpc.description(),
                        grpc.reflectionEnabled(),
                        grpc.tlsEnabled(),
                        grpc.tlsCertPath(),
                        grpc.tlsKeyPath(),
                        grpc.grpcMetadata(),
                        grpc.tags(),
                        grpc.timeoutMs(),
                        grpc.maxMessageBytes(),
                        grpc.enabled(),
                        grpc.visibility(),
                        grpc.teamId(),
                        grpc.ownerId(),
                        grpc.createdAt(),
                        2L,
                        grpc.version()),
                grpc.version());

        assertThatThrownBy(() -> grpcStore.deleteIfVersion(grpc.id(), grpc.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gRPC service version conflict before delete");
        assertThat(grpcStore.get(grpc.id()).orElseThrow().version()).isEqualTo(grpcV2.version());
    }

    @Test
    void deleteWinningBeforeServerAssociationLeavesNoDanglingA2AOrGrpcReference() throws Exception {
        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        JdbcGrpcServiceStore grpcStore =
                new JdbcGrpcServiceStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        JdbcServerStore serverStore = new JdbcServerStore(dataSource);

        A2AAgentRecord a2a = a2aStore.create(
                a2aAgent(UUID.randomUUID().toString(), "delete-first-a2a", Visibility.PUBLIC, null, null, 0L));
        assertThat(a2aStore.deleteIfVersion(a2a.id(), a2a.version())).isTrue();

        String a2aServerId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        server(a2aServerId, Set.of(), Set.of(), Set.of(), Set.of(a2a.id()), Set.of())))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Associated A2A agent disappeared before Server persistence");
        assertThat(serverStore.get(a2aServerId)).isEmpty();

        GrpcServiceRecord grpc = grpcStore.create(
                grpcService(UUID.randomUUID().toString(), "delete-first-grpc", Visibility.PUBLIC, null, null, 0L));
        assertThat(grpcStore.deleteIfVersion(grpc.id(), grpc.version())).isTrue();

        String grpcServerId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        server(grpcServerId, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(grpc.id()))))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Associated gRPC service disappeared before Server persistence");
        assertThat(serverStore.get(grpcServerId)).isEmpty();
    }

    @Test
    void storeBoundaryRejectsAssociationWhoseProviderDisappearedAfterValidation() throws Exception {
        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        String serverId = UUID.randomUUID().toString();
        String missingToolId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> serverStore.create(server(serverId, Set.of(missingToolId), Set.of(), Set.of())))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Associated tool disappeared before Server persistence");

        assertThat(serverStore.get(serverId)).isEmpty();
    }

    @Test
    void staleAuthorizationSnapshotCannotPersistAssociationAfterLocalToolScopeMutation() throws Exception {
        LocalToolRecord authorized =
                localStore.createTool(tool(UUID.randomUUID().toString(), "scope-race"));
        ServerAssociationSnapshot snapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.TOOL,
                authorized.id(),
                ServerAssociationSnapshot.Provider.LOCAL,
                authorized.version(),
                authorized.visibility(),
                authorized.teamId(),
                authorized.ownerId());

        LocalToolRecord privateMutation = new LocalToolRecord(
                authorized.id(),
                authorized.name(),
                authorized.displayName(),
                authorized.url(),
                authorized.requestType(),
                authorized.description(),
                authorized.headers(),
                authorized.inputSchema(),
                authorized.outputSchema(),
                authorized.annotations(),
                authorized.extensionMetadata(),
                authorized.jsonPathFilter(),
                authorized.tags(),
                authorized.authType(),
                authorized.authConfig(),
                authorized.rateLimit(),
                authorized.timeoutMs(),
                authorized.baseUrl(),
                authorized.pathTemplate(),
                authorized.queryMapping(),
                authorized.headerMapping(),
                authorized.cookieMapping(),
                authorized.bodyMode(),
                authorized.bodyArgument(),
                authorized.bodyContentType(),
                authorized.exposePassthrough(),
                authorized.allowlist(),
                authorized.pluginChainPre(),
                authorized.pluginChainPost(),
                authorized.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-b",
                authorized.createdAt(),
                2L,
                authorized.version());
        LocalToolRecord mutated = localStore.updateTool(privateMutation, authorized.version());

        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        String serverId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> serverStore.create(
                        server(serverId, Set.of(authorized.id()), Set.of(), Set.of()), List.of(snapshot)))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("authorization snapshot changed before Server persistence");

        assertThat(serverStore.get(serverId)).isEmpty();
        assertThat(localStore.getTool(authorized.id()).orElseThrow().version()).isEqualTo(mutated.version());
        assertThat(localStore.getTool(authorized.id()).orElseThrow().visibility())
                .isEqualTo(Visibility.PRIVATE);
    }

    @Test
    void teamMembershipRemovalRejectsExistingPrivateServerTeamDependencies() throws Exception {
        String userId = UUID.randomUUID().toString();
        String teamId = UUID.randomUUID().toString();
        insertUser(userId, "member-owner");
        insertTeam(teamId, "team-existing");
        insertTeamMember(teamId, userId);

        LocalToolRecord tool = localStore.createTool(teamTool(UUID.randomUUID().toString(), "team-tool", teamId));
        LocalResourceRecord resource =
                localStore.createResource(teamResource(UUID.randomUUID().toString(), "team-resource", teamId));
        LocalPromptRecord prompt =
                localStore.createPrompt(teamPrompt(UUID.randomUUID().toString(), "team-prompt", teamId));

        List<ServerAssociationSnapshot> snapshots = List.of(
                localSnapshot(ServerAssociationSnapshot.EntityType.TOOL, tool.id(), tool.version(), teamId),
                localSnapshot(ServerAssociationSnapshot.EntityType.RESOURCE, resource.id(), resource.version(), teamId),
                localSnapshot(ServerAssociationSnapshot.EntityType.PROMPT, prompt.id(), prompt.version(), teamId));

        String serverId = UUID.randomUUID().toString();
        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        serverStore.create(
                privateServer(serverId, userId, Set.of(tool.id()), Set.of(resource.id()), Set.of(prompt.id())),
                snapshots);

        JdbcIdentityStore identities = new JdbcIdentityStore(dataSource);
        assertThatThrownBy(() -> identities.removeTeamMember(teamId, userId))
                .isInstanceOf(IdentityConflictException.class)
                .hasMessageContaining("Team membership is required by private Virtual Server association")
                .hasMessageContaining("server=" + serverId);

        assertThat(membershipExists(teamId, userId)).isTrue();
    }

    @Test
    void teamMembershipRemovalAlsoRejectsFederatedTeamChildDependency() throws Exception {
        String userId = UUID.randomUUID().toString();
        String teamId = UUID.randomUUID().toString();
        insertUser(userId, "federated-owner");
        insertTeam(teamId, "team-federated");
        insertTeamMember(teamId, userId);

        String toolId = UUID.randomUUID().toString();
        insertFederatedTeamTool(toolId, "federated-team-tool", teamId);

        ServerAssociationSnapshot snapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.TOOL,
                toolId,
                ServerAssociationSnapshot.Provider.FEDERATED,
                0L,
                Visibility.TEAM,
                teamId,
                null);

        String serverId = UUID.randomUUID().toString();
        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        serverStore.create(privateServer(serverId, userId, Set.of(toolId), Set.of(), Set.of()), List.of(snapshot));

        JdbcIdentityStore identities = new JdbcIdentityStore(dataSource);
        assertThatThrownBy(() -> identities.removeTeamMember(teamId, userId))
                .isInstanceOf(IdentityConflictException.class)
                .hasMessageContaining("Team membership is required by private Virtual Server association")
                .hasMessageContaining("entity_type=tool")
                .hasMessageContaining("entity_id=" + toolId);

        assertThat(membershipExists(teamId, userId)).isTrue();
    }

    @Test
    void removedMembershipInvalidatesPreviouslyAuthorizedPrivateServerAssociation() throws Exception {
        String userId = UUID.randomUUID().toString();
        String teamId = UUID.randomUUID().toString();
        insertUser(userId, "removed-owner");
        insertTeam(teamId, "team-removed");
        insertTeamMember(teamId, userId);

        LocalToolRecord tool =
                localStore.createTool(teamTool(UUID.randomUUID().toString(), "removed-membership-tool", teamId));
        ServerAssociationSnapshot snapshot =
                localSnapshot(ServerAssociationSnapshot.EntityType.TOOL, tool.id(), tool.version(), teamId);

        JdbcIdentityStore identities = new JdbcIdentityStore(dataSource);
        assertThat(identities.removeTeamMember(teamId, userId)).isTrue();
        assertThat(membershipExists(teamId, userId)).isFalse();

        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        String serverId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        privateServer(serverId, userId, Set.of(tool.id()), Set.of(), Set.of()), List.of(snapshot)))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Private Server owner is no longer a member of associated child team");

        assertThat(serverStore.get(serverId)).isEmpty();
    }

    @Test
    void concurrentPrivateServerAssociationWinsBeforeTeamMembershipRemoval() throws Exception {
        String userId = UUID.randomUUID().toString();
        String teamId = UUID.randomUUID().toString();
        insertUser(userId, "race-owner");
        insertTeam(teamId, "team-race");
        insertTeamMember(teamId, userId);

        LocalToolRecord tool =
                localStore.createTool(teamTool(UUID.randomUUID().toString(), "membership-race-tool", teamId));
        List<ServerAssociationSnapshot> snapshots =
                List.of(localSnapshot(ServerAssociationSnapshot.EntityType.TOOL, tool.id(), tool.version(), teamId));

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch membershipRemovalLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release Server association write");
                }
            }
        });
        DataSource identityDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery")
                    && sql.contains("SELECT 1 FROM clever_team_member WHERE team_id=? AND user_id=? FOR UPDATE")) {
                membershipRemovalLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcIdentityStore identities = new JdbcIdentityStore(identityDataSource);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        String serverId = UUID.randomUUID().toString();
        try {
            Future<ServerRecord> create = executor.submit(() -> serverStore.create(
                    privateServer(serverId, userId, Set.of(tool.id()), Set.of(), Set.of()), snapshots));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Boolean> remove = executor.submit(() -> identities.removeTeamMember(teamId, userId));

            assertThat(membershipRemovalLockAttempted.await(5, TimeUnit.SECONDS))
                    .isTrue();
            assertThat(remove.isDone())
                    .as("membership removal must wait for the Server transaction holding the membership row lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            ServerRecord created = create.get(5, TimeUnit.SECONDS);
            assertThat(created.toolIds()).containsExactly(tool.id());

            assertThatThrownBy(() -> remove.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IdentityConflictException.class)
                    .hasRootCauseMessage("Team membership is required by private Virtual Server association: server="
                            + serverId + ", entity_type=tool, entity_id=" + tool.id());
            assertThat(membershipExists(teamId, userId)).isTrue();
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void staleA2AAndGrpcAuthorizationSnapshotsCannotPersistServerAssociations() throws Exception {
        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        JdbcGrpcServiceStore grpcStore =
                new JdbcGrpcServiceStore(dataSource, SecretCipher.fromBase64(Optional.empty()));

        A2AAgentRecord a2a =
                a2aStore.create(a2aAgent(UUID.randomUUID().toString(), "stale-a2a", Visibility.PUBLIC, null, null, 0L));
        GrpcServiceRecord grpc = grpcStore.create(
                grpcService(UUID.randomUUID().toString(), "stale-grpc", Visibility.PUBLIC, null, null, 0L));

        ServerAssociationSnapshot a2aSnapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.A2A,
                a2a.id(),
                ServerAssociationSnapshot.Provider.A2A,
                a2a.version(),
                a2a.visibility(),
                a2a.teamId(),
                a2a.ownerId());
        ServerAssociationSnapshot grpcSnapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.GRPC,
                grpc.id(),
                ServerAssociationSnapshot.Provider.GRPC,
                grpc.version(),
                grpc.visibility(),
                grpc.teamId(),
                grpc.ownerId());

        A2AAgentRecord a2aPrivate = new A2AAgentRecord(
                a2a.id(),
                a2a.name(),
                a2a.endpointUrl(),
                a2a.agentType(),
                a2a.protocolVersion(),
                a2a.description(),
                a2a.passthroughHeaders(),
                a2a.authType(),
                a2a.authConfig(),
                a2a.tags(),
                a2a.timeoutMs(),
                a2a.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-b",
                a2a.createdAt(),
                3L,
                a2a.version());
        GrpcServiceRecord grpcPrivate = new GrpcServiceRecord(
                grpc.id(),
                grpc.name(),
                grpc.target(),
                grpc.description(),
                grpc.reflectionEnabled(),
                grpc.tlsEnabled(),
                grpc.tlsCertPath(),
                grpc.tlsKeyPath(),
                grpc.grpcMetadata(),
                grpc.tags(),
                grpc.timeoutMs(),
                grpc.maxMessageBytes(),
                grpc.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-b",
                grpc.createdAt(),
                3L,
                grpc.version());

        assertThat(a2aStore.update(a2aPrivate, a2a.version()).version()).isGreaterThan(a2a.version());
        assertThat(grpcStore.update(grpcPrivate, grpc.version()).version()).isGreaterThan(grpc.version());

        JdbcServerStore serverStore = new JdbcServerStore(dataSource);

        String a2aServerId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        privateServer(a2aServerId, "owner-a", Set.of(), Set.of(), Set.of(), Set.of(a2a.id()), Set.of()),
                        List.of(a2aSnapshot)))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("A2A agent authorization snapshot changed before Server persistence");
        assertThat(serverStore.get(a2aServerId)).isEmpty();

        String grpcServerId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        privateServer(
                                grpcServerId, "owner-a", Set.of(), Set.of(), Set.of(), Set.of(), Set.of(grpc.id())),
                        List.of(grpcSnapshot)))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("gRPC service authorization snapshot changed before Server persistence");
        assertThat(serverStore.get(grpcServerId)).isEmpty();
    }

    @Test
    void privateServerTeamA2AAndGrpcAssociationsRequireOwnerMembership() throws Exception {
        String userId = UUID.randomUUID().toString();
        String teamId = UUID.randomUUID().toString();
        insertUser(userId, "a2a-grpc-owner");
        insertTeam(teamId, "team-a2a-grpc");

        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        JdbcGrpcServiceStore grpcStore =
                new JdbcGrpcServiceStore(dataSource, SecretCipher.fromBase64(Optional.empty()));

        A2AAgentRecord a2a =
                a2aStore.create(a2aAgent(UUID.randomUUID().toString(), "team-a2a", Visibility.TEAM, teamId, null, 0L));
        GrpcServiceRecord grpc = grpcStore.create(
                grpcService(UUID.randomUUID().toString(), "team-grpc", Visibility.TEAM, teamId, null, 0L));

        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        String a2aServerId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        privateServer(a2aServerId, userId, Set.of(), Set.of(), Set.of(), Set.of(a2a.id()), Set.of()),
                        List.of(new ServerAssociationSnapshot(
                                ServerAssociationSnapshot.EntityType.A2A,
                                a2a.id(),
                                ServerAssociationSnapshot.Provider.A2A,
                                a2a.version(),
                                a2a.visibility(),
                                a2a.teamId(),
                                a2a.ownerId()))))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Private Server owner is no longer a member of associated child team");
        assertThat(serverStore.get(a2aServerId)).isEmpty();

        String grpcServerId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> serverStore.create(
                        privateServer(grpcServerId, userId, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(grpc.id())),
                        List.of(new ServerAssociationSnapshot(
                                ServerAssociationSnapshot.EntityType.GRPC,
                                grpc.id(),
                                ServerAssociationSnapshot.Provider.GRPC,
                                grpc.version(),
                                grpc.visibility(),
                                grpc.teamId(),
                                grpc.ownerId()))))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Private Server owner is no longer a member of associated child team");
        assertThat(serverStore.get(grpcServerId)).isEmpty();
    }

    @Test
    void teamMembershipRemovalRejectsA2AAndGrpcPrivateServerDependencies() throws Exception {
        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        JdbcGrpcServiceStore grpcStore =
                new JdbcGrpcServiceStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        JdbcIdentityStore identities = new JdbcIdentityStore(dataSource);

        String a2aUser = UUID.randomUUID().toString();
        String a2aTeam = UUID.randomUUID().toString();
        insertUser(a2aUser, "a2a-member-owner");
        insertTeam(a2aTeam, "team-a2a-dependency");
        insertTeamMember(a2aTeam, a2aUser);
        A2AAgentRecord a2a = a2aStore.create(
                a2aAgent(UUID.randomUUID().toString(), "member-a2a", Visibility.TEAM, a2aTeam, null, 0L));
        String a2aServerId = UUID.randomUUID().toString();
        serverStore.create(
                privateServer(a2aServerId, a2aUser, Set.of(), Set.of(), Set.of(), Set.of(a2a.id()), Set.of()),
                List.of(new ServerAssociationSnapshot(
                        ServerAssociationSnapshot.EntityType.A2A,
                        a2a.id(),
                        ServerAssociationSnapshot.Provider.A2A,
                        a2a.version(),
                        a2a.visibility(),
                        a2a.teamId(),
                        a2a.ownerId())));

        assertThatThrownBy(() -> identities.removeTeamMember(a2aTeam, a2aUser))
                .isInstanceOf(IdentityConflictException.class)
                .hasMessageContaining("server=" + a2aServerId)
                .hasMessageContaining("entity_type=a2a")
                .hasMessageContaining("entity_id=" + a2a.id());
        assertThat(membershipExists(a2aTeam, a2aUser)).isTrue();

        String grpcUser = UUID.randomUUID().toString();
        String grpcTeam = UUID.randomUUID().toString();
        insertUser(grpcUser, "grpc-member-owner");
        insertTeam(grpcTeam, "team-grpc-dependency");
        insertTeamMember(grpcTeam, grpcUser);
        GrpcServiceRecord grpc = grpcStore.create(
                grpcService(UUID.randomUUID().toString(), "member-grpc", Visibility.TEAM, grpcTeam, null, 0L));
        String grpcServerId = UUID.randomUUID().toString();
        serverStore.create(
                privateServer(grpcServerId, grpcUser, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(grpc.id())),
                List.of(new ServerAssociationSnapshot(
                        ServerAssociationSnapshot.EntityType.GRPC,
                        grpc.id(),
                        ServerAssociationSnapshot.Provider.GRPC,
                        grpc.version(),
                        grpc.visibility(),
                        grpc.teamId(),
                        grpc.ownerId())));

        assertThatThrownBy(() -> identities.removeTeamMember(grpcTeam, grpcUser))
                .isInstanceOf(IdentityConflictException.class)
                .hasMessageContaining("server=" + grpcServerId)
                .hasMessageContaining("entity_type=grpc")
                .hasMessageContaining("entity_id=" + grpc.id());
        assertThat(membershipExists(grpcTeam, grpcUser)).isTrue();
    }

    @Test
    void referencedLocalResourcesAndPromptsAreProtectedAtStoreBoundary() throws Exception {
        LocalResourceRecord resource =
                localStore.createResource(resource(UUID.randomUUID().toString(), "resource"));
        LocalPromptRecord prompt =
                localStore.createPrompt(prompt(UUID.randomUUID().toString(), "prompt"));
        JdbcServerStore serverStore = new JdbcServerStore(dataSource);
        serverStore.create(server(UUID.randomUUID().toString(), Set.of(), Set.of(resource.id()), Set.of(prompt.id())));

        assertThatThrownBy(() -> localStore.deleteResourceIfVersion(resource.id(), resource.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Resource is associated with a Virtual Server");
        assertThatThrownBy(() -> localStore.deletePromptIfVersion(prompt.id(), prompt.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Prompt is associated with a Virtual Server");

        assertThat(localStore.getResource(resource.id())).isPresent();
        assertThat(localStore.getPrompt(prompt.id())).isPresent();
    }

    private void assertConcurrentA2ADeleteBlockedByServerAssociation() throws Exception {
        JdbcA2AAgentStore a2aStore = new JdbcA2AAgentStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        A2AAgentRecord a2a = a2aStore.create(
                a2aAgent(UUID.randomUUID().toString(), "delete-race-a2a", Visibility.PUBLIC, null, null, 0L));

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch deleteLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release A2A Server association write");
                }
            }
        });
        DataSource deleteDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery") && sql.contains("FROM clever_a2a_agent WHERE id=? FOR UPDATE")) {
                deleteLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcA2AAgentStore deletingStore =
                new JdbcA2AAgentStore(deleteDataSource, SecretCipher.fromBase64(Optional.empty()));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        String serverId = UUID.randomUUID().toString();
        try {
            Future<ServerRecord> create = executor.submit(() ->
                    serverStore.create(server(serverId, Set.of(), Set.of(), Set.of(), Set.of(a2a.id()), Set.of())));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Boolean> delete = executor.submit(() -> deletingStore.deleteIfVersion(a2a.id(), a2a.version()));

            assertThat(deleteLockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(delete.isDone())
                    .as("A2A DELETE must wait for the Server transaction holding the agent row lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            assertThat(create.get(5, TimeUnit.SECONDS).a2aAgentIds()).containsExactly(a2a.id());
            assertThatThrownBy(() -> delete.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("A2A agent is associated with Virtual Server: " + serverId);
            assertThat(a2aStore.get(a2a.id())).isPresent();
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    private void assertConcurrentGrpcDeleteBlockedByServerAssociation() throws Exception {
        JdbcGrpcServiceStore grpcStore =
                new JdbcGrpcServiceStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
        GrpcServiceRecord grpc = grpcStore.create(
                grpcService(UUID.randomUUID().toString(), "delete-race-grpc", Visibility.PUBLIC, null, null, 0L));

        CountDownLatch associationWriteReached = new CountDownLatch(1);
        CountDownLatch allowAssociationWrite = new CountDownLatch(1);
        CountDownLatch deleteLockAttempted = new CountDownLatch(1);

        DataSource serverDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeBatch") && sql.contains("INSERT INTO clever_server_entity")) {
                associationWriteReached.countDown();
                if (!allowAssociationWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release gRPC Server association write");
                }
            }
        });
        DataSource deleteDataSource = intercept(dataSource, (sql, method) -> {
            if (method.equals("executeQuery") && sql.contains("FROM clever_grpc_service WHERE id=? FOR UPDATE")) {
                deleteLockAttempted.countDown();
            }
        });

        JdbcServerStore serverStore = new JdbcServerStore(serverDataSource);
        JdbcGrpcServiceStore deletingStore =
                new JdbcGrpcServiceStore(deleteDataSource, SecretCipher.fromBase64(Optional.empty()));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        String serverId = UUID.randomUUID().toString();
        try {
            Future<ServerRecord> create = executor.submit(() ->
                    serverStore.create(server(serverId, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(grpc.id()))));

            assertThat(associationWriteReached.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Boolean> delete = executor.submit(() -> deletingStore.deleteIfVersion(grpc.id(), grpc.version()));

            assertThat(deleteLockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(delete.isDone())
                    .as("gRPC DELETE must wait for the Server transaction holding the service row lock")
                    .isFalse();

            allowAssociationWrite.countDown();

            assertThat(create.get(5, TimeUnit.SECONDS).grpcServiceIds()).containsExactly(grpc.id());
            assertThatThrownBy(() -> delete.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("gRPC service is associated with Virtual Server: " + serverId);
            assertThat(grpcStore.get(grpc.id())).isPresent();
        } finally {
            allowAssociationWrite.countDown();
            executor.shutdownNow();
        }
    }

    private void insertUser(String id, String username) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_user
                     (id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version)
                     VALUES (?,?,?,?,?,?,?,?,?,?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, username);
            ps.setString(3, username + "@example.com");
            ps.setString(4, username);
            ps.setString(5, null);
            ps.setBoolean(6, true);
            ps.setBoolean(7, false);
            ps.setLong(8, 1L);
            ps.setLong(9, 1L);
            ps.setLong(10, 0L);
            ps.executeUpdate();
        }
    }

    private void insertTeam(String id, String name) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_team(id,name,description,created_at,updated_at,version)
                     VALUES (?,?,?,?,?,?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, name);
            ps.setString(3, null);
            ps.setLong(4, 1L);
            ps.setLong(5, 1L);
            ps.setLong(6, 0L);
            ps.executeUpdate();
        }
    }

    private void insertFederatedTeamTool(String toolId, String name, String teamId) throws Exception {
        String gatewayId = UUID.randomUUID().toString();
        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement gateway = c.prepareStatement(
                    """
                    INSERT INTO clever_gateway
                    (id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,
                     add_headers_enc,remove_headers_json,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                gateway.setString(1, gatewayId);
                gateway.setString(2, "gateway-" + gatewayId.substring(0, 8));
                gateway.setString(3, "https://example.com/mcp");
                gateway.setString(4, "streamable_http");
                gateway.setString(5, "open");
                gateway.setString(6, null);
                gateway.setBoolean(7, true);
                gateway.setString(8, "public");
                gateway.setString(9, null);
                gateway.setString(10, null);
                gateway.setString(11, null);
                gateway.setString(12, "[]");
                gateway.setLong(13, 1L);
                gateway.setLong(14, 1L);
                gateway.setLong(15, 0L);
                gateway.executeUpdate();
            }
            try (PreparedStatement tool = c.prepareStatement(
                    """
                    INSERT INTO clever_tool
                    (id,gateway_id,name,name_hash,description,input_schema,output_schema,annotations,meta,
                     descriptor_json,enabled,visibility,team_id,owner_id,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                tool.setString(1, toolId);
                tool.setString(2, gatewayId);
                tool.setString(3, name);
                tool.setString(4, icu.funkye.clever.persistence.StableKeyHash.sha256(name));
                tool.setString(5, null);
                tool.setString(6, "{}");
                tool.setString(7, null);
                tool.setString(8, null);
                tool.setString(9, null);
                tool.setString(10, null);
                tool.setBoolean(11, true);
                tool.setString(12, "team");
                tool.setString(13, teamId);
                tool.setString(14, null);
                tool.setLong(15, 1L);
                tool.setLong(16, 1L);
                tool.setLong(17, 0L);
                tool.executeUpdate();
            }
        }
    }

    private void insertTeamMember(String teamId, String userId) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES (?,?,?)")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            ps.setLong(3, 1L);
            ps.executeUpdate();
        }
    }

    private boolean membershipExists(String teamId, String userId) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT 1 FROM clever_team_member WHERE team_id=? AND user_id=?")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static ServerAssociationSnapshot localSnapshot(
            ServerAssociationSnapshot.EntityType type, String id, long version, String teamId) {
        return new ServerAssociationSnapshot(
                type, id, ServerAssociationSnapshot.Provider.LOCAL, version, Visibility.TEAM, teamId, null);
    }

    private static LocalToolRecord teamTool(String id, String name, String teamId) {
        return new LocalToolRecord(
                id,
                name,
                null,
                "https://example.com/" + name,
                "GET",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "open",
                null,
                null,
                null,
                true,
                Visibility.TEAM,
                teamId,
                null,
                1L,
                1L,
                0L);
    }

    private static LocalResourceRecord teamResource(String id, String name, String teamId) {
        return new LocalResourceRecord(
                id,
                "https://example.com/" + name,
                name,
                null,
                "text/plain",
                name,
                null,
                true,
                Visibility.TEAM,
                teamId,
                null,
                1L,
                1L,
                0L);
    }

    private static LocalPromptRecord teamPrompt(String id, String name, String teamId) {
        return new LocalPromptRecord(
                id, name, null, null, "Prompt " + name, null, null, true, Visibility.TEAM, teamId, null, 1L, 1L, 0L);
    }

    private static ServerRecord privateServer(
            String id, String ownerId, Set<String> tools, Set<String> resources, Set<String> prompts) {
        return privateServer(id, ownerId, tools, resources, prompts, Set.of(), Set.of());
    }

    private static ServerRecord privateServer(
            String id,
            String ownerId,
            Set<String> tools,
            Set<String> resources,
            Set<String> prompts,
            Set<String> a2aAgents,
            Set<String> grpcServices) {
        return new ServerRecord(
                id,
                "server-" + id.substring(0, 8),
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                ownerId,
                tools,
                resources,
                prompts,
                a2aAgents,
                grpcServices,
                1L,
                1L,
                0L);
    }

    private static A2AAgentRecord a2aAgent(
            String id, String name, Visibility visibility, String teamId, String ownerId, long version) {
        return new A2AAgentRecord(
                id,
                name,
                "https://example.com/a2a/" + name,
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "open",
                null,
                List.of(),
                null,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                1L,
                version);
    }

    private static GrpcServiceRecord grpcService(
            String id, String name, Visibility visibility, String teamId, String ownerId, long version) {
        return new GrpcServiceRecord(
                id,
                name,
                "dns:///" + name + ".example.com:443",
                null,
                true,
                false,
                null,
                null,
                null,
                List.of(),
                1000L,
                1024L,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                1L,
                version);
    }

    private static LocalToolRecord tool(String id, String name) {
        return new LocalToolRecord(
                id,
                name,
                null,
                "https://example.com/" + name,
                "GET",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "open",
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
    }

    private static LocalResourceRecord resource(String id, String name) {
        return new LocalResourceRecord(
                id,
                "https://example.com/" + name,
                name,
                null,
                "text/plain",
                name,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
    }

    private static LocalPromptRecord prompt(String id, String name) {
        return new LocalPromptRecord(
                id, name, null, null, "Prompt " + name, null, null, true, Visibility.PUBLIC, null, null, 1L, 1L, 0L);
    }

    private static ServerRecord server(String id, Set<String> tools, Set<String> resources, Set<String> prompts) {
        return server(id, tools, resources, prompts, Set.of(), Set.of());
    }

    private static ServerRecord server(
            String id,
            Set<String> tools,
            Set<String> resources,
            Set<String> prompts,
            Set<String> a2aAgents,
            Set<String> grpcServices) {
        return new ServerRecord(
                id,
                "server-" + id.substring(0, 8),
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                tools,
                resources,
                prompts,
                a2aAgents,
                grpcServices,
                1L,
                1L,
                0L);
    }

    private static DataSource intercept(DataSource delegate, SqlInterceptor interceptor) {
        return new InterceptingDataSource(delegate, interceptor);
    }

    private static Connection wrapConnection(Connection delegate, SqlInterceptor interceptor) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    Object value = invoke(method, delegate, args);
                    if ("prepareStatement".equals(method.getName())
                            && args != null
                            && args.length > 0
                            && args[0] instanceof String sql
                            && value instanceof PreparedStatement statement) {
                        return wrapStatement(statement, sql, interceptor);
                    }
                    return value;
                });
    }

    private static PreparedStatement wrapStatement(PreparedStatement delegate, String sql, SqlInterceptor interceptor) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeBatch".equals(method.getName()) || "executeQuery".equals(method.getName())) {
                        interceptor.before(sql, method.getName());
                    }
                    return invoke(method, delegate, args);
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @FunctionalInterface
    private interface SqlInterceptor {
        void before(String sql, String method) throws Exception;
    }

    private static final class InterceptingDataSource implements DataSource {
        private final DataSource delegate;
        private final SqlInterceptor interceptor;

        private InterceptingDataSource(DataSource delegate, SqlInterceptor interceptor) {
            this.delegate = delegate;
            this.interceptor = interceptor;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrapConnection(delegate.getConnection(), interceptor);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrapConnection(delegate.getConnection(username, password), interceptor);
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger("global");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }
}
