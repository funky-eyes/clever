package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Issue #436 boundary regression: a brand-new interactive administrator session issued by one
 * replica must not fence an unrelated in-flight LLM request that is authenticated with a
 * pre-existing human-delegated, team-scoped API token.
 *
 * <p>This uses one shared in-memory H2 database with two {@link JdbcStorageBackend} instances as
 * the two replicas and a single Netty test server. Snapshot refresh is manual: the test reloads and
 * publishes the serving replica's snapshot itself (there is no background refresh thread), so the
 * test proves that a replica which HAS seen the unrelated new session still does not fence the
 * in-flight request and that the LLM policy generation is unchanged. The revocation case is the
 * mirror image: the token is revoked through the peer replica's store and observed by the serving
 * replica, which still yields the explicit unknown-outcome 409 with no retry. It also proves
 * exactly-once usage settlement for each upstream hit. Deterministic latches, bounded waits, no
 * sleeps.
 */
class LlmSessionLoginReplicaIsolationTest {

    private static final String BODY = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    private static final String COMPLETION =
            "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"upstream\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}";

    @Test
    void unrelatedAdminLoginOnPeerReplicaNeverFencesDelegatedTokenButRevocationDoes() throws Exception {
        String url = "jdbc:h2:mem:llm-replica-436-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-replica-436-signing-key"));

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

        try (var replicaA = new JdbcStorageBackend(config(url), cipher);
                var replicaB = new JdbcStorageBackend(config(url), cipher);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var stores = replicaA.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            // The delegated caller is a non-admin member; the new login is an unrelated platform admin.
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var admin = identities.createUser("admin", null, null, "hash", true, List.of());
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
            var spend = stores.require(LlmUsageStore.class).spend();
            spend.replacePricing(
                    "provider",
                    "upstream",
                    0,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE, null));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var tokenBearer = jwt.issueApiToken(token);

            // Replica A serves the delegated requests; replica B serves the unrelated admin login.
            var loaderA = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var loaderB = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(replicaB.stores());
            var currentA = new AtomicReference<>(loaderA.load());
            var currentB = new AtomicReference<>(loaderB.load());
            assertThat(currentA.get().sameData(currentB.get()))
                    .as("two replicas over one database observe identical snapshot data")
                    .isTrue();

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
                        currentA::get,
                        async);
                try (var adapter = new OpenAiChatAdapter(
                                transport,
                                java.time.Duration.ofSeconds(10),
                                65536,
                                65536,
                                icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                                async);
                        var gateway = openGateway(access, adapter, currentA::get)) {

                    // (a) Start the delegated request on replica A and hold it at the upstream.
                    var inFlight = workers.submit(() -> gateway.post("/v1/chat/completions", tokenBearer, BODY));
                    assertThat(entered.get().await(10, TimeUnit.SECONDS)).isTrue();

                    // (b) Replica B issues the new interactive administrator session (unrelated to the delegated
                    // token).
                    var sessionsB = new SessionTokenService(replicaB.stores().require(SessionTokenStore.class));
                    var issued = sessionsB.issue(jwt, admin.id(), null, admin.version(), now + 1, now + 3600);

                    // (c) BEFORE releasing the upstream, the serving replica A reloads and publishes the new session.
                    var previousA = currentA.get();
                    var reloadedA = loaderA.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(previousA, reloadedA);
                    assertThat(reloadedA.sameData(previousA))
                            .as("a new session is new data")
                            .isFalse();
                    assertThat(reloadedA
                                    .authentication()
                                    .authenticate(sessionClaims(admin.id(), issued.record()), now + 1, false)
                                    .subject())
                            .as("the serving replica A's reloaded snapshot contains the new administrator session")
                            .isEqualTo(admin.id());
                    assertThat(reloadedA.samePolicyGeneration(previousA))
                            .as("an unrelated new session must NOT rotate the LLM policy generation")
                            .isTrue();
                    currentA.set(reloadedA);

                    // (d) Release the upstream: the in-flight request completes 200 with no policy_changed.
                    release.get().countDown();
                    var reply = inFlight.get(15, TimeUnit.SECONDS);
                    assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
                    assertThat(reply.body()).contains("\"ok\"").doesNotContain("policy_changed");
                    assertThat(calls)
                            .as("exactly one upstream call for the in-flight request")
                            .hasValue(1);

                    // (e) Requests straddling another session publication both succeed, A reloaded in between.
                    entered.set(new CountDownLatch(1));
                    release.set(new CountDownLatch(1));
                    var straddling = workers.submit(() -> gateway.post("/v1/chat/completions", tokenBearer, BODY));
                    assertThat(entered.get().await(10, TimeUnit.SECONDS)).isTrue();
                    sessionsB.issue(jwt, admin.id(), null, admin.version(), now + 2, now + 3600);
                    var previousStraddle = currentA.get();
                    var reloadedStraddle = loaderA.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(previousStraddle, reloadedStraddle);
                    assertThat(reloadedStraddle.samePolicyGeneration(previousStraddle))
                            .as("a second unrelated session must NOT rotate the LLM policy generation")
                            .isTrue();
                    currentA.set(reloadedStraddle);
                    release.get().countDown();
                    var startedBefore = straddling.get(15, TimeUnit.SECONDS);
                    assertThat(startedBefore.statusCode())
                            .as(startedBefore.body())
                            .isEqualTo(200);
                    var startedAfter = gateway.post("/v1/chat/completions", tokenBearer, BODY);
                    assertThat(startedAfter.statusCode())
                            .as(startedAfter.body())
                            .isEqualTo(200);
                    assertThat(calls)
                            .as("both straddling requests reach the upstream exactly once")
                            .hasValue(3);

                    // (f) Revocation is issued on replica B and observed by replica A while a request is held.
                    entered.set(new CountDownLatch(1));
                    release.set(new CountDownLatch(1));
                    var duringRevoke = workers.submit(() -> gateway.post("/v1/chat/completions", tokenBearer, BODY));
                    assertThat(entered.get().await(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(replicaB.stores()
                                    .require(ApiTokenStore.class)
                                    .revoke(token.jti(), owner.id(), false, now + 1))
                            .isTrue();
                    var revokedA = loaderA.load();
                    JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(currentA.get(), revokedA);
                    assertThatThrownBy(
                                    () -> revokedA.authentication().apiToken(jwt.verify(tokenBearer), now + 1, false))
                            .as("the serving replica A's reloaded snapshot no longer authorizes the revoked token")
                            .isInstanceOf(AuthenticationException.class);
                    currentA.set(revokedA);
                    release.get().countDown();
                    var uncertain = duringRevoke.get(15, TimeUnit.SECONDS);
                    assertThat(uncertain.statusCode()).as(uncertain.body()).isEqualTo(409);
                    assertThat(uncertain.body())
                            .contains("\"code\":\"policy_changed\"", "\"outcome\":\"unknown\"", "\"retryable\":false");
                    assertThat(uncertain.headers().firstValue("x-should-retry")).contains("false");
                    assertThat(uncertain.headers().firstValue("cache-control")).contains("no-store");
                    assertThat(calls)
                            .as("the revoked in-flight request is never retried")
                            .hasValue(4);

                    // (g) The next request after revocation is refused 401 with zero additional upstream calls.
                    var denied = gateway.post("/v1/chat/completions", tokenBearer, BODY);
                    assertThat(denied.statusCode()).isEqualTo(401);
                    assertThat(calls)
                            .as("post-revocation refusal must not reach the upstream")
                            .hasValue(4);
                }
            }

            // Exactly-once usage settlement: four upstream hits, four settled rows, no pending holds.
            var aggregate = durable.aggregate(team, token.jti(), "model");
            assertThat(aggregate.succeeded())
                    .as("successful usages equals the number of upstream hits")
                    .isEqualTo(4);
            assertThat(aggregate.attempts()).isEqualTo(4);
            assertThat(aggregate.pending())
                    .as("no pending hold survives settlement")
                    .isZero();
            // The configured price is USD input=1, cachedInput=1(default), output=1 per million tokens;
            // each fixed completion reports 5 input and 3 output tokens (cached 0). Estimated charge
            // per request = 1*5 + 1*0 + 1*3 = 8, moved 6 places left => 0.000008; four requests => 0.000032.
            var perRequest = new BigDecimal("0.000008");
            var expectedTotal = new BigDecimal("0.000032");
            try (var connection = java.sql.DriverManager.getConnection(url, "sa", "");
                    var statement = connection.prepareStatement(
                            "SELECT request_id, attempt_no, quote_state, estimated_amount FROM clever_llm_spend WHERE team_id=? ORDER BY request_id")) {
                statement.setString(1, team);
                try (var result = statement.executeQuery()) {
                    var requestIds = new java.util.HashSet<String>();
                    int attemptOne = 0;
                    int settled = 0;
                    int pending = 0;
                    var total = BigDecimal.ZERO;
                    while (result.next()) {
                        requestIds.add(result.getString(1));
                        if (result.getInt(2) == 1) attemptOne++;
                        String state = result.getString(3);
                        if ("estimated".equals(state)) {
                            settled++;
                            var amount = result.getBigDecimal(4);
                            assertThat(amount)
                                    .as("each settled row is charged the expected per-request amount")
                                    .isEqualByComparingTo(perRequest);
                            total = total.add(amount);
                        } else if ("pending".equals(state)) {
                            pending++;
                        }
                    }
                    assertThat(requestIds).as("four distinct request ids").hasSize(4);
                    assertThat(attemptOne).as("each row is attempt number 1").isEqualTo(4);
                    assertThat(settled).as("all four spend rows are settled").isEqualTo(4);
                    assertThat(pending).as("no pending spend rows").isZero();
                    assertThat(total).as("summed settled charge").isEqualByComparingTo(expectedTotal);
                }
            }
        } finally {
            release.get().countDown();
            upstream.stop(0);
        }
    }

    private static LocalJwtService.TokenClaims sessionClaims(String subject, SessionTokenRecord record) {
        return new LocalJwtService.TokenClaims(
                subject, record.jti(), "session", Set.of(), null, false, true, record.issuedAt(), record.expiresAt());
    }

    private static NettyHttp1TestServer openGateway(
            LlmCallerAccess access,
            OpenAiChatAdapter adapter,
            java.util.function.Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> snapshots)
            throws Exception {
        var router = new Router();
        LlmHttpPluginSnapshot.configure(router, icu.funkye.clever.plugins.PluginPipeline.disabled(), snapshots);
        new OpenAiApi(access, adapter, 65536).register(router);
        return new NettyHttp1TestServer(router);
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
