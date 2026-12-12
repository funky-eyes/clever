package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LlmDatabaseAccountingHttpTest {
    @Test
    void warmSnapshotCannotOverrideCommittedUsageOrBypassUnavailableDatabase() throws Exception {
        var config =
                LlmSnapshotCallerTest.config("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-accounting-signing-key"));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                boolean streaming = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                        .contains("\"stream\":true");
                byte[] response = (streaming
                                ? """
                        data: {"id":"one","object":"chat.completion.chunk","created":1,"model":"upstream","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":null}]}

                        data: {"id":"one","object":"chat.completion.chunk","created":1,"model":"upstream","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                        data: {"id":"one","object":"chat.completion.chunk","created":1,"model":"upstream","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}

                        data: [DONE]

                        """
                                : """
                        {"id":"one","object":"chat.completion","created":1,"model":"upstream","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
                        """)
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        upstream.start();
        try (var writer = new JdbcStorageBackend(config, cipher);
                var gatewayDb = new JdbcStorageBackend(config, cipher)) {
            var stores = writer.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider",
                            team,
                            "p",
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
            registry.createModel(model);
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", "bootstrap", "caller", Set.of("llm.invoke"), Set.of(team), true, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of(model.id()));
            var bearer = jwt.issueApiToken(token);
            var snapshot =
                    JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores).load();
            // The already loaded snapshot has no quota configured.
            var quotas = stores.require(LlmQuotaStore.class);
            quotas.replace(
                    team, LlmQuotaStore.Scope.CALLER, token.jti(), 0, new LlmQuotaStore.Limits(null, null, null, 5L));
            var durable = (JdbcLlmUsageStore) gatewayDb.stores().require(LlmUsageStore.class);
            var metrics = PlatformRuntimeMetrics.disabled();
            var auth = new AuthService(
                    LlmSnapshotCallerTest.bootstrapConfig(),
                    jwt,
                    stores.require(ApiTokenStore.class),
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            try (var queue = new LlmUsageWriteQueue(metrics);
                    var prices = new LlmPriceSnapshot(durable);
                    var usage = LlmAsyncUsageStore.configured(
                            durable, queue, prices, Map.of("CLEVER_LLM_ACCOUNTING_MODE", "database"), "db", metrics);
                    var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                    var adapter =
                            new OpenAiChatAdapter(transport, Duration.ofSeconds(5), 65536, 65536, metrics, usage)) {
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        () -> snapshot,
                        usage);
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String chat =
                            """
                            {"model":"chat","messages":[{"role":"user","content":"hello"}]}
                            """;
                    var ok = gateway.post("/v1/chat/completions", bearer, chat);
                    assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
                    assertThat(stores.require(LlmUsageStore.class)
                                    .aggregate(team, token.jti(), model.id())
                                    .total())
                            .isEqualByComparingTo("5");
                    var denied = gateway.post("/v1/chat/completions", bearer, chat);
                    assertThat(denied.statusCode()).as(denied.body()).isEqualTo(429);
                    assertThat(denied.body()).contains("quota_exceeded");
                    assertThat(calls).hasValue(1);
                    quotas.replace(
                            team,
                            LlmQuotaStore.Scope.CALLER,
                            token.jti(),
                            1,
                            new LlmQuotaStore.Limits(null, null, null, 10L));
                    String stream =
                            """
                            {"model":"chat","messages":[{"role":"user","content":"hello"}],"stream":true,"stream_options":{"include_usage":true}}
                            """;
                    var streamed = gateway.post("/v1/chat/completions", bearer, stream);
                    assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
                    assertThat(streamed.body()).contains("[DONE]");
                    var ledger = stores.require(LlmUsageStore.class);
                    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                    while (System.nanoTime() < deadline
                            && ledger.aggregate(team, token.jti(), model.id())
                                            .total()
                                            .longValue()
                                    != 10) {
                        Thread.sleep(10);
                    }
                    assertThat(ledger.aggregate(team, token.jti(), model.id()).total())
                            .isEqualByComparingTo("10");
                    assertThat(gateway.post("/v1/chat/completions", bearer, chat)
                                    .statusCode())
                            .isEqualTo(429);
                    assertThat(calls).hasValue(2);
                    gatewayDb.close();
                    var failed = gateway.post("/v1/chat/completions", bearer, chat);
                    assertThat(failed.statusCode()).as(failed.body()).isEqualTo(503);
                    assertThat(failed.body()).contains("budget_unverified");
                    assertThat(calls).hasValue(2);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }
}
