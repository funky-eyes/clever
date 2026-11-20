package icu.funkye.clever.management;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AManagementApi;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerManagementApi;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class VersionedDeleteCrossDatabaseTest {
    @Test
    void postgresVersionedDelete() throws Exception {
        exercise("POSTGRES");
    }

    @Test
    void mysqlVersionedDelete() throws Exception {
        exercise("MYSQL");
    }

    @Test
    void postgresSafeDeleteIncarnation() throws Exception {
        exerciseSafeDelete("POSTGRES");
    }

    @Test
    void mysqlSafeDeleteIncarnation() throws Exception {
        exerciseSafeDelete("MYSQL");
    }

    private static void exerciseSafeDelete(String engine) throws Exception {
        Fixture f = new Fixture(engine);
        try {
            String id = UUID.randomUUID().toString();
            String agent = UUID.randomUUID().toString();
            f.createOne("clever_a2a_agent", agent);
            f.createServer(id, agent);
            String path = "/servers/" + id;
            ServerRecord old = f.servers.get(id).orElseThrow();
            assertThat(old.incarnation()).isNotBlank();
            assertThat(f.servers.delete(id)).isTrue();
            ServerRecord fresh = f.servers.create(old);
            assertThat(fresh.version()).isEqualTo(old.version());
            assertThat(fresh.incarnation()).isNotEqualTo(old.incarnation());
            assertThat(f.call(path + "/safe", safeQuery(old), f.admin).status()).isEqualTo(409);
            assertThat(f.servers.get(id)).isPresent();
            assertThat(f.call(path + "/safe", safeQuery(fresh), f.admin).status())
                    .isEqualTo(200);
            assertThat(f.servers.get(id)).isEmpty();

            ServerRecord legacy = f.servers.create(old);
            try (Connection c = f.ds.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement("DELETE FROM clever_server_incarnation WHERE server_id=?")) {
                ps.setString(1, id);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            assertThat(f.call(path + "/safe", safeQuery(legacy), f.admin).status())
                    .isEqualTo(503);
            var match = f.router.lookup("GET", path);
            assertThat(match).isNotNull();
            assertThat(match.handler()
                            .handle(new GatewayRequest(
                                            "GET",
                                            path,
                                            "",
                                            Map.of("authorization", List.of("Bearer " + f.admin)),
                                            new byte[0],
                                            null)
                                    .withPathParams(match.pathParams()))
                            .status())
                    .isEqualTo(200);
            ServerRecord repaired = f.servers.get(id).orElseThrow();
            assertThat(repaired.incarnation()).isNotBlank().isNotEqualTo(legacy.incarnation());
            assertThat(f.call(path + "/safe", safeQuery(legacy), f.admin).status())
                    .isEqualTo(409);

            setOwner(f, id, "Owner");
            ServerRecord authorized = f.servers.get(id).orElseThrow();
            setOwner(f, id, "owner");
            assertThat(f.servers.deleteIfVersionAndIncarnation(authorized, authorized.incarnation()))
                    .isFalse();
            try (Connection c = f.ds.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement("DELETE FROM clever_server_incarnation WHERE server_id=?")) {
                ps.setString(1, id);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            ServerRecord current =
                    f.servers.repairMissingIncarnation(authorized).orElseThrow();
            assertThat(current.ownerId()).isEqualTo("owner");
            assertThat(current.incarnation()).isNull();
            ServerRecord latest = f.servers.repairMissingIncarnation(current).orElseThrow();
            assertThat(latest.incarnation()).isNotBlank();
            assertThat(f.call(path + "/safe", safeQuery(latest), f.admin).status())
                    .isEqualTo(200);
            assertThat(f.servers.get(id)).isEmpty();
        } finally {
            f.backend.close();
            f.ds.close();
        }
    }

    private static String safeQuery(ServerRecord server) {
        return "expected_version=" + server.version() + "&expected_incarnation=" + server.incarnation();
    }

    private static void setOwner(Fixture f, String id, String owner) throws Exception {
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_server SET owner_id=? WHERE id=?")) {
            ps.setString(1, owner);
            ps.setString(2, id);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static void exercise(String engine) throws Exception {
        Fixture f = new Fixture(engine);
        try {
            String gateway = UUID.randomUUID().toString();
            String agent = UUID.randomUUID().toString();
            f.create(gateway, agent);
            long before = f.outboxCount();
            f.bump("clever_gateway", gateway);
            f.bump("clever_a2a_agent", agent);
            for (String path : List.of("/gateways/" + gateway, "/a2a/" + agent)) {
                assertThat(f.call(path, "expected_version=0", f.admin).status()).isEqualTo(409);
                assertThat(f.call(path, "expected_version=1", f.viewer).status())
                        .isIn(403, 404);
            }
            assertThat(f.gateways.getGateway(gateway)).isPresent();
            assertThat(f.agents.get(agent)).isPresent();
            assertThat(f.outboxCount()).isEqualTo(before);
            assertThat(f.call("/gateways/" + gateway, "expected_version=1", f.admin)
                            .status())
                    .isEqualTo(204);
            assertThat(f.call("/a2a/" + agent, "expected_version=1", f.admin).status())
                    .isEqualTo(200);
            assertThat(f.gateways.getGateway(gateway)).isEmpty();
            assertThat(f.agents.get(agent)).isEmpty();
            assertThat(f.outboxCount()).isEqualTo(before + 4);
            for (String table : List.of("clever_gateway", "clever_a2a_agent")) {
                String id = UUID.randomUUID().toString();
                f.createOne(table, id);
                String path = (table.equals("clever_gateway") ? "/gateways/" : "/a2a/") + id;
                long events = f.outboxCount();
                try (Connection writer = f.ds.getConnection();
                        var executor = Executors.newSingleThreadExecutor()) {
                    writer.setAutoCommit(false);
                    try (PreparedStatement update =
                            writer.prepareStatement("UPDATE " + table + " SET version=version+1 WHERE id=?")) {
                        update.setString(1, id);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    var deletion = executor.submit(() -> f.call(path, "expected_version=0", f.admin));
                    assertThat(f.waitForBlockedQuery(table)).isTrue();
                    writer.commit();
                    assertThat(deletion.get(10, TimeUnit.SECONDS).status()).isEqualTo(409);
                }
                assertThat(f.outboxCount()).isEqualTo(events);
                if (table.equals("clever_gateway"))
                    assertThat(f.gateways.getGateway(id)).isPresent();
                else assertThat(f.agents.get(id)).isPresent();
            }
            String server = UUID.randomUUID().toString();
            String targetAgent = UUID.randomUUID().toString();
            f.createOne("clever_a2a_agent", targetAgent);
            f.createServer(server, targetAgent);
            String path = "/servers/" + server;
            long events = f.outboxCount();
            assertThat(f.call(path, "expected_version=1", f.admin).status()).isEqualTo(409);
            for (String query : List.of(
                    "expected_version=",
                    "expected_version=-1",
                    "expected_version=1.5",
                    "expected_version=9223372036854775808",
                    "expected_version=0&expected_version=0")) {
                assertThat(f.call(path, query, f.admin).status()).isEqualTo(400);
            }
            assertThat(f.call(path, "expected_version=0", f.viewer).status()).isIn(403, 404);
            try (Connection writer = f.ds.getConnection();
                    var executor = Executors.newSingleThreadExecutor()) {
                writer.setAutoCommit(false);
                try (PreparedStatement update =
                        writer.prepareStatement("UPDATE clever_server SET version=version+1 WHERE id=?")) {
                    update.setString(1, server);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                var deletion = executor.submit(() -> f.call(path, "expected_version=0", f.admin));
                assertThat(f.waitForBlockedQuery("clever_server")).isTrue();
                writer.commit();
                assertThat(deletion.get(10, TimeUnit.SECONDS).status()).isEqualTo(409);
            }
            assertThat(f.servers.get(server).orElseThrow().a2aAgentIds()).containsExactly(targetAgent);
            assertThat(f.outboxCount()).isEqualTo(events);
            assertThat(f.call(path, "expected_version=1", f.admin).status()).isEqualTo(200);
            assertThat(f.servers.get(server)).isEmpty();
            assertThat(f.outboxCount()).isEqualTo(events);
            String legacy = UUID.randomUUID().toString();
            f.createServer(legacy, targetAgent);
            assertThat(f.call("/servers/" + legacy, null, f.admin).status()).isEqualTo(200);
            assertThat(f.servers.get(legacy)).isEmpty();
        } finally {
            f.backend.close();
            f.ds.close();
        }
    }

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

    private static final class Fixture {
        final HikariDataSource ds;
        final JdbcStorageBackend backend;
        final String engine;
        final JdbcRegistryStore gateways;
        final JdbcA2AAgentStore agents;
        final JdbcServerStore servers;
        final AuthService auth;
        final JdbcIdentityStore identities;
        final String admin;
        final String viewer;
        Router router;

        Fixture(String engine) throws Exception {
            this.engine = engine;
            String prefix = "CLEVER_TEST_" + engine + "_";
            String url = System.getenv(prefix + "URL");
            Assumptions.assumeTrue(url != null && !url.isBlank(), prefix + "URL is required");
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(url);
            config.setUsername(System.getenv(prefix + "USER"));
            config.setPassword(System.getenv(prefix + "PASSWORD"));
            config.setMaximumPoolSize(8);
            config.setMinimumIdle(0);
            ds = new HikariDataSource(config);
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            CleverConfig serverConfig = configFor(
                    url,
                    System.getenv(prefix + "USER"),
                    System.getenv(prefix + "PASSWORD"),
                    engine.equals("POSTGRES") ? "postgresql" : "mysql");
            backend = new JdbcStorageBackend(serverConfig, cipher);
            var stores = backend.stores();
            gateways = (JdbcRegistryStore) stores.require(RegistryStore.class);
            agents = (JdbcA2AAgentStore) stores.require(A2AAgentStore.class);
            servers = (JdbcServerStore) stores.require(ServerStore.class);
            identities = (JdbcIdentityStore) stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            UserRecord adminUser =
                    identities.createUser("delete-admin-" + UUID.randomUUID(), null, null, "hash", true, List.of());
            UserRecord viewerUser =
                    identities.createUser("delete-viewer-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            LocalJwtService jwt = new LocalJwtService(Optional.of("versioned-delete-test-jwt-secret-123456789"));
            SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
            auth = new AuthService(serverConfig, jwt, stores.require(ApiTokenStore.class), identities, sessions);
            long now = Instant.now().getEpochSecond();
            admin = sessions.issue(jwt, adminUser.id(), null, adminUser.version(), now, now + 3600)
                    .token();
            viewer = sessions.issue(jwt, viewerUser.id(), null, viewerUser.version(), now, now + 3600)
                    .token();
            routes(gateways, agents, true);
        }

        void routes(RegistryStore registry, A2AAgentStore a2a, boolean changes) {
            router = new Router();
            RegistryChangePublisher publisher = changes ? new RegistryChangePublisher(null, registry, null) : null;
            new ManagementApi(registry, null, auth, identities, publisher).register(router);
            new A2AManagementApi(a2a, null, auth, identities, null, null, publisher).register(router);
            new ServerManagementApi(servers, new ServerRegistryService(servers, registry, null, a2a), auth, identities)
                    .register(router);
        }

        void createServer(String id, String agent) throws Exception {
            servers.create(new ServerRecord(
                    id,
                    id,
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
                    Set.of(agent),
                    Set.of(),
                    1,
                    1,
                    0));
        }

        void create(String gateway, String agent) throws Exception {
            createOne("clever_gateway", gateway);
            createOne("clever_a2a_agent", agent);
        }

        void createOne(String table, String id) throws Exception {
            if (table.equals("clever_gateway"))
                gateways.createGateway(new GatewayRecord(
                        id,
                        id,
                        "https://example.test",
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
            else
                agents.create(new A2AAgentRecord(
                        id,
                        id,
                        "https://example.test",
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        "none",
                        null,
                        List.of(),
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0));
        }

        void bump(String table, String id) throws Exception {
            try (Connection c = ds.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement("UPDATE " + table + " SET version=version+1 WHERE id=?")) {
                ps.setString(1, id);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
        }

        GatewayResponse call(String path, String query, String token) throws Exception {
            var match = router.lookup("DELETE", path);
            assertThat(match).isNotNull();
            var request = new GatewayRequest(
                    "DELETE", path, query, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
            return match.handler().handle(request.withPathParams(match.pathParams()));
        }

        long outboxCount() throws Exception {
            try (Connection c = ds.getConnection();
                    Statement s = c.createStatement();
                    var rs = s.executeQuery("SELECT COUNT(*) FROM clever_notification_outbox")) {
                rs.next();
                return rs.getLong(1);
            }
        }

        boolean waitForBlockedQuery(String table) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String sql = engine.equals("POSTGRES")
                    ? "SELECT COUNT(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND lower(query) LIKE ?"
                    : "SELECT COUNT(*) FROM performance_schema.data_lock_waits";
            try (Connection c = ds.getConnection();
                    PreparedStatement ps = c.prepareStatement(sql)) {
                if (engine.equals("POSTGRES")) ps.setString(1, "%" + table + "%");
                while (System.nanoTime() < deadline) {
                    try (var rs = ps.executeQuery()) {
                        if (rs.next() && rs.getLong(1) > 0) return true;
                    }
                    Thread.sleep(25);
                }
            }
            return false;
        }
    }
}
