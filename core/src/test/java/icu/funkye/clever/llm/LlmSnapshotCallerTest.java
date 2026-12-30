package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class LlmSnapshotCallerTest {
    @Test
    void newSessionsPreservePolicyGenerationButExistingAuthorityChangesDoNot() throws Exception {
        String url = "jdbc:h2:mem:llm-session-generation-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var sessions = stores.require(SessionTokenStore.class);
            long now = Instant.now().getEpochSecond();
            assertThat(sessions.createForUserVersion(
                            new SessionTokenRecord("existing", owner.id(), now, now + 3600, 0), owner.version()))
                    .isTrue();
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var first = loader.load();
            assertThat(sessions.createForUserVersion(
                            new SessionTokenRecord("new", owner.id(), now, now + 3600, 0), owner.version()))
                    .isTrue();
            var added = loader.load();
            assertThat(first.sameData(added)).isFalse();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(first, added);
            assertThat(first.samePolicyGeneration(added)).isTrue();
            assertThat(added.authentication()
                            .authenticate(
                                    new LocalJwtService.TokenClaims(
                                            owner.id(),
                                            "new",
                                            "session",
                                            Set.of(),
                                            null,
                                            false,
                                            false,
                                            now,
                                            now + 3600),
                                    now,
                                    false)
                            .subject())
                    .isEqualTo(owner.id());

            try (var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                    var statement = connection.prepareStatement(
                            "UPDATE clever_session_token SET expires_at=? WHERE jti='existing'")) {
                statement.setLong(1, now + 3000);
                assertThat(statement.executeUpdate()).isOne();
                var changed = loader.load();
                JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(added, changed);
                assertThat(added.samePolicyGeneration(changed)).isFalse();
                statement.setLong(1, now + 3600);
                assertThat(statement.executeUpdate()).isOne();
                var restored = loader.load();
                JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(changed, restored);
                assertThat(added.samePolicyGeneration(restored)).isFalse();
            }
            assertThat(sessions.revoke("existing", owner.id(), now + 1)).isTrue();
            var revoked = loader.load();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(added, revoked);
            assertThat(added.samePolicyGeneration(revoked)).isFalse();
            assertThat(first.samePolicyGeneration(revoked)).isFalse();
            identities.createTeam("new-team", "", owner.id(), List.of());
            var membershipChanged = loader.load();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(revoked, membershipChanged);
            assertThat(revoked.samePolicyGeneration(membershipChanged)).isFalse();
        }
    }

    @Test
    void legacyRoutingAttemptChecksOwnerOncePerAttempt() throws Exception {
        String url = "jdbc:h2:mem:legacy-attempt-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-legacy-attempt-signing-key"));
        try (var backend = new JdbcStorageBackend(config(url), cipher);
                var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                var observer = connection.createStatement()) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", true, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var tokens = stores.require(ApiTokenStore.class);
            long now = Instant.now().getEpochSecond();
            var token = tokens.create(new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    tokens,
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var access = new LlmCallerAccess(
                    auth, stores.require(LlmCallerStore.class), new UpstreamTargetPolicy(Set.of(), false));
            var caller = access.verify(new GatewayRequest(
                    "POST",
                    "/v1/chat/completions",
                    null,
                    Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                    new byte[0],
                    null));
            var route =
                    new LlmRegistry.Route(team, "chat", "model", 1, "provider", 2, "https://example.org", 0, "openai");
            var one = java.math.BigDecimal.ONE;
            var rank = new LlmSpendStore.Pricing(
                    17, new LlmSpendStore.Price(LlmSpendStore.Currency.USD, one, one, one, one));
            observer.execute("SET QUERY_STATISTICS TRUE");
            var ordinary = access.routingAttempt(caller, route, LlmRoutingSignal.Kind.CHAT, 1000, false, null);
            assertThat(ordinary.priceCaptured()).isFalse();
            assertThat(ordinary.selectedPrice()).isNull();
            assertThat(ordinary.quotas()).isNull();
            assertThat(ordinary.budgets()).isNull();
            var ranked = access.routingAttempt(caller, route, LlmRoutingSignal.Kind.CHAT, 1000, true, rank);
            assertThat(ranked.priceCaptured()).isTrue();
            assertThat(ranked.selectedPrice()).isSameAs(rank);
            assertThat(ranked.priceVersion()).isEqualTo(17);
            try (var result = observer.executeQuery(
                    """
                    SELECT SUM(EXECUTION_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                    WHERE UPPER(SQL_STATEMENT) LIKE 'SELECT * FROM CLEVER_API_TOKEN WHERE JTI=%'
                    """)) {
                assertThat(result.next()).isTrue();
                assertThat(result.getLong(1))
                        .as("one legacy token read per attempt")
                        .isEqualTo(2);
            }
            observer.execute("SET QUERY_STATISTICS FALSE");
            assertThat(observer.executeUpdate("UPDATE clever_user SET enabled=FALSE"))
                    .isOne();
            assertThatThrownBy(() -> access.routingAttempt(caller, route, LlmRoutingSignal.Kind.CHAT, 1000, true, rank))
                    .isInstanceOf(AuthenticationException.class);
        }
    }

    private static long delegationChecks(java.sql.Statement observer) throws java.sql.SQLException {
        try (var result = observer.executeQuery(
                """
                SELECT SUM(EXECUTION_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                WHERE UPPER(SQL_STATEMENT) LIKE '%CLEVER_API_TOKEN%'
                  AND UPPER(SQL_STATEMENT) LIKE '%CLEVER_USER_ROLE%'
                  AND UPPER(SQL_STATEMENT) NOT LIKE '%QUERY_STATISTICS%'
                """)) {
            assertThat(result.next()).isTrue();
            return result.getLong(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memoryChatUsesOnlyPublishedCallerStateAndSettlesDeliveredUsage(boolean explicit) throws Exception {
        Map<String, String> settings = explicit ? Map.of("CLEVER_LLM_ACCOUNTING_MODE", "memory") : Map.of();
        String url = "jdbc:h2:mem:llm-memory-chat-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var config = config(url);
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-memory-chat-signing-key"));
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] reply =
                        """
                        {"id":"one","object":"chat.completion","created":1,"model":"upstream",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                        """
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        upstream.start();
        try (var backend = new JdbcStorageBackend(config, cipher);
                var reader = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider",
                            team,
                            "provider",
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var current = new AtomicReference<>(loader.load());
            var auth = new AuthService(
                    config,
                    jwt,
                    reader.stores().require(ApiTokenStore.class),
                    reader.stores().require(IdentityStore.class),
                    new SessionTokenService(reader.stores().require(SessionTokenStore.class)));
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var metrics = icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled();
            var timeout = java.time.Duration.ofSeconds(10);
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var transport = new ApacheLlmTransport(2, timeout);
                    var usage = LlmAsyncUsageStore.fromSettings(durable, queue, prices, config, metrics, settings);
                    var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536, metrics, usage)) {
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        current::get,
                        usage);
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router);
                        var monitor = java.sql.DriverManager.getConnection(url, "sa", "");
                        var observer = monitor.createStatement()) {
                    String path = "/v1/chat/completions";
                    String bearer = jwt.issueApiToken(token);
                    String body =
                            """
                            {"model":"chat","messages":[{"role":"user","content":"hello"}]}
                            """;
                    observer.execute("SET QUERY_STATISTICS TRUE");
                    var first = gateway.post(path, bearer, body);
                    assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
                    assertThat(calls).hasValue(1);
                    assertThat(delegationChecks(observer))
                            .as("memory Chat live delegation SQL")
                            .isZero();
                    observer.execute("SET QUERY_STATISTICS FALSE");

                    // The independent authority pool cannot rescue a missing snapshot or observe a newer token.
                    reader.close();
                    var published = current.getAndSet(null);
                    assertThat(gateway.post(path, bearer, body).statusCode()).isEqualTo(503);
                    assertThat(calls).hasValue(1);
                    current.set(published);
                    assertThat(stores.require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now + 1))
                            .isTrue();
                    var frozen = gateway.post(path, bearer, body);
                    assertThat(frozen.statusCode()).as(frozen.body()).isEqualTo(200);
                    assertThat(calls).hasValue(2);
                    var revoked = loader.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(published, revoked);
                    current.set(revoked);
                    assertThat(gateway.post(path, bearer, body).statusCode()).isEqualTo(401);
                    assertThat(calls).hasValue(2);
                }
            }
            var aggregate = durable.aggregate(team, token.jti(), "model");
            assertThat(aggregate.requests()).isEqualTo(2);
            assertThat(aggregate.attempts()).isEqualTo(2);
            assertThat(aggregate.succeeded()).isEqualTo(2);
            assertThat(aggregate.pending()).isZero();
            assertThat(aggregate.total()).isEqualByComparingTo("6");
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void loginDuringUpstreamResponseDoesNotInvalidateTheDelegatedCall() throws Exception {
        String url = "jdbc:h2:mem:llm-login-race-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-login-race-signing-key"));
        var entered = new AtomicReference<>(new CountDownLatch(1));
        var release = new AtomicReference<>(new CountDownLatch(1));
        var lastBody = new AtomicReference<byte[]>();
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                lastBody.set(exchange.getRequestBody().readAllBytes());
                entered.get().countDown();
                try {
                    if (!release.get().await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(e);
                }
                byte[] body = ("{\"id\":\"one\",\"object\":\"chat.completion\",\"created\":1,"
                                + "\"model\":\"upstream\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                                + "\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
                                + "\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1,\"total_tokens\":3}}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        try (var backend = new JdbcStorageBackend(config(url), cipher);
                var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", true, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider",
                            team,
                            "provider",
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            registry.createModel(
                    new LlmRegistry.Model("mapped", team, "mapped", "provider", "mapped-upstream", true, 0));
            registry.replaceFallbacks(
                    team,
                    "mapped",
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            LlmRetryPolicy.DEFAULT,
                            LlmHealthPolicy.DEFAULT,
                            0,
                            new LlmRoutingTags(List.of("default"), Map.of()),
                            LlmTargetTimeouts.Policy.DEFAULT,
                            LlmResponsesSurface.Policy.DEFAULT,
                            LlmModelNetworks.NONE,
                            new LlmEffortMapping.Policy(new LlmEffortMapping(Map.of("low", "high")), Map.of())));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model", "mapped"));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var current = new AtomicReference<>(loader.load());
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    stores.require(ApiTokenStore.class),
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue =
                            new LlmUsageWriteQueue(icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled());
                    var transport = new ApacheLlmTransport(2, java.time.Duration.ofSeconds(10));
                    var async = new LlmAsyncUsageStore(durable, queue, prices)) {
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        current::get,
                        async);
                try (var adapter = new OpenAiChatAdapter(
                        transport,
                        java.time.Duration.ofSeconds(10),
                        65536,
                        65536,
                        icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                        async)) {
                    var router = new Router();
                    LlmHttpPluginSnapshot.configure(
                            router, icu.funkye.clever.plugins.PluginPipeline.disabled(), current::get);
                    new OpenAiApi(access, adapter, 65536).register(router);
                    try (var gateway = new NettyHttp1TestServer(router);
                            var monitor = java.sql.DriverManager.getConnection(url, "sa", "");
                            var observer = monitor.createStatement()) {
                        // Hold the published snapshot fixed while the live owner is disabled and restored.
                        try (var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                                var update =
                                        connection.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                            update.setBoolean(1, false);
                            update.setString(2, owner.id());
                            assertThat(update.executeUpdate()).isOne();
                            observer.execute("SET QUERY_STATISTICS TRUE");
                            var disabled = gateway.post(
                                    "/v1/chat/completions",
                                    jwt.issueApiToken(token),
                                    "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}");
                            assertThat(disabled.statusCode())
                                    .as(disabled.body())
                                    .isEqualTo(401);
                            assertThat(calls).hasValue(0);
                            assertThat(delegationChecks(observer))
                                    .as("combined live checks")
                                    .isOne();
                            update.setBoolean(1, true);
                            assertThat(update.executeUpdate()).isOne();
                        }
                        long initial = delegationChecks(observer);
                        var response = workers.submit(() -> gateway.post(
                                "/v1/chat/completions",
                                jwt.issueApiToken(token),
                                "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}"));
                        assertThat(entered.get().await(10, TimeUnit.SECONDS)).isTrue();
                        long beforeSend = delegationChecks(observer);
                        var sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
                        sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600);
                        var previous = current.get();
                        var next = loader.load();
                        JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(previous, next);
                        current.set(next);
                        release.get().countDown();
                        var reply = response.get(15, TimeUnit.SECONDS);
                        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
                        assertThat(reply.body()).contains("ok");
                        assertThat(calls).hasValue(1);
                        assertThat(delegationChecks(observer) - beforeSend)
                                .as("live check before returning the response")
                                .isOne();

                        // No snapshot refresh here. A live suspension during the provider call must still
                        // fence delivery, while the dispatched usage remains chargeable exactly once.
                        entered.set(new CountDownLatch(1));
                        release.set(new CountDownLatch(1));
                        var suspended = workers.submit(() -> gateway.post(
                                "/v1/chat/completions",
                                jwt.issueApiToken(token),
                                "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}"));
                        assertThat(entered.get().await(10, TimeUnit.SECONDS)).isTrue();
                        assertThat(observer.executeUpdate(
                                        "UPDATE clever_api_token SET suspended=TRUE WHERE jti='caller'"))
                                .isOne();
                        release.get().countDown();
                        var rejected = suspended.get(15, TimeUnit.SECONDS);
                        assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(401);
                        assertThat(rejected.body()).contains("invalid_api_key").doesNotContain("choices");
                        assertThat(calls).hasValue(2);
                        assertThat(observer.executeUpdate(
                                        "UPDATE clever_api_token SET suspended=FALSE WHERE jti='caller'"))
                                .isOne();

                        // Both policy selection by server tags and an effort rewrite retain their full checks.
                        long mappedStart = delegationChecks(observer);
                        var mapped = gateway.post(
                                "/v1/chat/completions",
                                jwt.issueApiToken(token),
                                """
                                {"model":"mapped","reasoning_effort":"low","messages":[{"role":"user","content":"hello"}]}
                                """);
                        assertThat(mapped.statusCode()).as(mapped.body()).isEqualTo(200);
                        assertThat(OpenAiChatJson.JSON
                                        .readTree(lastBody.get())
                                        .path("reasoning_effort")
                                        .stringValue())
                                .isEqualTo("high");
                        assertThat(delegationChecks(observer) - mappedStart)
                                .as("seven checks before dispatch and one before delivery")
                                .isEqualTo(8);
                        assertThat(calls).hasValue(3);

                        entered.set(new CountDownLatch(1));
                        release.set(new CountDownLatch(1));
                        long taggedStart = delegationChecks(observer);
                        var inFlight = workers.submit(() -> gateway.post(
                                "/v1/chat/completions",
                                jwt.issueApiToken(token),
                                "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                                Map.of(LlmRoutingTags.HEADER, List.of("tagged"))));
                        assertThat(entered.get().await(10, TimeUnit.SECONDS)).isTrue();
                        long taggedChecks = delegationChecks(observer) - taggedStart;
                        observer.execute("SET QUERY_STATISTICS FALSE");
                        assertThat(stores.require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now + 1))
                                .isTrue();
                        var revoked = loader.load();
                        JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(next, revoked);
                        current.set(revoked);
                        release.get().countDown();
                        var uncertain = inFlight.get(15, TimeUnit.SECONDS);
                        assertThat(uncertain.statusCode()).as(uncertain.body()).isEqualTo(409);
                        assertThat(uncertain.body()).contains("policy_changed", "unknown");
                        assertThat(uncertain.headers().firstValue("x-should-retry"))
                                .contains("false");
                        var denied = gateway.post(
                                "/v1/chat/completions",
                                jwt.issueApiToken(token),
                                "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}");
                        assertThat(denied.statusCode()).isEqualTo(401);
                        assertThat(calls).hasValue(4);
                        assertThat(List.of(beforeSend - initial, taggedChecks))
                                .as("live checks before plain and tagged Chat dispatch")
                                .containsExactly(5L, 6L);
                    }
                }
            }
            assertThat(durable.aggregate(team, token.jti(), "model").attempts()).isEqualTo(3);
            assertThat(durable.aggregate(team, token.jti(), "mapped").attempts())
                    .isOne();
        } finally {
            release.get().countDown();
            upstream.stop(0);
        }
    }

    @Test
    void backgroundHealthRetainsConfiguredTargetsWithoutCallerGrants() throws Exception {
        String url = "jdbc:h2:mem:llm-ungranted-health-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "http://127.0.0.1:1234/v1", "openai", true, true, 0),
                    "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            var policy = new LlmHealthPolicy(2, 30000, new LlmHealthPolicy.Background(60, 4));
            registry.replaceFallbacks(
                    team,
                    "model",
                    new LlmRegistry.Fallbacks(
                            0, List.of(), LlmRegistry.RoutingStrategy.FAILOVER, 1, LlmRetryPolicy.DEFAULT, policy));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var original = loader.load();
            var target = original.routes().healthTargets().stream()
                    .filter(value -> value.modelId().equals("model"))
                    .findFirst()
                    .orElseThrow();
            var local = new LlmLocalHealthStore();
            local.retainTargets(original.routes().healthTargets());
            assertThat(local.claimBackground(target)).isNotNull();
            try (var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                    var change = connection.prepareStatement("UPDATE clever_llm_provider SET base_url=? WHERE id=?")) {
                change.setString(1, "http://127.0.0.1:5678/v1");
                change.setString(2, "provider");
                assertThat(change.executeUpdate()).isOne();
            }
            var refreshed = loader.load();
            assertThat(refreshed.sameData(original)).isFalse();
            assertThat(refreshed.routes().changedHealthTargets(original.routes()))
                    .contains(target);

            // A decreasing hint on the direct JDBC path must never keep invalidating verified snapshots.
            var callers = stores.require(LlmCallerStore.class);
            long now = Instant.now().getEpochSecond();
            callers.issue(
                    new ApiTokenRecord(
                            "caller",
                            owner.id(),
                            "caller",
                            Set.of("llm.invoke"),
                            Set.of(team),
                            false,
                            now,
                            now + 3600,
                            null),
                    Set.of("model"));
            var current = callers.candidates("caller", team, "chat")
                    .getFirst()
                    .health()
                    .target();
            var health = callers.healthStore();
            for (int attempt = 0; attempt < 2; attempt++)
                health.observe(health.acquire(current, 10000), LlmHealthStore.Outcome.FAILURE);
            var cooled = loader.load();
            assertThat(callers.candidates("caller", team, "chat")
                            .getFirst()
                            .health()
                            .retryAfterMillis())
                    .isPositive();
            assertThat(cooled.routes()
                            .resolve("caller", team, "chat")
                            .getFirst()
                            .health()
                            .retryAfterMillis())
                    .isZero();
            assertThat(cooled.routes()
                            .resolve("caller", team, "chat")
                            .getFirst()
                            .health()
                            .phase())
                    .isEqualTo(LlmHealthStore.Phase.COOLDOWN);
            assertThat(loader.load().sameData(cooled)).isTrue();
        }
    }

    @Test
    void accountCooldownIsImmediateWhileItsDatabaseWriteWaitsInBackground() throws Exception {
        String url = "jdbc:h2:mem:llm-limit-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-snapshot-caller-key"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var backend = new JdbcStorageBackend(config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", true, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider",
                            LlmRegistry.PLATFORM,
                            "provider",
                            "http://127.0.0.1:1234/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            var model = new LlmRegistry.Model("model", LlmRegistry.PLATFORM, "chat", "provider", "upstream", true, 0);
            registry.createModel(model);
            registry.grantModel(model.id(), team);
            var granted = registry.models(team, "", 10).getFirst();
            registry.replaceFallbacks(
                    LlmRegistry.PLATFORM,
                    model.id(),
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            LlmRetryPolicy.DEFAULT,
                            new LlmHealthPolicy(1, 10_000)));
            stores.require(LlmQuotaStore.class)
                    .replace(
                            team,
                            LlmQuotaStore.Scope.MODEL,
                            granted.id(),
                            0,
                            new LlmQuotaStore.Limits(1L, null, null, null));
            var ratePolicy = stores.require(LlmQuotaStore.class)
                    .createPolicy(
                            team,
                            new LlmQuotaPolicy.Definition(
                                    "rule",
                                    true,
                                    new LlmQuotaPolicy.Match(null, granted.id(), null),
                                    LlmQuotaPolicy.Group.CALLER,
                                    LlmQuotaPolicy.Window.HOUR,
                                    10,
                                    List.of()));
            var accounts = stores.require(LlmProviderAccountStore.class);
            accounts.replaceSecondary("provider", 0, 0, true, true, "second");
            var spend = stores.require(LlmUsageStore.class).spend();
            var price = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD,
                    java.math.BigDecimal.ONE,
                    null,
                    java.math.BigDecimal.ONE,
                    java.math.BigDecimal.ONE);
            spend.replacePricing("provider", "upstream", 0, price);
            spend.replaceBudget(
                    team, new LlmSpendStore.Budget(0, LlmSpendStore.Currency.USD, java.math.BigDecimal.TEN));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of(granted.id()));
            var session = new SessionTokenService(stores.require(SessionTokenStore.class))
                    .issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var snapshot = new AtomicReference<>(loader.load());
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    stores.require(ApiTokenStore.class),
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var blocked = (LlmProviderAccountStore) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {LlmProviderAccountStore.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("limited")) {
                            entered.countDown();
                            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                        }
                        try {
                            return method.invoke(accounts, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue =
                            new LlmUsageWriteQueue(icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled())) {
                var async = new LlmAsyncUsageStore(durable, queue, prices);
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        blocked,
                        snapshot::get,
                        async);
                var request = new GatewayRequest(
                        "GET",
                        "/v1/models",
                        null,
                        Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                        new byte[0],
                        null);
                var caller = access.verify(request);
                var route = access.candidates(caller, "chat").getFirst();
                var localHealth = access.localHealthForManagement();
                localHealth.observe(
                        localHealth.acquire(route.health().target(), 1_000), LlmHealthStore.Outcome.FAILURE);
                assertThat(registry.targetHealth(team, "chat", route.modelVersion(), localHealth))
                        .extracting(LlmHealthStore.Status::phase)
                        .containsExactly(LlmHealthStore.Phase.COOLDOWN);
                assertThat(registry.targetHealth(team, "chat", route.modelVersion()))
                        .extracting(LlmHealthStore.Status::phase)
                        .containsExactly(LlmHealthStore.Phase.HEALTHY);
                var management = new Router();
                var audit = new icu.funkye.clever.audit.AuditTrailService(
                        stores.require(icu.funkye.clever.audit.AuditTrailStore.class), identities);
                new LlmManagementApi(
                                auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false), audit, access)
                        .register(management);
                try (var server = new NettyHttp1TestServer(management)) {
                    var response = server.get("/teams/" + team + "/llm/models/" + granted.id() + "/fallbacks", session);
                    assertThat(response.statusCode()).isEqualTo(200);
                    assertThat(OpenAiChatJson.JSON
                                    .readTree(response.body())
                                    .path("target_health")
                                    .get(0)
                                    .path("status")
                                    .asText())
                            .isEqualTo("cooldown");
                }
                var plan = access.providerAccounts(caller, route);
                access.accountLimited(
                        caller,
                        route,
                        plan.choices().getFirst(),
                        OpenAiApi.Failure.rejectedByProvider(429, 10_000),
                        true);
                try {
                    assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                    assertThat(access.providerAccounts(caller, route)
                                    .choices()
                                    .getFirst()
                                    .cooldownRemainingMillis())
                            .isGreaterThan(0);
                    assertThat(access.providerAccounts(caller, route)
                                    .choices()
                                    .getLast()
                                    .cooldownRemainingMillis())
                            .isZero();
                    var outbound = new AtomicInteger();
                    assertThatThrownBy(() -> access.dispatchAccount(
                                    caller,
                                    route,
                                    plan.choices().getFirst(),
                                    (id, model1, adapter1, endpoint, secret) -> {
                                        outbound.incrementAndGet();
                                        return 0;
                                    }))
                            .isInstanceOf(LlmProviderAccountStore.Unavailable.class);
                    assertThat(outbound).hasValue(0);
                    assertThat(access.<String>dispatchAccount(
                                    caller,
                                    route,
                                    plan.choices().getLast(),
                                    (id, model1, adapter1, endpoint, secret) -> secret))
                            .isEqualTo("second");
                } finally {
                    release.countDown();
                }
                long cooldownDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (accounts.settings("provider").accounts().getFirst().rateLimitCount() != 1) {
                    assertThat(System.nanoTime()).isLessThan(cooldownDeadline);
                    Thread.sleep(20);
                }
                var original = snapshot.get();
                var cooled = loader.load();
                JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(original, cooled);
                assertThat(original.sameData(cooled)).isFalse();
                assertThat(original.samePolicyGeneration(cooled)).isTrue();
                snapshot.set(cooled);
                var refreshedPlan = access.providerAccounts(caller, route);
                assertThat(refreshedPlan.choices().getFirst().cooldownRemainingMillis())
                        .isPositive();
                assertThat(refreshedPlan.choices().getLast().cooldownRemainingMillis())
                        .isZero();
                var blockedDispatch = new AtomicInteger();
                assertThatThrownBy(() -> access.dispatchAccount(
                                caller, route, plan.choices().getFirst(), (id, model1, adapter1, endpoint, secret) -> {
                                    blockedDispatch.incrementAndGet();
                                    return null;
                                }))
                        .isInstanceOf(LlmProviderAccountStore.Unavailable.class);
                assertThat(blockedDispatch).hasValue(0);
                // A request pinned while the account was cooling must use the newer
                // same-policy account state when another replica clears that cooldown.
                var freshAccess = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        accounts,
                        snapshot::get,
                        async);
                var coolingCaller = freshAccess.verify(request);
                try (var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                        var clear = connection.prepareStatement(
                                "UPDATE clever_llm_provider_account_limit SET cooldown_until_ms=0 WHERE provider_id='provider' AND account_id='provider'")) {
                    assertThat(clear.executeUpdate()).isOne();
                }
                var cleared = loader.load();
                JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(cooled, cleared);
                snapshot.set(cleared);
                var clearedChoice = freshAccess
                        .providerAccounts(coolingCaller, route)
                        .choices()
                        .getFirst();
                assertThat(clearedChoice.cooldownRemainingMillis()).isZero();
                assertThat(freshAccess.<String>dispatchAccount(
                                coolingCaller,
                                route,
                                clearedChoice,
                                (id, model1, adapter1, endpoint, secret) -> secret))
                        .isEqualTo("secret");
                var attempt = access.routingAttempt(caller, route, LlmRoutingSignal.Kind.CHAT, 1000, false, null);
                var window = LlmSpendStore.Period.DAY.window(System.currentTimeMillis(), "UTC");
                var eurBudget = new LlmSpendStore.Budget(1, LlmSpendStore.Currency.EUR, java.math.BigDecimal.TEN);
                var zero = new LlmSpendStore.Totals(
                        LlmSpendStore.Currency.EUR,
                        java.math.BigDecimal.ZERO,
                        java.math.BigDecimal.ZERO,
                        java.math.BigDecimal.ZERO);
                var incompatible = new icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot(
                        Map.of(
                                team,
                                new LlmSpendStore.BudgetState(
                                        eurBudget, window.startsAtMs(), window.resetsAtMs(), zero)),
                        Map.of(),
                        Map.of());
                var rejected = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                assertThatThrownBy(() -> async.beginRoutedAdmission(
                                rejected,
                                token.jti(),
                                granted,
                                false,
                                System.currentTimeMillis(),
                                1000,
                                false,
                                attempt.withBudgets(incompatible),
                                null))
                        .isInstanceOf(LlmSpendStore.PriceRequired.class);
                var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                long startedMillis = System.currentTimeMillis();
                assertThat(async.beginRoutedAdmission(
                                        key, token.jti(), granted, false, startedMillis, 1000, false, attempt, null)
                                .admitted())
                        .isTrue();
                async.finish(
                        key,
                        icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS,
                        new LlmUsageStore.Counts(1, 1, null, 2),
                        10,
                        null);
                assertThatThrownBy(() -> async.beginRoutedAdmission(
                                new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                                token.jti(),
                                granted,
                                false,
                                startedMillis,
                                1000,
                                false,
                                attempt,
                                null))
                        .isInstanceOf(LlmQuotaStore.Exceeded.class);

                // A real security change followed by a revert must not restore the old lease.
                try (var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                        var change = connection.prepareStatement(
                                "UPDATE clever_llm_provider SET enabled=? WHERE id='provider'")) {
                    change.setBoolean(1, false);
                    assertThat(change.executeUpdate()).isOne();
                    var disabled = loader.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(cooled, disabled);
                    assertThat(cooled.samePolicyGeneration(disabled)).isFalse();
                    snapshot.set(disabled);
                    assertThatThrownBy(caller::current)
                            .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                    change.setBoolean(1, true);
                    assertThat(change.executeUpdate()).isOne();
                    var restored = loader.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(disabled, restored);
                    assertThat(cooled.samePolicyGeneration(restored)).isFalse();
                    snapshot.set(restored);
                    assertThatThrownBy(caller::current)
                            .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                    var active = access.verify(request);
                    accounts.replaceSecondary("provider", 0, 1, false, false, null);
                    var disabledAccount = loader.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(restored, disabledAccount);
                    assertThat(restored.samePolicyGeneration(disabledAccount)).isFalse();
                    snapshot.set(disabledAccount);
                    assertThatThrownBy(active::current)
                            .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                    accounts.replaceSecondary("provider", 0, 2, true, true, "rotated-secret");
                    var rotatedAccount = loader.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(disabledAccount, rotatedAccount);
                    assertThat(disabledAccount.samePolicyGeneration(rotatedAccount))
                            .isFalse();
                    snapshot.set(rotatedAccount);
                }
            }
            assertThat(accounts.settings("provider").accounts().getFirst().rateLimitCount())
                    .isOne();
            var db = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(stores)
                    .primary();
            try (var connection = db.getConnection();
                    var statement = connection.prepareStatement(
                            "SELECT requests_used,minute_used,day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
                statement.setString(1, team);
                statement.setString(2, granted.id());
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isOne();
                    assertThat(row.getBigDecimal(2)).isEqualByComparingTo("2");
                    assertThat(row.getBigDecimal(3)).isEqualByComparingTo("2");
                }
            }
            try (var connection = db.getConnection();
                    var statement = connection.prepareStatement(
                            "SELECT requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
                statement.setString(1, ratePolicy.id());
                statement.setString(2, token.jti());
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isOne();
                }
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void warmRequestsUseSnapshotAfterPoolClosesAndRejectStaleGeneration() throws Exception {
        String url = "jdbc:h2:mem:llm-caller-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-snapshot-caller-key"));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var lastPath = new AtomicReference<String>();
        upstream.createContext("/v1", exchange -> {
            try (exchange) {
                lastPath.set(exchange.getRequestURI().getPath());
                calls.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                lastPath.set(exchange.getRequestURI().getPath());
                calls.incrementAndGet();
                var response =
                        """
                        {"id":"chat-1","object":"chat.completion","created":1,"model":"upstream",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                        """
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        upstream.start();
        try (var writer = new JdbcStorageBackend(config(url), cipher);
                var reader = new JdbcStorageBackend(config(url), cipher);
                var http = HttpClient.newHttpClient()) {
            var stores = writer.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            var provider = new LlmRegistry.Provider(
                    "provider",
                    team,
                    "provider",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                    "openai",
                    true,
                    true,
                    0);
            registry.createProvider(provider, "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            registry.replaceFallbacks(
                    team,
                    "model",
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            LlmRetryPolicy.DEFAULT,
                            new LlmHealthPolicy(1, 250)));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", "bootstrap", "caller", Set.of("llm.invoke"), Set.of(team), true, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var delegated = new ApiTokenRecord(
                    "delegated",
                    owner.id(),
                    "delegated",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(delegated, Set.of("model"));
            var readStores = reader.stores();
            var auth = new AuthService(
                    bootstrapConfig(),
                    jwt,
                    readStores.require(ApiTokenStore.class),
                    readStores.require(IdentityStore.class),
                    new SessionTokenService(readStores.require(SessionTokenStore.class)));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var current = new AtomicReference<>(loader.load());
            var access = LlmCallerAccess.fromSystemWithSnapshot(
                    auth,
                    readStores.require(LlmCallerStore.class),
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    LlmOidcCallers.disabled(),
                    readStores.require(LlmRegistry.class),
                    readStores.require(LlmProviderAccountStore.class),
                    current::get,
                    null);
            var request = new GatewayRequest(
                    "GET",
                    "/v1/models",
                    null,
                    Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                    new byte[0],
                    null);
            var human = new GatewayRequest(
                    "GET",
                    "/v1/models",
                    null,
                    Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(delegated))),
                    new byte[0],
                    null);
            assertThat(access.discover(human))
                    .extracting(LlmCallerStore.Alias::name)
                    .containsExactly("chat");
            var verifiedHuman = access.verify(human);
            var humanRoute = access.candidates(verifiedHuman, "chat").getFirst();
            var one = java.math.BigDecimal.ONE;
            var rank = new LlmSpendStore.Pricing(
                    17, new LlmSpendStore.Price(LlmSpendStore.Currency.USD, one, one, one, one));
            var ranked = access.routingAttempt(verifiedHuman, humanRoute, LlmRoutingSignal.Kind.CHAT, 1000, true, rank);
            assertThat(ranked.selectedPrice()).isSameAs(rank);
            assertThat(ranked.priceVersion()).isEqualTo(17);
            assertThat(ranked.priceCaptured()).isTrue();
            assertThat(ranked.fallback()).isTrue();
            assertThat(ranked.quotas()).isSameAs(current.get().quotas());
            assertThat(ranked.budgets()).isSameAs(current.get().budgets());
            var selected = access.initialChat(verifiedHuman, "chat");
            assertThat(selected.routes()).containsExactly(humanRoute);
            assertThat(selected.policy()).isNotNull().isSameAs(access.chatPolicy(verifiedHuman, humanRoute));
            assertThatThrownBy(() -> access.initialChat(verifiedHuman, "missing"))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
            assertThatThrownBy(() -> access.candidates(verifiedHuman, "missing"))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
            var original = current.get();
            identities.createUser("unrelated", null, null, "hash", false, List.of());
            var unrelated = loader.load();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(original, unrelated);
            assertThat(original.samePolicyGeneration(unrelated)).isFalse();
            current.set(unrelated);
            verifiedHuman.requireCurrentPolicy();
            assertThat(access.initialChat(verifiedHuman, "chat").policy()).isSameAs(selected.policy());
            reader.close();
            // A failed authority wins even over a failed lookup. Earlier success cannot authorize later reads.
            assertThatThrownBy(() -> access.initialChat(verifiedHuman, "missing"))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThatThrownBy(() -> access.initialChat(verifiedHuman, "chat"))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThatThrownBy(() -> access.candidates(verifiedHuman, "missing"))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThatThrownBy(() -> access.chatPolicy(verifiedHuman, humanRoute))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThatThrownBy(() -> access.providerAccounts(verifiedHuman, humanRoute))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThatThrownBy(() -> access.routingAttempt(
                            verifiedHuman, humanRoute, LlmRoutingSignal.Kind.CHAT, 1000, false, rank))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThat(access.discover(request))
                    .extracting(LlmCallerStore.Alias::name)
                    .containsExactly("chat");
            var stale = access.verify(request);
            var initialRoute = access.candidates(stale, "chat").getFirst();
            var health = access.healthStore();
            var permit = health.acquire(initialRoute.health().target(), 1000);
            health.observe(permit, LlmHealthStore.Outcome.FAILURE);
            assertThat(access.candidates(stale, "chat").getFirst().health().phase())
                    .isEqualTo(LlmHealthStore.Phase.COOLDOWN);
            Thread.sleep(300);
            var route = access.candidates(stale, "chat").getFirst();
            assertThat(route.health().phase()).isEqualTo(LlmHealthStore.Phase.RECOVERY_DUE);
            assertThat(access.<Integer>dispatch(stale, route, (id, model, adapter, endpoint, secret) -> {
                        assertThat(secret).isEqualTo("secret");
                        return http.send(
                                        HttpRequest.newBuilder(endpoint).build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode();
                    }))
                    .isEqualTo(204);
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue =
                            new LlmUsageWriteQueue(icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled());
                    var transport = new ApacheLlmTransport(2, java.time.Duration.ofSeconds(5));
                    var adapter = new OpenAiChatAdapter(
                            transport,
                            java.time.Duration.ofSeconds(5),
                            65536,
                            65536,
                            icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                            new LlmAsyncUsageStore(durable, queue, prices))) {
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    // A warm snapshot may serve the bootstrap caller but cannot replace a human's live check.
                    var unavailable = gateway.post(
                            "/v1/chat/completions",
                            jwt.issueApiToken(delegated),
                            "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}");
                    assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
                    assertThat(unavailable.body())
                            .contains("service_unavailable")
                            .doesNotContain(delegated.jti());
                    assertThat(calls).hasValue(1);
                    var response = gateway.post(
                            "/v1/chat/completions",
                            jwt.issueApiToken(token),
                            "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}");
                    assertThat(response.statusCode())
                            .as("body=%s upstream_calls=%d path=%s", response.body(), calls.get(), lastPath.get())
                            .isEqualTo(200);
                    assertThat(response.body()).contains("ok");
                }
            }
            assertThat(durable.aggregate(team, token.jti(), "model").attempts()).isOne();
            registry.updateProvider(provider, true, "rotated");
            current.set(loader.load());
            assertThatThrownBy(stale::requireCurrentPolicy)
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThatThrownBy(() -> access.initialChat(stale, "chat"))
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThatThrownBy(() -> access.dispatch(stale, route, (id, model, adapter, endpoint, secret) -> {
                        calls.incrementAndGet();
                        return 0;
                    }))
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(calls).hasValue(2);
            assertThat(access.<String>invoke(request, "chat", (id, model, adapter, endpoint, secret) -> secret))
                    .isEqualTo("rotated");

            // Publish a revoked generation between the initial identity read and the HTTP policy check.
            // An observed token revocation must win over a generic policy-generation failure.
            assertThat(stores.require(ApiTokenStore.class).revoke(token.jti(), token.subject(), false, now + 1))
                    .isTrue();
            var revoked = loader.load();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(current.get(), revoked);
            // Initial selection, health reconciliation and identity verification see the old generation.
            var remaining = new AtomicInteger(3);
            var changed = LlmCallerAccess.fromSystemWithSnapshot(
                    auth,
                    readStores.require(LlmCallerStore.class),
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    LlmOidcCallers.disabled(),
                    readStores.require(LlmRegistry.class),
                    readStores.require(LlmProviderAccountStore.class),
                    () -> remaining.getAndDecrement() > 0 ? current.get() : revoked,
                    null);
            assertThatThrownBy(() -> changed.verify(request)).isInstanceOf(AuthenticationException.class);
            remaining.set(Integer.MAX_VALUE);
            var before = changed.verify(request);
            var fresh = changed.candidates(before, "chat").getFirst();
            // Plan selection, identity and policy checks pass. Publication occurs as cooldowns are applied.
            remaining.set(3);
            assertThatThrownBy(() -> changed.providerAccounts(before, fresh))
                    .isInstanceOf(AuthenticationException.class);
            assertThat(calls).hasValue(2);
        } finally {
            upstream.stop(0);
        }
    }

    static CleverConfig bootstrapConfig() throws Exception {
        var defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = components[i].getName().equals("managementBootstrapToken")
                    ? Optional.of("test-only-bootstrap-anchor")
                    : components[i].getAccessor().invoke(defaults);
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    static CleverConfig config(String url) throws Exception {
        CleverConfig defaults = CleverConfig.fromSystem();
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
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}
