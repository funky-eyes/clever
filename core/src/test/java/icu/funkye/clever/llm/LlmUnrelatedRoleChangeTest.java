package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #436: a role change of ANOTHER member of the same team must not fence an in-flight request made with an
 * unrelated delegated token. One shared in-memory H2 database, two {@link JdbcStorageBackend} replicas and one
 * Netty test server. Replica B writes; the serving replica A reloads and publishes its snapshot while the request
 * is held at the upstream. Refresh is manual. Deterministic latches and bounded waits.
 */
class LlmUnrelatedRoleChangeTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String BODY = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    private static final String COMPLETION =
            "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"upstream\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}";

    @Test
    void anotherMembersRoleChangeDoesNotFenceARequestWithoutTheRouterHook() throws Exception {
        // Production installs the router-level LLM snapshot hook only when plugins are installed. On two real
        // gateways without plugins this scenario was answered 503 while the change was in flight.
        var outcome = exercise((a, b) -> switchRole(b, a.team, a.other, "viewer", "developer"), false, false);
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(200);
        assertThat(outcome.body()).contains("\"ok\"").doesNotContain("policy_changed");
    }

    @Test
    void anotherMembersRoleChangePublishedBeforeTheRequestDoesNotRefuseItWithoutTheRouterHook() throws Exception {
        // A request that arrives after an unrelated change was published must be served without the router hook.
        var outcome = exercise((a, b) -> switchRole(b, a.team, a.other, "viewer", "developer"), true, false);
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(200);
        assertThat(outcome.body()).contains("\"ok\"");
    }

    @Test
    void aSnapshotWithdrawnWhileTheRequestIsInFlightIsRefusedAsUnavailable() throws Exception {
        // The request started with a snapshot and had already reached its upstream. When no snapshot is
        // available any more, it is answered as an unknown outcome that must not be retried: the upstream
        // ran, so it is neither a success nor a retryable "unavailable". It is never an internal error.
        var outcome = exercise((a, b) -> a.withdrawSnapshot().run(), false, true);
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(409);
        assertThat(outcome.body())
                .contains("\"code\":\"policy_changed\"", "\"outcome\":\"unknown\"")
                .doesNotContain("internal_error");
        assertThat(outcome.headers().firstValue("x-should-retry")).contains("false");
    }

    @Test
    void aSnapshotWithdrawnBeforeTheDispatchCheckIsRefusedWithoutTheRouterHook() throws Exception {
        // Without the router-level hook nothing answers earlier, so the dispatch-time check itself meets the
        // missing snapshot. It must refuse the request as unavailable, never fail with a null pointer error.
        var outcome = exercise((a, b) -> a.withdrawSnapshot().run(), false, false);
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(503);
        assertThat(outcome.body()).contains("unavailable").doesNotContain("internal_error");
    }

    @Test
    void revokingTheCallersOwnTokenStillFencesARequestWithoutTheRouterHook() throws Exception {
        // Control: without the router hook the caller's own revocation must still fence the in-flight request.
        var outcome = exercise(
                (a, b) -> b.stores().require(ApiTokenStore.class).revoke("caller", a.owner, false, a.now + 1),
                false,
                false);
        // Without the router hook no outcome marker exists, so the refusal is the ordinary authentication error
        // raised by the recheck that observes the revoked token. The upstream had already run, and it is not
        // called again.
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(401);
        assertThat(outcome.body())
                .contains("\"type\":\"authentication_error\"", "\"code\":\"invalid_api_key\"")
                .doesNotContain("\"ok\"");
        assertThat(outcome.headers().firstValue("x-should-retry")).isEmpty();
    }

    @Test
    void anotherMembersRoleChangeDoesNotFenceAnUnrelatedDelegatedRequest() throws Exception {
        var outcome = exercise((a, b) -> switchRole(b, a.team, a.other, "viewer", "developer"));
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(200);
        assertThat(outcome.body()).contains("\"ok\"").doesNotContain("policy_changed");
    }

    @Test
    void anotherMembersRoleChangeBeforeTheRequestDoesNotRefuseIt() throws Exception {
        // A request that arrives after an unrelated change was published is served like any other.
        var outcome = exercise((a, b) -> switchRole(b, a.team, a.other, "viewer", "developer"), true);
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(200);
        assertThat(outcome.body()).contains("\"ok\"");
    }

    @Test
    void revokingTheCallersOwnTokenBeforeTheRequestStillRefusesIt() throws Exception {
        // Control: the caller's own revocation, published before the request, must still refuse it.
        var outcome = exercise(
                (a, b) -> b.stores().require(ApiTokenStore.class).revoke("caller", a.owner, false, a.now + 1), true);
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(401);
    }

    @Test
    void revokingTheCallersOwnTokenStillFencesTheInFlightRequest() throws Exception {
        // Control for the narrow fix: a change to the caller's own credential must keep the fence.
        var outcome =
                exercise((a, b) -> b.stores().require(ApiTokenStore.class).revoke("caller", a.owner, false, a.now + 1));
        assertFenced(outcome);
    }

    @Test
    void theCallersOwnMembershipChangeStillFencesTheInFlightRequest() throws Exception {
        var outcome = exercise((a, b) -> removeMember(b, a.team, a.owner));
        assertFenced(outcome);
    }

    @Test
    void aModelRouteChangeStillFencesTheInFlightRequest() throws Exception {
        // Routing can change what any caller reaches, so it is never confined to other subjects.
        var outcome = exercise((a, b) -> b.stores()
                .require(LlmRegistry.class)
                .replaceFallbacks(
                        a.team,
                        "model",
                        new LlmRegistry.Fallbacks(
                                // The model's routing policy is still at version 0.
                                0,
                                List.of(),
                                LlmRegistry.RoutingStrategy.FAILOVER,
                                1,
                                LlmRetryPolicy.DEFAULT,
                                new LlmHealthPolicy(1, 10_000))));
        assertFenced(outcome);
    }

    @Test
    void losingAndRegainingTheCallersOwnMembershipStillFencesTheInFlightRequest() throws Exception {
        // ABA on the caller itself: the records at the start and the end are equal, but authority was lost
        // in between, so the request must not be treated as uninterrupted.
        var outcome = exercise((a, b) -> {
            removeMember(b, a.team, a.owner);
            a.publish.now();
            b.stores().require(IdentityStore.class).addTeamMembers(a.team, List.of(new MemberSeed(a.owner, "viewer")));
        });
        assertFenced(outcome);
    }

    @Test
    void anotherMembersRoleChangedAndRevertedDoesNotFenceTheRequest() throws Exception {
        // ABA confined to another subject: never this caller's authority, so the request continues.
        var outcome = exercise((a, b) -> {
            switchRole(b, a.team, a.other, "viewer", "developer");
            a.publish.now();
            switchRole(b, a.team, a.other, "developer", "viewer");
        });
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(200);
    }

    /** Reloads the serving replica's snapshot and publishes it the way the gateway does. */
    private static void publish(
            JdbcLlmCompositeSnapshotLoader loader, AtomicReference<JdbcLlmCompositeSnapshotLoader.Snapshot> current)
            throws Exception {
        var previous = current.get();
        var reloaded = loader.load();
        JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(previous, reloaded);
        current.set(reloaded);
    }

    /**
     * Every change that is not confined to user records can alter what any caller may do, so each one must
     * fence an in-flight request even though the caller's own record is untouched.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("changesThatAreNotConfinedToOtherSubjects")
    void aChangeOutsideUserRecordsStillFencesTheInFlightRequest(String name, Change change) throws Exception {
        var outcome = exercise(change);
        assertFenced(outcome);
    }

    static Stream<Arguments> changesThatAreNotConfinedToOtherSubjects() {
        // Only the price exists already (the fixture wrote it at version 0, so it is now at version 1). Every
        // other policy is created here for the first time and therefore takes version 0.
        var price = new LlmSpendStore.Price(
                LlmSpendStore.Currency.USD, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.TEN, null);
        var memberBudget = new LlmSpendStore.ScopedBudget(
                0, LlmSpendStore.Currency.USD, BigDecimal.TEN, LlmSpendStore.Enforcement.BLOCK, List.of());
        return Stream.of(
                Arguments.arguments("price", (Change) (a, b) -> b.stores()
                        .require(LlmUsageStore.class)
                        .spend()
                        .replacePricing("provider", "upstream", 1, price)),
                Arguments.arguments("team budget", (Change) (a, b) -> b.stores()
                        .require(LlmUsageStore.class)
                        .spend()
                        .replaceBudget(
                                a.team, new LlmSpendStore.Budget(0, LlmSpendStore.Currency.USD, BigDecimal.TEN))),
                Arguments.arguments("member budget", (Change) (a, b) -> b.stores()
                        .require(LlmUsageStore.class)
                        .spend()
                        .replaceScopedBudget(a.team, LlmSpendStore.Scope.MEMBER, a.team, memberBudget)),
                Arguments.arguments("quota", (Change) (a, b) -> b.stores()
                        .require(LlmQuotaStore.class)
                        .replace(
                                a.team,
                                LlmQuotaStore.Scope.CALLER,
                                "caller",
                                0,
                                new LlmQuotaStore.Limits(null, 1L, null, null))),
                Arguments.arguments("new token of the caller", (Change) (a, b) -> b.stores()
                        .require(LlmCallerStore.class)
                        .issue(
                                new ApiTokenRecord(
                                        "second",
                                        a.owner,
                                        "second",
                                        Set.of("llm.invoke"),
                                        Set.of(a.team),
                                        false,
                                        a.now,
                                        a.now + 3600,
                                        null),
                                Set.of("model"))),
                Arguments.arguments("existing session revoked", (Change)
                        (a, b) -> b.stores().require(SessionTokenStore.class).revoke(a.session, a.other, a.now + 1)),
                Arguments.arguments("plugin runtime", (Change) (a, b) -> b.stores()
                        .require(icu.funkye.clever.plugins.PluginRuntimeStore.class)
                        .setGloballyEnabled(true, "test")));
    }

    private static void assertFenced(HttpResponse<String> outcome) {
        assertThat(outcome.statusCode()).as(outcome.body()).isEqualTo(409);
        assertThat(outcome.body()).contains("\"code\":\"policy_changed\"", "\"outcome\":\"unknown\"");
    }

    private static void removeMember(JdbcStorageBackend replica, String team, String user) throws Exception {
        replica.stores().require(IdentityStore.class).removeTeamMember(team, user);
    }

    private static void switchRole(JdbcStorageBackend replica, String team, String user, String from, String to)
            throws Exception {
        replica.stores().require(IdentityStore.class).replaceTeamMemberRole(team, user, from, to);
    }

    /** What the in-flight step may need about the fixture. */
    private record Fixture(
            String team,
            String owner,
            String other,
            String session,
            long now,
            Publish publish,
            Runnable withdrawSnapshot) {}

    /** Publishes the serving replica's current snapshot between two writes. */
    @FunctionalInterface
    private interface Publish {
        void now() throws Exception;
    }

    /** A change replica B makes while the delegated request is held at the upstream. */
    @FunctionalInterface
    private interface Change {
        void apply(Fixture a, JdbcStorageBackend replicaB) throws Exception;
    }

    private static HttpResponse<String> exercise(Change change) throws Exception {
        return exercise(change, false, true);
    }

    /**
     * {@code beforeRequest} applies the change and publishes it BEFORE the request is sent, which is what a
     * gateway sees when the change lands between two requests rather than during one.
     */
    private static HttpResponse<String> exercise(Change change, boolean beforeRequest) throws Exception {
        return exercise(change, beforeRequest, true);
    }

    /**
     * {@code routerHook} mirrors production wiring: the router-level LLM snapshot hook is installed only when
     * plugins are installed, so a deployment without plugins serves LLM requests without it.
     */
    private static HttpResponse<String> exercise(Change change, boolean beforeRequest, boolean routerHook)
            throws Exception {
        String url = "jdbc:h2:mem:llm-role-436-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-role-436-signing-key"));
        var entered = new AtomicReference<>(new CountDownLatch(1));
        var release = new AtomicReference<>(new CountDownLatch(1));
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                calls.incrementAndGet();
                entered.get().countDown();
                try {
                    if (!release.get().await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(e);
                }
                byte[] body = COMPLETION.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        var withdrawn = new AtomicReference<>(false);
        try (var replicaA = new JdbcStorageBackend(config(url), cipher);
                var replicaB = new JdbcStorageBackend(config(url), cipher);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var stores = replicaA.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities
                    .createUser("owner", null, null, "hash", false, List.of())
                    .id();
            var other = identities
                    .createUser("other", null, null, "hash", false, List.of())
                    .id();
            String team = identities
                    .createTeam(
                            "team",
                            "",
                            owner,
                            List.of(new MemberSeed(owner, "viewer"), new MemberSeed(other, "viewer")))
                    .id();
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
            stores.require(LlmUsageStore.class)
                    .spend()
                    .replacePricing(
                            "provider",
                            "upstream",
                            0,
                            new LlmSpendStore.Price(
                                    LlmSpendStore.Currency.USD,
                                    BigDecimal.ONE,
                                    null,
                                    BigDecimal.ONE,
                                    BigDecimal.ONE,
                                    null));
            long now = Instant.now().getEpochSecond();
            var session = new SessionTokenService(stores.require(SessionTokenStore.class))
                    .issue(jwt, other, null, 0, now, now + 3600);
            var token = new ApiTokenRecord(
                    "caller", owner, "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            String bearer = jwt.issueApiToken(token);

            var loaderA = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var loaderB = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(replicaB.stores());
            var currentA = new AtomicReference<>(loaderA.load());
            assertThat(currentA.get().sameData(loaderB.load())).isTrue();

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
                    var async = new LlmAsyncUsageStore(durable, queue, prices);
                    var adapter = new OpenAiChatAdapter(
                            transport,
                            java.time.Duration.ofSeconds(10),
                            65536,
                            65536,
                            icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                            async)) {
                java.util.function.Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> supplied =
                        () -> withdrawn.get() ? null : currentA.get();
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        supplied,
                        async);
                var router = new icu.funkye.clever.routing.Router();
                if (routerHook)
                    LlmHttpPluginSnapshot.configure(
                            router, icu.funkye.clever.plugins.PluginPipeline.disabled(), supplied);
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    var fixture = new Fixture(
                            team,
                            owner,
                            other,
                            session.record().jti(),
                            now,
                            () -> publish(loaderA, currentA),
                            () -> withdrawn.set(true));
                    if (beforeRequest) {
                        change.apply(fixture, replicaB);
                        publish(loaderA, currentA);
                    }

                    if (beforeRequest) {
                        // The change is already published: the request either proceeds to the upstream or is
                        // refused before it. A refusal must not reach the upstream at all.
                        // The request is sent on another thread so that the upstream can be released once reached.
                        var arriving = workers.submit(() -> gateway.post(CHAT, bearer, BODY));
                        if (entered.get().await(10, TimeUnit.SECONDS))
                            release.get().countDown();
                        return arriving.get(10, TimeUnit.SECONDS);
                    }

                    // The delegated request is in flight at the upstream of replica A.
                    var inFlight = workers.submit(() -> gateway.post(CHAT, bearer, BODY));
                    assertThat(entered.get().await(10, TimeUnit.SECONDS)).isTrue();

                    // Replica B writes through the peer store. A change may publish an intermediate snapshot,
                    // which is how a change-and-revert is made visible to the serving replica in between.
                    change.apply(fixture, replicaB);

                    // The serving replica A observes the change before the upstream is released. A withdrawn
                    // snapshot is deliberately not republished: the request must meet its absence.
                    if (!withdrawn.get()) publish(loaderA, currentA);

                    release.get().countDown();
                    var response = inFlight.get(10, TimeUnit.SECONDS);
                    assertThat(calls).hasValue(1);
                    return response;
                }
            }
        } finally {
            release.get().countDown();
            upstream.stop(0);
        }
    }

    private static CleverConfig config(String url) throws Exception {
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
