package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.ApacheRemoteMediaClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercise both accounting modes with the TLS image fixture in ApacheRemoteMediaClientTest. */
public final class LlmMediaAccountRefreshScenario {
    private LlmMediaAccountRefreshScenario() {}

    public static CleverConfig h2() throws Exception {
        return LlmSnapshotCallerTest.config("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
    }

    public static void verify(
            CleverConfig config,
            boolean database,
            ApacheRemoteMediaClient images,
            String alias,
            String mediaRequest,
            AtomicReference<Runnable> beforeBody)
            throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 18);
        String pool = "pool-" + suffix;
        String model = "model-" + suffix;
        var calls = Collections.synchronizedList(new ArrayList<String>());
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/responses", exchange -> {
            try (exchange) {
                var auth = exchange.getRequestHeaders().getFirst("Authorization");
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                calls.add(auth + (request.contains("data:image/png") ? " image" : " text"));
                boolean throttle = auth.equals("Bearer primary");
                String body = throttle
                        ? "{\"error\":{\"code\":\"rate_limit_exceeded\"}}"
                        : """
                        {"id":"resp_fixture","object":"response","created_at":1,"model":"fixture","status":"completed",
                         "output":[{"type":"message","id":"msg_fixture","status":"completed","role":"assistant",
                            "content":[{"type":"output_text","text":"Seen"}]}],
                         "usage":{"input_tokens":3,"output_tokens":2,"total_tokens":5}}
                        """;
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                if (throttle) exchange.getResponseHeaders().set("Retry-After", "60");
                exchange.sendResponseHeaders(throttle ? 429 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        provider.start();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-media-refresh-signing-key"));
        try (var backend = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner-" + suffix, null, null, "hash", true, List.of());
            var team = identities
                    .createTeam("team-" + suffix, "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            pool,
                            LlmRegistry.PLATFORM,
                            pool,
                            "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "primary");
            registry.createModel(new LlmRegistry.Model(
                    model, LlmRegistry.PLATFORM, alias, pool, "fixture", true, 0, LlmRegistry.Capability.RESPONSES));
            registry.grantModel(model, team);
            var accounts = stores.require(LlmProviderAccountStore.class);
            var secondary = accounts.replaceSecondary(pool, 0, 0, true, true, "backup")
                    .accounts()
                    .getLast()
                    .id();
            var now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller-" + suffix,
                    "bootstrap",
                    "caller-" + suffix,
                    Set.of("llm.invoke"),
                    Set.of(team),
                    true,
                    now,
                    now + 3600,
                    null);
            var grants = stores.require(LlmCallerStore.class);
            grants.issue(token, Set.of(registry.models(team, "", 10).getFirst().id()));
            var auth = new AuthService(
                    LlmSnapshotCallerTest.bootstrapConfig(),
                    jwt,
                    stores.require(ApiTokenStore.class),
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var spend = durable.spend();
            spend.replacePricing(
                    pool,
                    "fixture",
                    0,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            spend.replaceBudget(team, new LlmSpendStore.Budget(0, LlmSpendStore.Currency.USD, BigDecimal.valueOf(2)));
            var snapshot =
                    JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores).load();
            var metrics = PlatformRuntimeMetrics.disabled();
            HttpResponse<String> result;
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var usage = database
                            ? LlmAsyncUsageStore.database(durable, queue, prices)
                            : new LlmAsyncUsageStore(durable, queue, prices);
                    var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                    var adapter =
                            new OpenAiChatAdapter(transport, Duration.ofSeconds(15), 65536, 65536, metrics, usage)) {
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        grants,
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        accounts,
                        () -> snapshot,
                        usage);
                var router = new Router();
                new OpenAiApi(
                                access,
                                adapter,
                                65536,
                                65536,
                                cipher,
                                TelemetryTracer.disabled(),
                                new LlmChatGuardrails(),
                                images)
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router);
                        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    var entered = new CountDownLatch(1);
                    var release = new CountDownLatch(1);
                    beforeBody.set(() -> {
                        entered.countDown();
                        try {
                            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Download gate");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    });
                    var bearer = jwt.issueApiToken(token);
                    var pending = executor.submit(() -> gateway.post("/v1/responses", bearer, mediaRequest));
                    try {
                        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThat(calls).isEmpty();
                        var text = gateway.post(
                                "/v1/responses", bearer, "{\"model\":\"" + alias + "\",\"input\":\"text\"}");
                        assertThat(text.statusCode()).as(text.body()).isEqualTo(200);
                    } finally {
                        release.countDown();
                    }
                    result = pending.get(10, TimeUnit.SECONDS);
                }
            }
            var attempts = durable.diagnostics(
                    team, result.headers().firstValue("x-clever-request-id").orElseThrow());
            assertThat(result.statusCode())
                    .as("%s, calls=%s, ledger=%s", result.body(), calls, attempts)
                    .isEqualTo(200);
            assertThat(calls).containsExactly("Bearer primary text", "Bearer backup text", "Bearer backup image");
            assertThat(attempts).extracting(LlmUsageStore.Attempt::ordinal).containsExactly(1, 2);
            assertThat(attempts).extracting(LlmUsageStore.Attempt::accountId).containsExactly(pool, secondary);
            assertThat(attempts)
                    .extracting(LlmUsageStore.Attempt::outcome)
                    .containsExactly("UPSTREAM_ERROR", "SUCCESS");
            assertThat(attempts).extracting(LlmUsageStore.Attempt::totalTokens).containsExactly(null, 5L);
            assertThat(durable.aggregate(team, null, null).pending()).isZero();
            // Only the successful text and image calls should be billed, five tokens each.
            var totals = spend.budget(team).totals();
            assertThat(totals.held()).isZero();
            assertThat(totals.uncertain()).isZero();
            assertThat(totals.estimated()).isEqualByComparingTo("0.000010");
        } finally {
            provider.stop(0);
        }
    }
}
