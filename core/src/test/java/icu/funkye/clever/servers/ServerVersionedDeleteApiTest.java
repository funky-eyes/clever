package icu.funkye.clever.servers;

import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ServerVersionedDeleteApiTest {
    @AfterEach
    void closeFixtures() {
        JdbcServerAssociationDeltaTest.Fixture.closeAll();
    }

    @Test
    void safeDeleteRejectsRecreatedServerWithSameIdAndVersion() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        Router router = f.router();
        ServerRecord old = f.servers.get("server").orElseThrow();
        assertThat(old.incarnation()).isNotNull();
        assertThat(f.servers.delete("server")).isTrue();
        ServerRecord recreated = f.servers.create(old);
        assertThat(recreated.version()).isEqualTo(old.version());
        assertThat(recreated.incarnation()).isNotEqualTo(old.incarnation());
        assertThat(callSafe(
                                router,
                                f.token,
                                "expected_version=" + old.version() + "&expected_incarnation=" + old.incarnation())
                        .status())
                .isEqualTo(409);
        assertThat(f.servers.get("server")).isPresent();
        assertThat(callSafe(
                                router,
                                f.token,
                                "expected_version=" + recreated.version() + "&expected_incarnation="
                                        + recreated.incarnation())
                        .status())
                .isEqualTo(200);
        assertThat(f.servers.get("server")).isEmpty();
    }

    @Test
    void safeDeleteFailsClosedWhenLegacyWriterCreatesWithoutMarker() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        ServerRecord previous = f.servers.get("server").orElseThrow();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_server_incarnation WHERE server_id='server'")) {
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThat(f.servers.get("server").orElseThrow().incarnation()).isNull();
        assertThat(callSafe(
                                f.router(),
                                f.token,
                                "expected_version=" + previous.version() + "&expected_incarnation="
                                        + previous.incarnation())
                        .status())
                .isEqualTo(503);
        assertThat(f.servers.get("server")).isPresent();
        String path = "/servers/server";
        var match = f.router().lookup("GET", path);
        assertThat(match.handler()
                        .handle(new GatewayRequest(
                                        "GET",
                                        path,
                                        "",
                                        Map.of("authorization", List.of("Bearer " + f.token)),
                                        new byte[0],
                                        null)
                                .withPathParams(match.pathParams()))
                        .status())
                .isEqualTo(200);
        ServerRecord repaired = f.servers.get("server").orElseThrow();
        assertThat(repaired.incarnation()).isNotNull().isNotEqualTo(previous.incarnation());
        assertThat(f.servers.repairMissingIncarnation(repaired).orElseThrow().incarnation())
                .isEqualTo(repaired.incarnation());
        assertThat(callSafe(
                                f.router(),
                                f.token,
                                "expected_version=" + previous.version() + "&expected_incarnation="
                                        + previous.incarnation())
                        .status())
                .isEqualTo(409);
        assertThat(callSafe(
                                f.router(),
                                f.token,
                                "expected_version=" + repaired.version() + "&expected_incarnation="
                                        + repaired.incarnation())
                        .status())
                .isEqualTo(200);
    }

    @Test
    void concurrentRepairsDoNotRotateExistingOrRecreatedMarker() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        ServerRecord original = f.servers.get("server").orElseThrow();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_server_incarnation WHERE server_id='server'")) {
            ps.executeUpdate();
        }
        ServerRecord missing = f.servers.get("server").orElseThrow();
        var executor = Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var first = executor.submit(() -> {
                start.await();
                return f.servers.repairMissingIncarnation(missing).orElseThrow();
            });
            var second = executor.submit(() -> {
                start.await();
                return f.servers.repairMissingIncarnation(missing).orElseThrow();
            });
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).incarnation())
                    .isEqualTo(second.get(10, TimeUnit.SECONDS).incarnation())
                    .isNotEqualTo(original.incarnation());
        } finally {
            executor.shutdownNow();
        }
        assertThat(f.servers.delete("server")).isTrue();
        ServerRecord fresh = f.servers.create(original);
        assertThat(f.servers.repairMissingIncarnation(missing).orElseThrow().incarnation())
                .isEqualTo(fresh.incarnation());
        assertThat(f.servers.deleteIfVersionAndIncarnation(original, original.incarnation()))
                .isFalse();
    }

    @Test
    void repairDoesNotWriteWhenAuthorizedScopeChanges() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_server SET owner_id='Owner' WHERE id='server'")) {
            ps.executeUpdate();
        }
        ServerRecord authorized = f.servers.get("server").orElseThrow();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_server SET owner_id='owner' WHERE id='server'")) {
            ps.executeUpdate();
        }
        assertThat(f.servers.deleteIfVersionAndIncarnation(authorized, authorized.incarnation()))
                .isFalse();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_server_incarnation WHERE server_id='server'")) {
            ps.executeUpdate();
        }
        ServerRecord current = f.servers.repairMissingIncarnation(authorized).orElseThrow();
        assertThat(current.ownerId()).isEqualTo("owner");
        assertThat(current.incarnation()).isNull();
    }

    @Test
    void rejectsStaleMalformedAndUnauthorizedDeletesWithoutMutation() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        Router router = f.router();
        var viewer = f.identities.createUser("server-delete-viewer", null, null, "hash", false, List.of());
        var jwt = new LocalJwtService(Optional.of("server-delta-test-signing-secret-123456789"));
        long now = Instant.now().getEpochSecond();
        String viewerToken = f.sessions
                .issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                .token();
        try (Connection c = f.ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_server SET version=1 WHERE id='server'")) {
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThat(call(router, f.token, "expected_version=0").status()).isEqualTo(409);
        for (String query : List.of(
                "expected_version=",
                "expected_version=-1",
                "expected_version=1.5",
                "expected_version=9223372036854775808",
                "expected_version=1&expected_version=1")) {
            assertThat(call(router, f.token, query).status()).isEqualTo(400);
        }
        assertThat(call(router, viewerToken, "expected_version=1").status()).isIn(403, 404);
        assertThat(f.servers.get("server")).isPresent();
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.outboxCount()).isZero();
        assertThat(call(router, f.token, "expected_version=1").status()).isEqualTo(200);
        assertThat(f.servers.get("server")).isEmpty();
        assertThat(f.outboxCount()).isZero();
    }

    @Test
    void rejectsUntrustedJdbcDataSourcesButPreservesLegacyDelete() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        AtomicInteger connections = new AtomicInteger();
        DataSource routing = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getConnection") && connections.incrementAndGet() > 1)
                        throw new AssertionError("unexpected second connection");
                    try {
                        return method.invoke(f.ds, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var untrusted = new JdbcServerStore(routing, f.cipher);
        Router router = new Router();
        new ServerManagementApi(
                        untrusted,
                        new ServerRegistryService(untrusted, new JdbcRegistryStore(f.ds, f.cipher), null, f.agents),
                        f.auth,
                        f.identities)
                .register(router);
        assertThat(call(router, f.token, "expected_version=0").status()).isEqualTo(503);
        assertThat(connections).hasValue(1);
        assertThat(f.servers.get("server")).isPresent();
        assertThat(f.outboxCount()).isZero();
        assertThat(call(f.router(), f.token, null).status()).isEqualTo(200);
        assertThat(f.servers.get("server")).isEmpty();
    }

    @Test
    void concurrentCommittedUpdateWinsAgainstDeleteWithStaleVersion() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        Router router = f.router();
        try (Connection writer = f.ds.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            writer.setAutoCommit(false);
            try (PreparedStatement update =
                    writer.prepareStatement("UPDATE clever_server SET version=version+1 WHERE id='server'")) {
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            var deletion = executor.submit(() -> call(router, f.token, "expected_version=0"));
            assertThat(waitForBlockedDelete(f.ds)).isTrue();
            writer.commit();
            assertThat(deletion.get(5, TimeUnit.SECONDS).status()).isEqualTo(409);
        }
        assertThat(f.servers.get("server").orElseThrow().version()).isEqualTo(1);
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.outboxCount()).isZero();
    }

    private static boolean waitForBlockedDelete(DataSource source) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (Connection c = source.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL AND LOWER(EXECUTING_STATEMENT) LIKE '%clever_server%'")) {
            while (System.nanoTime() < deadline) {
                try (var rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) return true;
                }
                Thread.sleep(20);
            }
        }
        return false;
    }

    private static GatewayResponse call(Router router, String token, String query) throws Exception {
        String path = "/servers/server";
        var match = router.lookup("DELETE", path);
        assertThat(match).isNotNull();
        return match.handler()
                .handle(new GatewayRequest(
                                "DELETE",
                                path,
                                query,
                                Map.of("authorization", List.of("Bearer " + token)),
                                new byte[0],
                                null)
                        .withPathParams(match.pathParams()));
    }

    private static GatewayResponse callSafe(Router router, String token, String query) throws Exception {
        String path = "/servers/server/safe";
        var match = router.lookup("DELETE", path);
        assertThat(match).isNotNull();
        return match.handler()
                .handle(new GatewayRequest(
                                "DELETE",
                                path,
                                query,
                                Map.of("authorization", List.of("Bearer " + token)),
                                new byte[0],
                                null)
                        .withPathParams(match.pathParams()));
    }
}
