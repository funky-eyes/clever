package icu.funkye.clever.servers;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class JdbcServerAssociationDeltaTest {
    @org.junit.jupiter.api.AfterEach
    void closeFixtures() {
        Fixture.closeAll();
    }

    @Test
    void routeChangesEachCatalogAssociationAndPreservesOtherAssociations() throws Exception {
        Fixture f = new Fixture();
        LocalCatalogStore catalog = f.backend.stores().require(LocalCatalogStore.class);
        catalog.createTool(new LocalToolRecord(
                "tool",
                "tool",
                null,
                "https://example.com/tool",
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
                0L));
        catalog.createResource(new LocalResourceRecord(
                "resource",
                "https://example.com/resource",
                "resource",
                null,
                "text/plain",
                "content",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L));
        catalog.createPrompt(new LocalPromptRecord(
                "prompt", "prompt", null, null, "hello", null, null, true, Visibility.PUBLIC, null, null, 1L, 1L, 0L));
        Router router = new Router();
        var service = new ServerRegistryService(
                f.servers, f.backend.stores().require(RegistryStore.class), catalog, f.agents);
        new ServerManagementApi(f.servers, service, f.auth, f.identities).register(router);
        int version = 0;
        for (String type : List.of("tool", "resource", "prompt")) {
            String add = "{\"type\":\"" + type + "\",\"operation\":\"add\",\"id\":\"" + type + "\",\"version\":"
                    + version + "}";
            assertThat(call(router, f.path, f.narrowedToken, add).status()).isEqualTo(403);
            assertThat(call(router, f.path, f.token, add).status()).isEqualTo(200);
            assertThat(call(router, f.path, f.token, add).status()).isEqualTo(409);
            version++;
        }
        var associated = f.servers.get("server").orElseThrow();
        assertThat(associated.toolIds()).containsExactly("tool");
        assertThat(associated.resourceIds()).containsExactly("resource");
        assertThat(associated.promptIds()).containsExactly("prompt");
        assertThat(associated.a2aAgentIds()).containsExactly("hidden");
        for (String type : List.of("tool", "resource", "prompt")) {
            String remove = "{\"type\":\"" + type + "\",\"operation\":\"remove\",\"id\":\"" + type + "\",\"version\":"
                    + version++ + "}";
            assertThat(call(router, f.path, f.token, remove).status()).isEqualTo(200);
        }
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.outboxCount()).isEqualTo(6);
    }

    @Test
    void replacedServerIdentityRejectsStaleAssociation() throws Exception {
        Fixture f = new Fixture();
        ServerRecord original = f.servers.get("server").orElseThrow();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_server_incarnation SET incarnation=? WHERE server_id=?")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, original.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThatThrownBy(() -> f.servers.changeAssociation(original, f.target, true, f.session))
                .isInstanceOf(OptimisticLockException.class);
        assertThat(f.outboxCount()).isZero();
    }

    @Test
    void catalogAssociationWaitsForTheServerRowLock() throws Exception {
        Fixture f = new Fixture();
        var catalog = f.backend.stores().require(LocalCatalogStore.class);
        catalog.createPrompt(new LocalPromptRecord(
                "prompt", "prompt", null, null, "hello", null, null, true, Visibility.PUBLIC, null, null, 1L, 1L, 0L));
        var snapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.PROMPT,
                "prompt",
                ServerAssociationSnapshot.Provider.LOCAL,
                0,
                Visibility.PUBLIC,
                null,
                null);
        var server = f.servers.get("server").orElseThrow();
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps =
                    blocker.prepareStatement("SELECT id FROM clever_server WHERE id=? FOR UPDATE")) {
                ps.setString(1, "server");
                try (var rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                }
            }
            var result = executor.submit(() -> f.servers.changeAssociation(server, snapshot, true, f.session));
            assertThat(waitForBlockedQuery(f.ds, "clever_server")).isTrue();
            assertThat(result.isDone()).isFalse();
            blocker.commit();
            assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        }
        assertThat(f.servers.get("server").orElseThrow().promptIds()).containsExactly("prompt");
        assertThat(f.outboxCount()).isEqualTo(1);
    }

    @Test
    void catalogTargetDisabledWhileWaitingDoesNotWriteAssociation() throws Exception {
        Fixture f = new Fixture();
        var catalog = f.backend.stores().require(LocalCatalogStore.class);
        catalog.createPrompt(new LocalPromptRecord(
                "prompt", "prompt", null, null, "hello", null, null, true, Visibility.PUBLIC, null, null, 1L, 1L, 0L));
        var snapshot = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.PROMPT,
                "prompt",
                ServerAssociationSnapshot.Provider.LOCAL,
                0,
                Visibility.PUBLIC,
                null,
                null);
        var server = f.servers.get("server").orElseThrow();
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                    "UPDATE clever_local_prompt SET enabled=FALSE, version=version+1 WHERE id=?")) {
                ps.setString(1, "prompt");
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            var result = executor.submit(() -> f.servers.changeAssociation(server, snapshot, true, f.session));
            assertThat(waitForBlockedQuery(f.ds, "clever_local_prompt")).isTrue();
            blocker.commit();
            assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        assertThat(f.servers.get("server").orElseThrow().promptIds()).isEmpty();
        assertThat(f.outboxCount()).isZero();
    }

    @Test
    void routeAddsAndRemovesOnlySelectedEntityAndRejectsUnsupportedCredentials() throws Exception {
        Fixture f = new Fixture();
        Router router = f.router();
        String body = "{\"type\":\"a2a\",\"operation\":\"add\",\"id\":\"visible\",\"version\":0}";
        assertThat(call(router, f.path, null, body).status()).isEqualTo(401);
        assertThat(call(router, f.path, f.narrowedToken, body).status()).isEqualTo(403);
        assertThat(call(router, f.path, f.token, body.replace("\"a2a\"", "\"tool\""))
                        .status())
                .isEqualTo(503);
        GatewayResponse added = call(router, f.path, f.token, body);
        assertThat(added.status()).isEqualTo(200);
        assertThat(JsonMapper.builderWithJackson2Defaults()
                        .build()
                        .readTree(added.body())
                        .path("version")
                        .asInt())
                .isEqualTo(1);
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactlyInAnyOrder("hidden", "visible");
        assertThat(call(router, f.path, f.token, body).status()).isEqualTo(409);
        String remove = "{\"type\":\"a2a\",\"operation\":\"remove\",\"id\":\"visible\",\"version\":1}";
        assertThat(call(router, f.path, f.token, remove).status()).isEqualTo(200);
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.outboxCount()).isEqualTo(2);
        f.sessions.revokeForUser(f.session.sessionId(), f.admin.id());
        assertThat(call(router, f.path, f.token, body).status()).isEqualTo(401);
    }

    @Test
    void revokedSessionCommittedWhileChangeWaitsRejectsWithoutWriteOrNotification() throws Exception {
        Fixture f = new Fixture();
        ServerRecord snapshot = f.servers.get("server").orElseThrow();
        try (Connection revoker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            revoker.setAutoCommit(false);
            try (PreparedStatement update =
                    revoker.prepareStatement("UPDATE clever_session_token SET revoked_at=? WHERE jti=?")) {
                update.setLong(1, Instant.now().getEpochSecond());
                update.setString(2, f.session.sessionId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            var result = executor.submit(() -> f.servers.changeAssociation(snapshot, f.target, true, f.session));
            assertThat(waitForBlockedQuery(f.ds, "clever_session_token")).isTrue();
            assertThat(result.isDone()).isFalse();
            revoker.commit();
            assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.servers.get("server").orElseThrow().version()).isZero();
        assertThat(f.outboxCount()).isZero();
    }

    @Test
    void staleTargetAndDisabledAdministratorFailClosed() throws Exception {
        Fixture f = new Fixture();
        ServerRecord before = f.servers.get("server").orElseThrow();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_a2a_agent SET enabled=?,version=version+1 WHERE id=?")) {
            ps.setBoolean(1, false);
            ps.setString(2, "visible");
            ps.executeUpdate();
        }
        assertThatThrownBy(() -> f.servers.changeAssociation(before, f.target, true, f.session))
                .isInstanceOf(OptimisticLockException.class);
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_user SET is_admin=? WHERE id=?")) {
            ps.setBoolean(1, false);
            ps.setString(2, f.admin.id());
            ps.executeUpdate();
        }
        assertThatThrownBy(() -> f.servers.changeAssociation(before, f.target, true, f.session))
                .isInstanceOf(OptimisticLockException.class);
        assertThat(f.outboxCount()).isZero();
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
    }

    @Test
    void sessionExpiryWhileWaitingForTargetRollsBackWithoutNotification() throws Exception {
        Fixture f = new Fixture();
        long expiry = Instant.now().getEpochSecond() + 6;
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_session_token SET expires_at=? WHERE jti=?")) {
            ps.setLong(1, expiry);
            ps.setString(2, f.session.sessionId());
            ps.executeUpdate();
        }
        var expiring =
                new ManagementSessionFence(f.session.userId(), f.session.sessionId(), f.session.issuedAt(), expiry);
        ServerRecord before = f.servers.get("server").orElseThrow();
        try (Connection blocker = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps =
                    blocker.prepareStatement("UPDATE clever_a2a_agent SET version=version WHERE id=?")) {
                ps.setString(1, "visible");
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            var result = executor.submit(() -> f.servers.changeAssociation(before, f.target, true, expiring));
            assertThat(waitForBlockedQuery(f.ds, "clever_a2a_agent")).isTrue();
            assertThat(result.isDone()).isFalse();
            while (Instant.now().getEpochSecond() < expiry) Thread.sleep(25);
            blocker.commit();
            assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(OptimisticLockException.class);
        }
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.servers.get("server").orElseThrow().version()).isZero();
        assertThat(f.outboxCount()).isZero();
    }

    static class Fixture {
        private static final ThreadLocal<java.util.List<JdbcStorageBackend>> OPEN =
                ThreadLocal.withInitial(java.util.ArrayList::new);
        final JdbcDataSource ds = new JdbcDataSource();
        final JdbcStorageBackend backend;
        final SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        final JdbcIdentityStore identities;
        final UserRecord admin;
        final SessionTokenService sessions;
        final AuthService auth;
        final JdbcServerStore servers;
        final JdbcA2AAgentStore agents;
        final String token;
        final String narrowedToken;
        final ManagementSessionFence session;
        final String path = "/servers/server/associations";
        final ServerAssociationSnapshot target = new ServerAssociationSnapshot(
                ServerAssociationSnapshot.EntityType.A2A,
                "visible",
                ServerAssociationSnapshot.Provider.A2A,
                0,
                Visibility.PUBLIC,
                null,
                null);

        Fixture() throws Exception {
            ds.setURL("jdbc:h2:mem:server_delta_" + UUID.randomUUID().toString().replace("-", "")
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000");
            ds.setUser("sa");
            backend = new JdbcStorageBackend(h2Config(ds.getURL()), cipher);
            OPEN.get().add(backend);
            identities = (JdbcIdentityStore) backend.stores().require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            admin = identities.createUser("delta-admin", null, null, "hash", true, List.of());
            LocalJwtService jwt = new LocalJwtService(Optional.of("server-delta-test-signing-secret-123456789"));
            sessions = new SessionTokenService(backend.stores().require(SessionTokenStore.class));
            auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    backend.stores().require(ApiTokenStore.class),
                    identities,
                    sessions);
            long now = Instant.now().getEpochSecond();
            token = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                    .token();
            narrowedToken = sessions.issue(jwt, admin.id(), Set.of("narrow"), admin.version(), now, now + 3600)
                    .token();
            var claims = jwt.verify(token);
            session = new ManagementSessionFence(admin.id(), claims.jti(), claims.issuedAt(), claims.expiresAt());
            agents = (JdbcA2AAgentStore) backend.stores().require(icu.funkye.clever.a2a.A2AAgentStore.class);
            agents.create(agent("hidden", Visibility.PRIVATE, "other"));
            agents.create(agent("visible", Visibility.PUBLIC, null));
            servers = (JdbcServerStore) backend.stores().require(ServerStore.class);
            servers.create(new ServerRecord(
                    "server",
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
                    Set.of(),
                    Set.of("hidden"),
                    Set.of(),
                    1L,
                    1L,
                    0L));
            try (Connection c = ds.getConnection();
                    PreparedStatement ps = c.prepareStatement("DELETE FROM clever_notification_outbox")) {
                ps.executeUpdate();
            }
        }

        static void closeAll() {
            for (JdbcStorageBackend backend : OPEN.get()) backend.close();
            OPEN.remove();
        }

        Router router() {
            Router router = new Router();
            new ServerManagementApi(
                            servers,
                            new ServerRegistryService(servers, new JdbcRegistryStore(ds, cipher), null, agents),
                            auth,
                            identities)
                    .register(router);
            return router;
        }

        int outboxCount() throws Exception {
            try (Connection c = ds.getConnection();
                    var ps = c.prepareStatement("SELECT COUNT(*) FROM clever_notification_outbox");
                    var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static A2AAgentRecord agent(String id, Visibility visibility, String owner) {
        return new A2AAgentRecord(
                id,
                id,
                "https://example.com/" + id,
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
                1L,
                1L,
                0L);
    }

    private static GatewayResponse call(Router router, String path, String token, String body) throws Exception {
        var match = router.lookup("POST", path);
        Map<String, List<String>> headers = token == null
                ? Map.of("content-type", List.of("application/json"))
                : Map.of("content-type", List.of("application/json"), "authorization", List.of("Bearer " + token));
        return match.handler()
                .handle(new GatewayRequest("POST", path, null, headers, body.getBytes(StandardCharsets.UTF_8), null)
                        .withPathParams(match.pathParams()));
    }

    private static CleverConfig h2Config(String url) throws Exception {
        CleverConfig original = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> "h2";
                case "databaseUser" -> "sa";
                case "databasePassword" -> "";
                case "databaseMaxPoolSize" -> 5;
                default -> components[i].getAccessor().invoke(original);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    private static boolean waitForBlockedQuery(JdbcDataSource ds, String table) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (Connection observer = ds.getConnection();
                PreparedStatement ps = observer.prepareStatement(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL AND LOWER(EXECUTING_STATEMENT) LIKE ?")) {
            ps.setString(1, "%" + table.toLowerCase(java.util.Locale.ROOT) + "%");
            while (System.nanoTime() < deadline) {
                try (var rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) return true;
                }
                Thread.sleep(20);
            }
        }
        return false;
    }
}
