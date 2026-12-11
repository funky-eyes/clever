package icu.funkye.clever.a2a;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class A2ASecurityAuditHttpTest {
    @Test
    void directPermissionDenialIsRecordedOnceWithoutClassifyingUpstream403() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:a2a_security_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
        var identities = new JdbcIdentityStore(db);
        identities.ensureBuiltInRoles();
        var viewer = identities.createUser("private-viewer", null, null, "hash", false, List.of());
        var admin = identities.createUser("private-admin", null, null, "hash", true, List.of());
        var developer = identities.createUser("other-developer", null, null, "hash", false, List.of());
        var team = identities.createTeam("developer-team", null, null, List.of());
        identities.addTeamMembers(team.id(), List.of(new MemberSeed(developer.id(), "developer")));
        var jwt = new LocalJwtService(Optional.of("a2a-security-audit-test-secret-long-enough"));
        var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
        var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
        long now = Instant.now().getEpochSecond();
        String viewerToken = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                .token();
        String adminToken = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        String developerToken = sessions.issue(jwt, developer.id(), null, developer.version(), now, now + 3600)
                .token();
        var auditStore = new JdbcAuditTrailStore(db);
        var network = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/agent", exchange -> {
            network.incrementAndGet();
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
        });
        upstream.start();
        try {
            var agent = new A2AAgentRecord(
                    "agent-1",
                    "planner",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/agent",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            var privateAgent = new A2AAgentRecord(
                    "agent-2",
                    "private-agent",
                    agent.endpointUrl(),
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2000L,
                    true,
                    Visibility.PRIVATE,
                    null,
                    admin.id(),
                    1,
                    1,
                    0);
            var revokeAfterLookup = new java.util.concurrent.atomic.AtomicBoolean();
            var scopeRevoked = new java.util.concurrent.atomic.AtomicBoolean();
            var revoked = new A2AAgentRecord(
                    agent.id(),
                    agent.name(),
                    agent.endpointUrl(),
                    agent.agentType(),
                    agent.protocolVersion(),
                    agent.description(),
                    agent.passthroughHeaders(),
                    agent.authType(),
                    agent.authConfig(),
                    agent.tags(),
                    agent.timeoutMs(),
                    true,
                    Visibility.PRIVATE,
                    null,
                    admin.id(),
                    agent.createdAt(),
                    agent.updatedAt(),
                    agent.version());
            A2AAgentStore store = new A2AAgentStore() {
                public List<A2AAgentRecord> list(boolean includeInactive) {
                    return List.of(agent);
                }

                public Optional<A2AAgentRecord> get(String id) {
                    return "agent-1".equals(id)
                            ? Optional.of(scopeRevoked.get() ? revoked : agent)
                            : "agent-2".equals(id) ? Optional.of(privateAgent) : Optional.empty();
                }

                public Optional<A2AAgentRecord> findByName(String name) {
                    if ("planner".equals(name) && revokeAfterLookup.getAndSet(false)) scopeRevoked.set(true);
                    return "planner".equals(name)
                            ? Optional.of(agent)
                            : "private-agent".equals(name) ? Optional.of(privateAgent) : Optional.empty();
                }

                public A2AAgentRecord create(A2AAgentRecord value) {
                    throw new UnsupportedOperationException();
                }

                public A2AAgentRecord update(A2AAgentRecord value, long version) {
                    throw new UnsupportedOperationException();
                }

                public boolean delete(String id) {
                    throw new UnsupportedOperationException();
                }
            };
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var executor = new A2AExecutor(ApacheHttpTestClients.bounded(), Duration.ofSeconds(2), 65536, policy);
            try (var queue = new DataPlaneAuditService(
                    new AuditTrailService(auditStore, identities), new DataPlaneAuditSettings(false))) {
                var router = new Router();
                new A2AManagementApi(store, null, auth, identities, executor, policy, null, null, queue)
                        .register(router, new SecurityAuditService(queue, true, false));
                try (var http = new NettyHttp1TestServer(router)) {
                    for (String path : List.of("/a2a/planner/invoke", "/a2a/planner/jsonrpc")) {
                        var response = http.post(path, viewerToken, "{\"method\":\"SendMessage\",\"id\":1}");
                        assertThat(response.statusCode()).isEqualTo(403);
                        assertThat(response.headers().firstValue("cache-control"))
                                .contains("no-store");
                    }
                    assertThat(http.post("/a2a/private-agent/invoke", developerToken, "{}")
                                    .statusCode())
                            .isEqualTo(404);
                    assertThat(http.post("/a2a/not-present/invoke", developerToken, "{}")
                                    .statusCode())
                            .isEqualTo(404);
                    revokeAfterLookup.set(true);
                    var stale = http.post(
                            "/a2a/planner/jsonrpc",
                            developerToken,
                            "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"SendMessage\"}");
                    assertThat(stale.statusCode()).isEqualTo(409);
                    assertThat(stale.body()).contains("-32003", "\"id\":7");
                    assertThat(stale.headers().firstValue("cache-control")).contains("no-store");
                    scopeRevoked.set(false);
                    assertThat(network).hasValue(0);
                    assertThat(http.post("/a2a/planner/invoke", adminToken, "{}")
                                    .statusCode())
                            .isEqualTo(403);
                    assertThat(network).hasValue(1);
                    assertThat(http.post("/a2a/planner/invoke", "invalid-secret-token", "{}")
                                    .statusCode())
                            .isEqualTo(401);
                }
            }
            var events = auditStore.search(new AuditQuery(null, null, "security_event", null, null, null, null, 20, 0));
            assertThat(events).hasSize(5);
            assertThat(events)
                    .filteredOn(event -> event.contextJson().contains("access_denied"))
                    .hasSize(4)
                    .allSatisfy(event -> {
                        assertThat(event.resourceName()).isEqualTo("a2a");
                        assertThat(event.userId()).isNull();
                        assertThat(event.contextJson()).contains("authorization");
                    });
            assertThat(events)
                    .filteredOn(event -> event.contextJson().contains("credential_rejected"))
                    .hasSize(1);
            assertThat(events.toString())
                    .doesNotContain(
                            viewerToken,
                            adminToken,
                            developerToken,
                            "invalid-secret-token",
                            "private-viewer",
                            "private-agent",
                            "planner");
        } finally {
            upstream.stop(0);
            try (var connection = db.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }
}
