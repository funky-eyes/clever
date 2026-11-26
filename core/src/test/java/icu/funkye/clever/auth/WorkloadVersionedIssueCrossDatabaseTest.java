package icu.funkye.clever.auth;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Real engines: crossed factories cannot issue against a different database's workload. */
class WorkloadVersionedIssueCrossDatabaseTest {
    @Test
    void postgres() throws Exception {
        exercise("POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        exercise("MYSQL");
    }

    private static void exercise(String engine) throws Exception {
        String prefix = "CLEVER_TEST_" + engine + "_";
        String urlA = System.getenv(prefix + "URL");
        Assumptions.assumeTrue(urlA != null && !urlA.isBlank(), prefix + "URL is required");
        String urlB = System.getenv(prefix + "SECOND_URL");
        assertThat(urlB)
                .as(prefix + "SECOND_URL is required for isolated cross-database coverage")
                .isNotBlank()
                .isNotEqualTo(urlA);
        String user = System.getenv(prefix + "USER");
        String password = System.getenv(prefix + "PASSWORD");
        String dialect = engine.equals("POSTGRES") ? "postgresql" : "mysql";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (JdbcStorageBackend a = new JdbcStorageBackend(configFor(urlA, user, password, dialect), cipher);
                JdbcStorageBackend b = new JdbcStorageBackend(configFor(urlB, user, password, dialect), cipher);
                HikariDataSource observer = observer(urlA, user, password)) {
            var identities = a.stores().require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var admin = identities.createUser(
                    "workload-db-admin-" + UUID.randomUUID(), null, null, "hash", true, List.of());
            var viewer = identities.createUser(
                    "workload-db-viewer-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            var jwt = new LocalJwtService(Optional.of("workload-cross-db-test-signing-secret-123456789"));
            var sessions = new SessionTokenService(a.stores().require(SessionTokenStore.class));
            long now = Instant.now().getEpochSecond();
            String adminToken = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                    .token();
            String viewerToken = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                    .token();
            var auth = new AuthService(
                    configFor(urlA, user, password, dialect),
                    jwt,
                    a.stores().require(ApiTokenStore.class),
                    identities,
                    sessions);
            var workloadsA = a.stores().require(WorkloadStore.class);
            var workloadsB = b.stores().require(WorkloadStore.class);
            var credentialsA = a.stores().require(WorkloadCredentialStore.class);
            var credentialsB = b.stores().require(WorkloadCredentialStore.class);
            String id = UUID.randomUUID().toString();
            workloadsA.create(workload(id, admin.id(), "tools.read"));
            workloadsB.create(workload(id, admin.id(), "tools.execute"));
            assertThat(workloadsA.get(id).orElseThrow().permissions()).containsExactly("tools.read");
            assertThat(workloadsB.get(id).orElseThrow().permissions()).containsExactly("tools.execute");
            String versioned = "/workloads/" + id + "/credentials/issue-versioned";
            Router crossed = routes(auth, workloadsA, credentialsB);
            Router trusted = routes(auth, workloadsA, credentialsA);
            assertNoStore(call(crossed, versioned, adminToken, 0), 503);
            assertThat(credentialsA.list(id)).isEmpty();
            assertThat(credentialsB.list(id)).isEmpty();
            assertNoStore(call(trusted, versioned, viewerToken, 0), 403);
            assertNoStore(call(trusted, versioned, adminToken, 1), 409);
            assertThat(credentialsA.list(id)).isEmpty();
            assertNoStore(call(trusted, versioned, adminToken, 0), 201);
            assertThat(credentialsA.list(id)).hasSize(1);
            assertNoStore(call(crossed, "/workloads/" + id + "/credentials", adminToken, null), 201);
            assertThat(credentialsB.list(id)).hasSize(1);

            String concurrentId = UUID.randomUUID().toString();
            workloadsA.create(workload(concurrentId, admin.id(), "tools.read"));
            try (Connection writer = observer.getConnection();
                    var executor = Executors.newSingleThreadExecutor()) {
                writer.setAutoCommit(false);
                try (PreparedStatement update =
                        writer.prepareStatement("UPDATE clever_workload SET version=version+1 WHERE id=?")) {
                    update.setString(1, concurrentId);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                var issue = executor.submit(() ->
                        call(trusted, "/workloads/" + concurrentId + "/credentials/issue-versioned", adminToken, 0));
                assertThat(waitForLock(observer, engine)).isTrue();
                writer.commit();
                assertNoStore(issue.get(10, TimeUnit.SECONDS), 409);
            }
            assertThat(credentialsA.list(concurrentId)).isEmpty();
        }
    }

    private static WorkloadRecord workload(String id, String owner, String permission) {
        return new WorkloadRecord(
                id, WorkloadKind.AGENT, id, Set.of(permission), Set.of(), Set.of(), true, owner, 1, 1, 0);
    }

    private static Router routes(AuthService auth, WorkloadStore workloads, WorkloadCredentialStore credentials) {
        Router router = new Router();
        new WorkloadManagementApi(auth, workloads, new WorkloadCredentialService(workloads, credentials), null)
                .register(router);
        return router;
    }

    private static GatewayResponse call(Router router, String path, String token, Integer version) throws Exception {
        var match = router.lookup("POST", path);
        assertThat(match).isNotNull();
        String body =
                version == null ? "{\"name\":\"legacy\"}" : "{\"name\":\"test\",\"expected_version\":" + version + "}";
        return match.handler()
                .handle(new GatewayRequest(
                                "POST",
                                path,
                                null,
                                Map.of(
                                        "authorization",
                                        List.of("Bearer " + token),
                                        "content-type",
                                        List.of("application/json")),
                                body.getBytes(StandardCharsets.UTF_8),
                                null)
                        .withPathParams(match.pathParams()));
    }

    private static void assertNoStore(GatewayResponse response, int status) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
    }

    private static HikariDataSource observer(String url, String user, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        return new HikariDataSource(config);
    }

    private static boolean waitForLock(HikariDataSource source, String engine) throws Exception {
        String sql = engine.equals("POSTGRES")
                ? "SELECT COUNT(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND lower(query) LIKE '%clever_workload%'"
                : "SELECT COUNT(*) FROM performance_schema.data_lock_waits";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (Connection c = source.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            while (System.nanoTime() < deadline) {
                try (var rs = ps.executeQuery()) {
                    if (rs.next() && rs.getLong(1) > 0) return true;
                }
                Thread.sleep(25);
            }
        }
        return false;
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
                case "databaseMaxPoolSize" -> 6;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}
