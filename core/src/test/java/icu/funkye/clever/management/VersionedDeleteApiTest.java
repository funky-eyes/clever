package icu.funkye.clever.management;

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
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class VersionedDeleteApiTest {
    private static final ThreadLocal<java.util.List<JdbcStorageBackend>> OPEN =
            ThreadLocal.withInitial(java.util.ArrayList::new);

    @AfterEach
    void closeBackends() {
        for (JdbcStorageBackend backend : OPEN.get()) backend.close();
        OPEN.remove();
    }

    @Test
    void staleMalformedAndUnauthorizedRequestsDoNotDeleteOrPublish() throws Exception {
        Fixture f = new Fixture();
        f.create("gateway", "agent");
        f.bump("clever_gateway", "gateway");
        f.bump("clever_a2a_agent", "agent");
        for (String path : List.of("/gateways/gateway", "/a2a/agent")) {
            assertThat(f.call(path, "expected_version=0", f.admin).status()).isEqualTo(409);
            for (String query : List.of(
                    "expected_version=",
                    "expected_version=-1",
                    "expected_version=1.0",
                    "expected_version=9223372036854775808",
                    "expected_version=1&expected_version=1"))
                assertThat(f.call(path, query, f.admin).status()).isEqualTo(400);
            assertThat(f.call(path, "expected_version=1", f.viewer).status()).isIn(403, 404);
        }
        assertThat(f.gateways.getGateway("gateway")).isPresent();
        assertThat(f.agents.get("agent")).isPresent();
        assertThat(f.outboxCount()).isZero();
        assertThat(f.call("/gateways/gateway", "expected_version=1", f.admin).status())
                .isEqualTo(204);
        assertThat(f.call("/a2a/agent", "expected_version=1", f.admin).status()).isEqualTo(200);
        assertThat(f.outboxCount()).isEqualTo(4);
    }

    @Test
    void legacyRequestsWorkButUnprovenStoresRejectVersionedRequests() throws Exception {
        Fixture f = new Fixture();
        f.create("gateway", "agent");
        AtomicInteger deletes = new AtomicInteger();
        RegistryStore gatewayWrapper = proxy(RegistryStore.class, f.gateways, deletes);
        A2AAgentStore agentWrapper = proxy(A2AAgentStore.class, f.agents, deletes);
        f.routes(gatewayWrapper, agentWrapper, false);
        assertThat(f.call("/gateways/gateway", "expected_version=0", f.admin).status())
                .isEqualTo(503);
        assertThat(f.call("/a2a/agent", "expected_version=0", f.admin).status()).isEqualTo(503);
        assertThat(deletes).hasValue(0);
        assertThat(f.outboxCount()).isZero();
        var rawGateways = new JdbcRegistryStore(f.ds, f.cipher);
        var rawAgents = new JdbcA2AAgentStore(f.ds, f.cipher);
        f.routes(rawGateways, rawAgents, false);
        assertThat(f.call("/gateways/gateway", "expected_version=0", f.admin).status())
                .isEqualTo(503);
        assertThat(f.call("/a2a/agent", "expected_version=0", f.admin).status()).isEqualTo(503);
        DataSource routed = proxy(DataSource.class, f.ds, new AtomicInteger());
        f.routes(new JdbcRegistryStore(routed, f.cipher), new JdbcA2AAgentStore(routed, f.cipher), false);
        assertThat(f.call("/gateways/gateway", "expected_version=0", f.admin).status())
                .isEqualTo(503);
        assertThat(f.call("/a2a/agent", "expected_version=0", f.admin).status()).isEqualTo(503);
        JdbcDataSource other = new JdbcDataSource();
        other.setURL("jdbc:h2:mem:routed_" + UUID.randomUUID().toString().replace("-", ""));
        AtomicInteger gatewayConnections = new AtomicInteger();
        AtomicInteger agentConnections = new AtomicInteger();
        f.routes(
                new JdbcRegistryStore(routingDataSource(f.ds, other, gatewayConnections), f.cipher),
                new JdbcA2AAgentStore(routingDataSource(f.ds, other, agentConnections), f.cipher),
                false);
        assertThat(f.call("/gateways/gateway", "expected_version=0", f.admin).status())
                .isEqualTo(503);
        assertThat(f.call("/a2a/agent", "expected_version=0", f.admin).status()).isEqualTo(503);
        assertThat(gatewayConnections).hasValue(1);
        assertThat(agentConnections).hasValue(1);
        assertThat(f.gateways.getGateway("gateway")).isPresent();
        assertThat(f.agents.get("agent")).isPresent();
        assertThat(f.outboxCount()).isZero();
        f.routes(gatewayWrapper, agentWrapper, false);
        assertThat(f.call("/gateways/gateway", null, f.admin).status()).isEqualTo(204);
        assertThat(f.call("/a2a/agent", null, f.admin).status()).isEqualTo(200);
        assertThat(deletes).hasValue(2);
    }

    @Test
    void committedConcurrentUpdateWinsAgainstWaitingVersionedDelete() throws Exception {
        Fixture f = new Fixture();
        for (String table : List.of("clever_gateway", "clever_a2a_agent")) {
            String id = table.equals("clever_gateway") ? "gateway" : "agent";
            String path = table.equals("clever_gateway") ? "/gateways/gateway" : "/a2a/agent";
            f.createOne(table, id);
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
                assertThat(deletion.get(5, TimeUnit.SECONDS).status()).isEqualTo(409);
            }
        }
        assertThat(f.gateways.getGateway("gateway")).isPresent();
        assertThat(f.agents.get("agent")).isPresent();
        assertThat(f.outboxCount()).isZero();
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T delegate, AtomicInteger deletes) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, method, args) -> {
            if (method.getName().startsWith("delete")) deletes.incrementAndGet();
            try {
                return method.invoke(delegate, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    private static DataSource routingDataSource(DataSource first, DataSource second, AtomicInteger connections) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, method, args) -> {
                    DataSource delegate = method.getName().equals("getConnection") && connections.incrementAndGet() > 1
                            ? second
                            : first;
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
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

    private static final class Fixture {
        final JdbcDataSource ds = new JdbcDataSource();
        final SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        final JdbcRegistryStore gateways;
        final JdbcA2AAgentStore agents;
        final AuthService auth;
        final JdbcIdentityStore identities;
        final String admin;
        final String viewer;
        Router router;

        Fixture() throws Exception {
            ds.setURL("jdbc:h2:mem:versioned_delete_"
                    + UUID.randomUUID().toString().replace("-", "")
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            JdbcStorageBackend backend = new JdbcStorageBackend(h2Config(ds.getURL()), cipher);
            OPEN.get().add(backend);
            gateways = (JdbcRegistryStore) backend.stores().require(RegistryStore.class);
            agents = (JdbcA2AAgentStore) backend.stores().require(A2AAgentStore.class);
            identities = (JdbcIdentityStore) backend.stores().require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            UserRecord adminUser = identities.createUser("delete-admin", null, null, "hash", true, List.of());
            UserRecord viewerUser = identities.createUser("delete-viewer", null, null, "hash", false, List.of());
            LocalJwtService jwt = new LocalJwtService(Optional.of("versioned-delete-test-jwt-secret-123456789"));
            SessionTokenService sessions =
                    new SessionTokenService(backend.stores().require(SessionTokenStore.class));
            auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    backend.stores().require(ApiTokenStore.class),
                    identities,
                    sessions);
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
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            try (Connection c = ds.getConnection();
                    PreparedStatement ps = c.prepareStatement(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL AND LOWER(EXECUTING_STATEMENT) LIKE ?")) {
                ps.setString(1, "%" + table + "%");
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
}
