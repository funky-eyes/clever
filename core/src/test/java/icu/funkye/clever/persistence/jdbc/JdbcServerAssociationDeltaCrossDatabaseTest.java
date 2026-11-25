package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.ManagementSessionFence;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerAssociationSnapshot;
import icu.funkye.clever.servers.ServerManagementApi;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real database coverage: the production migrator uses ServiceLoader for every installed module. */
class JdbcServerAssociationDeltaCrossDatabaseTest {
    @Test
    void postgresConcurrentFences() throws Exception {
        exercise("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlConcurrentFences() throws Exception {
        exercise("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void exercise(String engine, StandardDatabaseDialect dialect) throws Exception {
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), prefix + "URL is required");
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(System.getenv(prefix + "USER"));
        cfg.setPassword(System.getenv(prefix + "PASSWORD"));
        cfg.setMaximumPoolSize(8);
        cfg.setMinimumIdle(0);
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        CleverConfig config =
                configFor(url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"), dialect.id());
        try (HikariDataSource ds = new HikariDataSource(cfg);
                JdbcStorageBackend backend = new JdbcStorageBackend(config, cipher)) {
            // JdbcStorageBackend uses production ServiceLoader discovery for migrations and store modules.
            Fixture f = new Fixture(ds, backend.stores(), cipher, engine, config);
            safeDeleteRejectsRecreatedId(f);
            routerUsesProductionAuthority(f);
            concurrentAddPreservesOtherAssociation(f);
            catalogAssociationAddRemove(f);
            grpcAddRemoveAndTargetMutationFence(f);
            revokedSessionWhileWaitingRejectsMutation(f);
            changedTargetWhileWaitingRejectsMutation(f);
            demotedAdminWhileWaitingRejectsMutation(f);
            sessionExpiresWhileWaitingForTargetRejectsMutation(f);
            duplicateProviderIsRejected(f);
        }
    }

    private static void catalogAssociationAddRemove(Fixture f) throws Exception {
        String id = f.id();
        f.catalog.createTool(new LocalToolRecord(
                id,
                "tool-" + id,
                null,
                "https://example.test/" + id,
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
                1,
                1,
                0));
        f.catalog.createResource(new LocalResourceRecord(
                id,
                "https://example.test/" + id,
                "resource-" + id,
                null,
                "text/plain",
                "content",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0));
        f.catalog.createPrompt(new LocalPromptRecord(
                id, "local-" + id, null, null, "hello", null, null, true, Visibility.PUBLIC, null, null, 1, 1, 0));
        var session = f.session();
        for (var type : List.of(
                ServerAssociationSnapshot.EntityType.TOOL,
                ServerAssociationSnapshot.EntityType.RESOURCE,
                ServerAssociationSnapshot.EntityType.PROMPT)) {
            var server = f.serverWithHiddenAgent();
            var snapshot = new ServerAssociationSnapshot(
                    type, id, ServerAssociationSnapshot.Provider.LOCAL, 0, Visibility.PUBLIC, null, null);
            assertThat(f.servers.changeAssociation(server, snapshot, true, session))
                    .isEqualTo(server.version() + 1);
            var added = f.servers.get(server.id()).orElseThrow();
            assertThat(
                            switch (type) {
                                case TOOL -> added.toolIds();
                                case RESOURCE -> added.resourceIds();
                                case PROMPT -> added.promptIds();
                                default -> throw new AssertionError();
                            })
                    .containsExactly(id);
            assertThat(added.a2aAgentIds()).containsAll(server.a2aAgentIds());
            assertThat(f.servers.changeAssociation(added, snapshot, false, session))
                    .isEqualTo(added.version() + 1);
        }
    }

    private static void safeDeleteRejectsRecreatedId(Fixture f) throws Exception {
        ServerRecord old = f.serverWithHiddenAgent();
        assertThat(old.incarnation()).isNotNull();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_server SET owner_id='Owner' WHERE id=?")) {
            ps.setString(1, old.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        ServerRecord authorized = f.servers.get(old.id()).orElseThrow();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_server SET owner_id='owner' WHERE id=?")) {
            ps.setString(1, old.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThat(f.servers.deleteIfVersionAndIncarnation(authorized, authorized.incarnation()))
                .isFalse();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM clever_server_incarnation WHERE server_id=?")) {
            ps.setString(1, old.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThat(f.servers.repairMissingIncarnation(authorized).orElseThrow().incarnation())
                .isNull();
        assertThat(f.servers.delete(old.id())).isTrue();
        ServerRecord fresh = f.servers.create(old);
        assertThat(fresh.version()).isEqualTo(old.version());
        assertThat(fresh.incarnation()).isNotEqualTo(old.incarnation());
        assertThat(f.servers.deleteIfVersionAndIncarnation(old, old.incarnation()))
                .isFalse();
        assertThat(f.servers.get(old.id())).isPresent();
        assertThat(f.servers.deleteIfVersionAndIncarnation(fresh, fresh.incarnation()))
                .isTrue();
    }

    /** Clone the public record only in test code so each real database uses the production factory. */
    private static CleverConfig configFor(String url, String user, String password, String dialect) throws Exception {
        CleverConfig defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> dialect;
                case "databaseUser" -> user;
                case "databasePassword" -> password;
                case "databaseMaxPoolSize" -> 8;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    private static void routerUsesProductionAuthority(Fixture f) throws Exception {
        String userId = f.id();
        UserRecord admin = f.identity.createUser("route-admin-" + userId, null, null, "unused", true, List.of());
        long now = Instant.now().getEpochSecond();
        String token = f.sessions
                .issue(f.jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        ServerRecord server = f.serverWithHiddenAgent();
        A2AAgentRecord agent = f.agent("route", Visibility.PUBLIC, null);
        String path = "/servers/" + server.id() + "/associations";
        Router router = new Router();
        ServerRegistryService registry = new ServerRegistryService(f.servers, f.registry, f.catalog, f.agents, f.grpc);
        new ServerManagementApi(f.servers, registry, f.auth, f.identity).register(router);
        var match = router.lookup("POST", path);
        String body = "{\"type\":\"a2a\",\"operation\":\"add\",\"id\":\"" + agent.id() + "\",\"version\":"
                + server.version() + "}";
        var request = new GatewayRequest(
                        "POST",
                        path,
                        null,
                        Map.of(
                                "content-type",
                                List.of("application/json"),
                                "authorization",
                                List.of("Bearer " + token)),
                        body.getBytes(StandardCharsets.UTF_8),
                        null)
                .withPathParams(match.pathParams());
        assertThat(match.handler().handle(request).status()).isEqualTo(200);
        assertThat(f.servers.get(server.id()).orElseThrow().a2aAgentIds()).contains(agent.id());
    }

    private static void concurrentAddPreservesOtherAssociation(Fixture f) throws Exception {
        ServerRecord server = f.serverWithHiddenAgent();
        A2AAgentRecord first = f.agent("first", Visibility.PUBLIC, null);
        A2AAgentRecord second = f.agent("second", Visibility.PUBLIC, null);
        long events = f.events(server.id());
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> {
                gate.await();
                return f.attempt(server, first);
            });
            var b = executor.submit(() -> {
                gate.await();
                return f.attempt(server, second);
            });
            gate.countDown();
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("success", "conflict");
        }
        ServerRecord result = f.servers.get(server.id()).orElseThrow();
        assertThat(result.version()).isEqualTo(server.version() + 1);
        assertThat(result.a2aAgentIds()).containsAll(server.a2aAgentIds()).hasSize(2);
        assertThat(result.a2aAgentIds().contains(first.id())
                        ^ result.a2aAgentIds().contains(second.id()))
                .isTrue();
        assertThat(f.events(server.id())).isGreaterThan(events);
        A2AAgentRecord winner = result.a2aAgentIds().contains(first.id()) ? first : second;
        long afterAddEvents = f.events(server.id());
        assertThat(f.servers.changeAssociation(result, snapshot(winner), false, f.session()))
                .isEqualTo(result.version() + 1);
        ServerRecord removed = f.servers.get(server.id()).orElseThrow();
        assertThat(removed.a2aAgentIds()).containsExactlyInAnyOrderElementsOf(server.a2aAgentIds());
        assertThat(f.events(server.id())).isGreaterThan(afterAddEvents);
    }

    private static void grpcAddRemoveAndTargetMutationFence(Fixture f) throws Exception {
        ServerRecord server = f.serverWithHiddenAgent();
        String id = f.id();
        GrpcServiceRecord service = f.grpc.create(new GrpcServiceRecord(
                id,
                "grpc-" + id,
                "localhost:50051",
                null,
                true,
                false,
                null,
                null,
                null,
                List.of(),
                30_000L,
                4L * 1024 * 1024,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0));
        ServerAssociationSnapshot target = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.GRPC,
                id,
                ServerAssociationSnapshot.Provider.GRPC,
                service.version(),
                service.visibility(),
                service.teamId(),
                service.ownerId());
        long addedVersion = f.servers.changeAssociation(server, target, true, f.session());
        ServerRecord added = f.servers.get(server.id()).orElseThrow();
        assertThat(added.version()).isEqualTo(addedVersion);
        assertThat(added.grpcServiceIds()).containsExactly(id);
        assertThat(added.a2aAgentIds()).containsExactlyInAnyOrderElementsOf(server.a2aAgentIds());
        long removedVersion = f.servers.changeAssociation(added, target, false, f.session());
        ServerRecord before = f.servers.get(server.id()).orElseThrow();
        assertThat(before.version()).isEqualTo(removedVersion);
        assertThat(before.grpcServiceIds()).isEmpty();
        JdbcServerStore guarded = f.servers;
        ManagementSessionFence session = f.session();
        long events = f.events(server.id());
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps =
                    blocker.prepareStatement("UPDATE clever_grpc_service SET enabled=?,version=version+1 WHERE id=?")) {
                ps.setBoolean(1, false);
                ps.setString(2, id);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            Future<Long> call = executor.submit(() -> guarded.changeAssociation(before, target, true, session));
            f.awaitDatabaseLock(call);
            blocker.commit();
            assertThatThrownBy(() -> call.get(15, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        f.assertUnchanged(before, id, events);
    }

    private static void revokedSessionWhileWaitingRejectsMutation(Fixture f) throws Exception {
        ServerRecord server = f.serverWithHiddenAgent();
        A2AAgentRecord target = f.agent("revoked", Visibility.PUBLIC, null);
        ManagementSessionFence session = f.session();
        JdbcServerStore guarded = f.servers;
        long events = f.events(server.id());
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps =
                    blocker.prepareStatement("UPDATE clever_session_token SET revoked_at=? WHERE jti=?")) {
                ps.setLong(1, Instant.now().getEpochSecond());
                ps.setString(2, session.sessionId());
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            Future<Long> call =
                    executor.submit(() -> guarded.changeAssociation(server, snapshot(target), true, session));
            f.awaitDatabaseLock(call);
            blocker.commit();
            assertThatThrownBy(() -> call.get(15, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        f.assertUnchanged(server, target.id(), events);
    }

    private static void changedTargetWhileWaitingRejectsMutation(Fixture f) throws Exception {
        ServerRecord server = f.serverWithHiddenAgent();
        A2AAgentRecord target = f.agent("changed", Visibility.PUBLIC, null);
        ManagementSessionFence session = f.session();
        JdbcServerStore guarded = f.servers;
        long events = f.events(server.id());
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps =
                    blocker.prepareStatement("UPDATE clever_a2a_agent SET enabled=?,version=version+1 WHERE id=?")) {
                ps.setBoolean(1, false);
                ps.setString(2, target.id());
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            Future<Long> call =
                    executor.submit(() -> guarded.changeAssociation(server, snapshot(target), true, session));
            f.awaitDatabaseLock(call);
            blocker.commit();
            assertThatThrownBy(() -> call.get(15, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        f.assertUnchanged(server, target.id(), events);
    }

    private static void demotedAdminWhileWaitingRejectsMutation(Fixture f) throws Exception {
        ServerRecord server = f.serverWithHiddenAgent();
        A2AAgentRecord target = f.agent("demoted", Visibility.PUBLIC, null);
        ManagementSessionFence session = f.session();
        JdbcServerStore guarded = f.servers;
        long events = f.events(server.id());
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement("UPDATE clever_user SET is_admin=? WHERE id=?")) {
                ps.setBoolean(1, false);
                ps.setString(2, session.userId());
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            Future<Long> call =
                    executor.submit(() -> guarded.changeAssociation(server, snapshot(target), true, session));
            f.awaitDatabaseLock(call);
            blocker.commit();
            assertThatThrownBy(() -> call.get(15, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        f.assertUnchanged(server, target.id(), events);
    }

    private static void sessionExpiresWhileWaitingForTargetRejectsMutation(Fixture f) throws Exception {
        ServerRecord server = f.serverWithHiddenAgent();
        A2AAgentRecord target = f.agent("expired", Visibility.PUBLIC, null);
        ManagementSessionFence session = f.session(4);
        JdbcServerStore guarded = f.servers;
        long events = f.events(server.id());
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps =
                    blocker.prepareStatement("SELECT id FROM clever_a2a_agent WHERE id=? FOR UPDATE")) {
                ps.setString(1, target.id());
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                }
            }
            Future<Long> call =
                    executor.submit(() -> guarded.changeAssociation(server, snapshot(target), true, session));
            f.awaitDatabaseLock(call);
            while (Instant.now().getEpochSecond() < session.expiresAt()) Thread.sleep(25);
            blocker.commit();
            assertThatThrownBy(() -> call.get(15, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        f.assertUnchanged(server, target.id(), events);
    }

    private static void duplicateProviderIsRejected(Fixture f) throws Exception {
        ServerRecord server = f.serverWithHiddenAgent();
        String id = f.id(), gatewayId = f.id();
        LocalPromptRecord local = f.catalog.createPrompt(new LocalPromptRecord(
                id, "local-" + id, null, null, "hello", null, null, true, Visibility.PUBLIC, null, null, 1, 1, 0));
        RegistryStore registry = f.registry;
        registry.createGateway(new GatewayRecord(
                gatewayId,
                "gateway-" + gatewayId,
                "https://example.test/mcp",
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
                0));
        PromptRecord federated = new PromptRecord(
                id,
                gatewayId,
                "upstream-" + id,
                null,
                JsonMapper.builderWithJackson2Defaults().build().createArrayNode(),
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        var target = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.PROMPT,
                id,
                ServerAssociationSnapshot.Provider.LOCAL,
                local.version(),
                Visibility.PUBLIC,
                null,
                null);
        ManagementSessionFence session = f.session();
        long events = f.events(server.id());
        registry.replaceSnapshot(gatewayId, List.of(), List.of(), List.of(federated));
        assertThatThrownBy(() -> f.servers.changeAssociation(server, target, true, session))
                .isInstanceOf(OptimisticLockException.class);
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM clever_prompt WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
        f.assertUnchanged(server, id, events);
    }

    private static ServerAssociationSnapshot snapshot(A2AAgentRecord p) {
        return new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.A2A,
                p.id(),
                ServerAssociationSnapshot.Provider.A2A,
                p.version(),
                p.visibility(),
                p.teamId(),
                p.ownerId());
    }

    private static final class Fixture {
        final HikariDataSource ds;
        final SecretCipher cipher;
        final JdbcServerStore servers;
        final A2AAgentStore agents;
        final GrpcServiceStore grpc;
        final LocalCatalogStore catalog;
        final RegistryStore registry;
        final IdentityStore identity;
        final SessionTokenService sessions;
        final SessionTokenStore sessionStore;
        final LocalJwtService jwt;
        final AuthService auth;
        final String engine;

        Fixture(HikariDataSource ds, StoreRegistry stores, SecretCipher cipher, String engine, CleverConfig config)
                throws Exception {
            this.ds = ds;
            this.cipher = cipher;
            this.engine = engine;
            servers = (JdbcServerStore) stores.require(ServerStore.class);
            agents = stores.require(A2AAgentStore.class);
            grpc = stores.require(GrpcServiceStore.class);
            catalog = stores.require(LocalCatalogStore.class);
            registry = stores.require(RegistryStore.class);
            identity = stores.require(IdentityStore.class);
            identity.ensureBuiltInRoles();
            sessionStore = stores.require(SessionTokenStore.class);
            sessions = new SessionTokenService(sessionStore);
            jwt = new LocalJwtService(Optional.of("real-database-test-signing-secret-123456789"));
            auth = new AuthService(config, jwt, stores.require(ApiTokenStore.class), identity, sessions);
            assertThat(auth.supportsAssociationSessionFence(servers)).isTrue();
            assertThat(new ServerRegistryService(servers, registry, catalog, agents, grpc)
                            .sharesAssociationAuthority(servers, ServerAssociationSnapshot.EntityType.A2A))
                    .isTrue();
            assertThat(new ServerRegistryService(servers, registry, catalog, agents, grpc)
                            .sharesAssociationAuthority(servers, ServerAssociationSnapshot.EntityType.GRPC))
                    .isTrue();
        }

        void awaitDatabaseLock(Future<?> call) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String sql = engine.equals("POSTGRES")
                    ? "SELECT COUNT(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%FOR UPDATE%'"
                    : "SELECT COUNT(*) FROM performance_schema.data_lock_waits";
            while (System.nanoTime() < deadline) {
                if (call.isDone())
                    throw new AssertionError("association finished before a database lock wait was observed");
                try (Connection c = ds.getConnection();
                        Statement st = c.createStatement();
                        ResultSet rs = st.executeQuery(sql)) {
                    rs.next();
                    if (rs.getLong(1) > 0) return;
                }
                Thread.sleep(25);
            }
            throw new AssertionError("database lock wait was not observed");
        }

        String id() {
            return UUID.randomUUID().toString();
        }

        A2AAgentRecord agent(String prefix, Visibility visibility, String owner) throws Exception {
            String id = id();
            return agents.create(new A2AAgentRecord(
                    id,
                    prefix + "-" + id,
                    "https://example.test/agent",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    null,
                    true,
                    visibility,
                    null,
                    owner,
                    1,
                    1,
                    0));
        }

        ServerRecord serverWithHiddenAgent() throws Exception {
            A2AAgentRecord hidden = agent("hidden", Visibility.PRIVATE, "unrelated-owner");
            String id = id();
            return servers.create(new ServerRecord(
                    id,
                    "server-" + id,
                    null,
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(hidden.id()),
                    Set.of(),
                    1,
                    1,
                    0));
        }

        ManagementSessionFence session() throws Exception {
            return session(3600);
        }

        ManagementSessionFence session(long ttlSeconds) throws Exception {
            String user = id(), session = id();
            try (Connection c = ds.getConnection();
                    PreparedStatement ps = c.prepareStatement(
                            "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,NULL,NULL,NULL,?,?,1,1,0)")) {
                ps.setString(1, user);
                ps.setString(2, "admin-" + user);
                ps.setBoolean(3, true);
                ps.setBoolean(4, true);
                ps.executeUpdate();
            }
            long now = Instant.now().getEpochSecond();
            assertThat(sessionStore.createForUserVersion(
                            new SessionTokenRecord(session, user, now, now + ttlSeconds, 0), 0))
                    .isTrue();
            return new ManagementSessionFence(user, session, now, now + ttlSeconds);
        }

        String attempt(ServerRecord server, A2AAgentRecord prompt) throws Exception {
            try {
                servers.changeAssociation(server, snapshot(prompt), true, session());
                return "success";
            } catch (OptimisticLockException e) {
                return "conflict";
            }
        }

        long events(String serverId) throws Exception {
            try (Connection c = ds.getConnection();
                    PreparedStatement ps = c.prepareStatement(
                            "SELECT COUNT(*) FROM clever_notification_outbox WHERE server_ids_json LIKE ?")) {
                ps.setString(1, "%" + serverId + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        }

        void assertUnchanged(ServerRecord before, String target, long events) throws Exception {
            ServerRecord after = servers.get(before.id()).orElseThrow();
            assertThat(after.version()).isEqualTo(before.version());
            assertThat(after.a2aAgentIds())
                    .containsExactlyInAnyOrderElementsOf(before.a2aAgentIds())
                    .doesNotContain(target);
            assertThat(after.toolIds())
                    .containsExactlyInAnyOrderElementsOf(before.toolIds())
                    .doesNotContain(target);
            assertThat(after.resourceIds())
                    .containsExactlyInAnyOrderElementsOf(before.resourceIds())
                    .doesNotContain(target);
            assertThat(after.promptIds())
                    .containsExactlyInAnyOrderElementsOf(before.promptIds())
                    .doesNotContain(target);
            assertThat(after.grpcServiceIds())
                    .containsExactlyInAnyOrderElementsOf(before.grpcServiceIds())
                    .doesNotContain(target);
            assertThat(events(before.id())).isEqualTo(events);
        }
    }
}
