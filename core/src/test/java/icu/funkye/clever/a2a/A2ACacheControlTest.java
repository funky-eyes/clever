package icu.funkye.clever.a2a;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class A2ACacheControlTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "a2a-cache-control-test-jwt-secret-123456789";

    @Test
    void authenticatedManagementAndDirectProxiesDoNotPermitResponseCaching() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:a2a_cache_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("a2a-admin", null, null, "hash", true, List.of());
        UserRecord viewer = identities.createUser("a2a-viewer", null, null, "hash", false, List.of());
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        ApiTokenStore tokens = new JdbcApiTokenStore(ds);
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
        long now = Instant.now().getEpochSecond();
        String adminSession = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        String viewerSession = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                .token();

        AtomicInteger network = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        var auditRecords = new java.util.concurrent.CopyOnWriteArrayList<icu.funkye.clever.audit.AuditRecord>();
        var wrongAuditThread = new AtomicInteger();
        var synchronousManagementAudits = new AtomicInteger();
        var blockLegacyAudit = new java.util.concurrent.atomic.AtomicBoolean();
        var legacyAuditEntered = new java.util.concurrent.CountDownLatch(1);
        var legacyAuditRelease = new java.util.concurrent.CountDownLatch(1);
        var legacyAuditFinished = new java.util.concurrent.CountDownLatch(1);
        icu.funkye.clever.audit.AuditTrailStore auditStore = new icu.funkye.clever.audit.AuditTrailStore() {
            public void append(icu.funkye.clever.audit.AuditRecord record) throws Exception {
                if (record.action() == icu.funkye.clever.audit.AuditAction.EXECUTE && blockLegacyAudit.get()) {
                    legacyAuditEntered.countDown();
                    if (!legacyAuditRelease.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("legacy audit test timed out");
                }
                auditRecords.add(record);
                if (record.action() == icu.funkye.clever.audit.AuditAction.EXECUTE
                        && !Thread.currentThread().getName().equals("clever-data-plane-audit"))
                    wrongAuditThread.incrementAndGet();
                if (record.action() == icu.funkye.clever.audit.AuditAction.CREATE
                        && !Thread.currentThread().getName().equals("clever-data-plane-audit"))
                    synchronousManagementAudits.incrementAndGet();
                if (record.action() == icu.funkye.clever.audit.AuditAction.EXECUTE && blockLegacyAudit.get())
                    legacyAuditFinished.countDown();
            }

            public Optional<icu.funkye.clever.audit.AuditRecord> get(String id) {
                return Optional.empty();
            }

            public List<icu.funkye.clever.audit.AuditRecord> search(icu.funkye.clever.audit.AuditQuery query) {
                return List.of();
            }
        };
        var auditTrail = new icu.funkye.clever.audit.AuditTrailService(auditStore, identities);
        var dataAudit = new icu.funkye.clever.audit.DataPlaneAuditService(
                auditTrail, new icu.funkye.clever.audit.DataPlaneAuditSettings(false));
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                String incoming = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                forwarded.set(incoming);
                if (incoming.contains("simulate-upstream-failure")) {
                    byte[] failure = "upstream unavailable".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503, failure.length);
                    exchange.getResponseBody().write(failure);
                    return;
                }
                JsonNode received = JSON.readTree(incoming);
                ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0");
                body.set("id", received.path("id").deepCopy());
                body.putObject("result").put("private", "agent-task");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                // This upstream caching policy must never override Clever's
                // identity-scoped response caching fence.
                exchange.getResponseHeaders().set("cache-control", "public, max-age=3600");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try {
            String endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/a2a";
            A2AAgentRecord agent = new A2AAgentRecord(
                    "agent-1",
                    "planner",
                    endpoint,
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            A2AAgentStore store = new A2AAgentStore() {
                @Override
                public List<A2AAgentRecord> list(boolean includeInactive) {
                    return List.of(agent);
                }

                @Override
                public Optional<A2AAgentRecord> get(String id) {
                    return "agent-1".equals(id) ? Optional.of(agent) : Optional.empty();
                }

                @Override
                public Optional<A2AAgentRecord> findByName(String name) {
                    return "planner".equals(name) ? Optional.of(agent) : Optional.empty();
                }

                @Override
                public A2AAgentRecord create(A2AAgentRecord value) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public A2AAgentRecord update(A2AAgentRecord value, long version) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public boolean delete(String id) {
                    return false;
                }
            };
            UpstreamTargetPolicy targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            A2AExecutor executor =
                    new A2AExecutor(ApacheHttpTestClients.bounded(), Duration.ofSeconds(2), 64 * 1024, targetPolicy);
            Router router = new Router();
            new A2AManagementApi(store, null, auth, identities, executor, targetPolicy, null, auditTrail, dataAudit)
                    .register(router);

            GatewayResponse unauthenticated = call(router, "GET", "/a2a", null, "");
            assertNoStore(unauthenticated, 401);
            assertThat(unauthenticated.headers()).containsKey("www-authenticate");
            assertNoStore(call(router, "GET", "/a2a", "not-a-jwt", ""), 401);
            assertNoStore(call(router, "POST", "/a2a/planner/invoke", null, "{\"parameters\":{}}"), 401);
            assertNoStore(call(router, "POST", "/a2a/planner/invoke", "not-a-jwt", "{\"parameters\":{}}"), 401);
            // The built-in platform_viewer role grants a2a.read, not a2a.create
            // or a2a.invoke. Verify both allowed reads and denied operations.
            GatewayResponse visibleToViewer = call(router, "GET", "/a2a", viewerSession, "");
            assertNoStore(visibleToViewer, 200);
            assertThat(JSON.readTree(visibleToViewer.body()).size()).isEqualTo(1);
            assertNoStore(call(router, "POST", "/a2a", viewerSession, "{}"), 403);
            assertNoStore(call(router, "POST", "/a2a/planner/invoke", viewerSession, "{\"parameters\":{}}"), 403);
            assertNoStore(call(router, "GET", "/a2a", adminSession, ""), 200);
            assertNoStore(call(router, "GET", "/a2a/agent-1", adminSession, ""), 200);
            assertNoStore(call(router, "GET", "/a2a/unknown", adminSession, ""), 404);
            assertNoStore(call(router, "POST", "/a2a", adminSession, "{"), 400);
            assertNoStore(call(router, "PUT", "/a2a/agent-1", adminSession, "{\"version\":0.0}"), 400);
            assertNoStore(call(router, "PUT", "/a2a/agent-1", adminSession, "{\"timeout_ms\":1.5}"), 400);
            assertThat(network).hasValue(0);

            GatewayResponse invoke =
                    call(router, "POST", "/a2a/planner/invoke", adminSession, "{\"parameters\":{\"query\":\"hello\"}}");
            assertNoStore(invoke, 200);
            assertThat(invoke.headers()).containsEntry("content-type", "application/json");
            assertThat(JSON.readTree(invoke.body())
                            .path("result")
                            .path("private")
                            .asText())
                    .isEqualTo("agent-task");

            GatewayResponse rpc = call(
                    router,
                    "POST",
                    "/a2a/planner/jsonrpc",
                    adminSession,
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7}");
            assertNoStore(rpc, 200);
            assertThat(rpc.headers()).containsEntry("content-type", "application/json");
            assertThat(JSON.readTree(rpc.body()).path("id").asInt()).isEqualTo(7);
            assertThat(network).hasValue(2);

            String big = "90071992547409931234567890123456789";
            String decimal = "0.12345678901234567890123456789";
            String object = "{\"integer\":" + big + ",\"decimal\":" + decimal + ",\"huge\":1e400,\"tiny\":1e-400}";
            String positional = "[" + big + "," + decimal + ",1e400,1e-400]";
            ObjectMapper exactNumbers = JsonMapper.builderWithJackson2Defaults()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .build();
            for (String parameters : List.of(object, positional)) {
                GatewayResponse exact = call(
                        router, "POST", "/a2a/planner/invoke", adminSession, "{\"parameters\":" + parameters + "}");
                assertNoStore(exact, 200);
                assertThat(forwarded.get()).contains(big, decimal);
                JsonNode sent = exactNumbers.readTree(forwarded.get()).path("params");
                assertThat((sent.isArray() ? sent.path(2) : sent.path("huge")).decimalValue())
                        .isEqualByComparingTo("1e400");
                assertThat((sent.isArray() ? sent.path(3) : sent.path("tiny")).decimalValue())
                        .isEqualByComparingTo("1e-400");
            }
            for (String parameters : List.of(object, positional)) {
                String id = parameters.equals(object) ? big : decimal;
                GatewayResponse exactRpc = call(
                        router,
                        "POST",
                        "/a2a/planner/jsonrpc",
                        adminSession,
                        "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"params\":" + parameters + ",\"id\":" + id
                                + "}");
                assertNoStore(exactRpc, 200);
                assertThat(forwarded.get()).contains(big, decimal);
                assertThat(exactNumbers.readTree(forwarded.get()).path("id").decimalValue())
                        .isEqualByComparingTo(id);
            }
            assertThat(network).hasValue(6);
            assertNoStore(
                    call(
                            router,
                            "POST",
                            "/a2a/planner/invoke",
                            adminSession,
                            "{\"parameters\":{\"amount\":1,\"amount\":2}}"),
                    400);
            assertNoStore(
                    call(
                            router,
                            "POST",
                            "/a2a/planner/jsonrpc",
                            adminSession,
                            "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"params\":[]}{}"),
                    400);
            assertThat(network).hasValue(6);
            try (var listener = new icu.funkye.clever.server.NettyHttp1TestServer(router)) {
                var realHttp = listener.post(
                        "/a2a/planner/invoke", adminSession, "{\"parameters\":{\"query\":\"must-not-enter-audit\"}}");
                assertThat(realHttp.statusCode()).isEqualTo(200);
            }
            assertNoStore(
                    call(
                            router,
                            "POST",
                            "/a2a/planner/invoke",
                            adminSession,
                            "{\"parameters\":{\"query\":\"simulate-upstream-failure\"}}"),
                    503);
            dataAudit.close();
            var directRecords = auditRecords.stream()
                    .filter(record -> record.action() == icu.funkye.clever.audit.AuditAction.EXECUTE)
                    .toList();
            assertThat(directRecords).hasSize(11);
            assertThat(directRecords.stream()
                            .filter(record -> record.errorMessage() != null)
                            .map(icu.funkye.clever.audit.AuditRecord::errorMessage))
                    .containsExactlyInAnyOrder("HTTP 403", "HTTP 400", "HTTP 400", "HTTP 503");
            assertThat(directRecords).allSatisfy(record -> {
                assertThat(record.resourceType()).isEqualTo("a2a_agent");
                assertThat(record.resourceName()).isEqualTo("planner");
                assertThat(record.userId()).isIn(admin.id(), viewer.id());
                assertThat(record.correlationId()).isNotBlank();
                assertThat(record.contextJson()).contains("\"permission\":\"a2a.invoke\"", "\"data_plane\":true");
            });
            // The old public constructor supplies only a synchronous AuditTrailService.
            // Its direct A2A request must return while the audit database is blocked.
            var legacyRouter = new Router();
            new A2AManagementApi(store, null, auth, identities, executor, targetPolicy, null, auditTrail)
                    .register(legacyRouter);
            blockLegacyAudit.set(true);
            try (var legacyServer = new icu.funkye.clever.server.NettyHttp1TestServer(legacyRouter)) {
                var response = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return legacyServer.post("/a2a/planner/invoke", adminSession, "{\"parameters\":{}}");
                    } catch (Exception failure) {
                        throw new java.util.concurrent.CompletionException(failure);
                    }
                });
                try {
                    assertThat(legacyAuditEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    assertThat(response.get(2, java.util.concurrent.TimeUnit.SECONDS)
                                    .statusCode())
                            .isEqualTo(200);
                } finally {
                    legacyAuditRelease.countDown();
                }
                assertThat(legacyAuditFinished.await(3, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
            }
            assertThat(wrongAuditThread).hasValue(0);
            assertThat(synchronousManagementAudits.get()).isPositive();
            assertThat(auditRecords.stream()
                            .filter(r -> r.action() == icu.funkye.clever.audit.AuditAction.EXECUTE)
                            .count())
                    .isGreaterThanOrEqualTo(3);
            assertThat(auditRecords.toString()).doesNotContain("must-not-enter-audit", adminSession, viewerSession);
        } finally {
            dataAudit.close();
            upstream.stop(0);
        }
    }

    private static GatewayResponse call(Router router, String method, String path, String token, String body)
            throws Exception {
        Map<String, List<String>> headers = token == null
                ? Map.of("content-type", List.of("application/json"))
                : Map.of("content-type", List.of("application/json"), "authorization", List.of("Bearer " + token));
        RouteMatch match = router.lookup(method, path);
        assertThat(match).isNotNull();
        GatewayRequest request =
                new GatewayRequest(method, path, null, headers, body.getBytes(StandardCharsets.UTF_8), null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }

    private static void assertNoStore(GatewayResponse response, int status) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
    }
}
