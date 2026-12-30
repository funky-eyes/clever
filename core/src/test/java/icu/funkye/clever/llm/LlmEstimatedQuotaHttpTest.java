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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LlmEstimatedQuotaHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String PROMPT =
            """
        {"model":"chat","messages":[{"role":"user","content":"hello"}]}
        """;

    private static final String STREAM_PROMPT =
            """
            {"model":"chat","stream":true,"n":2,"stream_options":{"include_usage":true},
             "messages":[{"role":"user","content":"hello"}]}
            """;

    enum Reply {
        JSON,
        STREAM,
        PARTIAL;

        byte[] stream() {
            String template =
                    """
                    data: {"id":"s","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[%s]}

                    """;
            String text = template.formatted(
                    """
                    {"index":0,"delta":{"content":"word"},"finish_reason":null},{"index":1,"delta":{"content":"paid"},"finish_reason":null}""");
            String finish = "{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}";
            if (this != PARTIAL) finish += ",{\"index\":1,\"delta\":{},\"finish_reason\":\"stop\"}";
            return (text + template.formatted(finish) + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "memory,false,JSON", "memory,true,JSON", "database,false,JSON", "database,true,JSON",
        "memory,false,STREAM", "memory,true,STREAM", "database,false,STREAM", "database,true,STREAM",
        "memory,false,PARTIAL", "memory,true,PARTIAL", "database,false,PARTIAL", "database,true,PARTIAL"
    })
    void onlyTheEstimateCanBeExcludedFromTheNextAdmission(String mode, boolean exclude, Reply reply) throws Exception {
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> {
            try (exchange) {
                var request = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                boolean stream = request.path("stream").asBoolean(false);
                String usage = calls.incrementAndGet() == 1
                        ? ""
                        : ",\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1,\"total_tokens\":3}";
                byte[] body = stream
                        ? reply.stream()
                        : """
                        {"id":"chat-1","object":"chat.completion","created":1,"model":"gpt-4o",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]%s}
                        """
                                .formatted(usage)
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var config =
                LlmSnapshotCallerTest.config("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var timeout = Duration.ofSeconds(5);
        upstream.start();
        try (var backend = new JdbcStorageBackend(config, cipher);
                var transport = new ApacheLlmTransport(6, timeout);
                var exports = new LlmCloudUsageCapture(
                        transport, (JdbcLlmUsageStore) backend.stores().require(LlmUsageStore.class), true, true)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", true, List.of());
            String team =
                    identities.createTeam("team", "", owner.id(), List.of()).id();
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
                    "synthetic");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "gpt-4o", true, 0));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            var callers = stores.require(LlmCallerStore.class);
            callers.issue(token, Set.of("model"));
            stores.require(LlmQuotaStore.class)
                    .replace(
                            team,
                            LlmQuotaStore.Scope.CALLER,
                            token.jti(),
                            0,
                            new LlmQuotaStore.Limits(4L, 1L, null, 1L));
            var snapshot =
                    JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores).load();
            var jwt = new LocalJwtService(Optional.of("test-only-estimate-key-longer-than-32"));
            var auth = new AuthService(
                    config,
                    jwt,
                    stores.require(ApiTokenStore.class),
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var metrics = PlatformRuntimeMetrics.disabled();
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var settings = Map.of(
                    "CLEVER_LLM_ACCOUNTING_MODE",
                    mode,
                    "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE",
                    Boolean.toString(exclude));
            var bearer = jwt.issueApiToken(token);
            var firstSettled = new CountDownLatch(1);
            durable.observeSettledUsage(ignored -> firstSettled.countDown());
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var store = LlmAsyncUsageStore.fromSettings(durable, queue, prices, config, metrics, settings);
                    var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536, metrics, store)) {
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        callers,
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        () -> snapshot,
                        store);
                var router = new Router();
                LlmHttpPluginSnapshot.configure(
                        router, icu.funkye.clever.plugins.PluginPipeline.disabled(), () -> snapshot);
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    assertThat(gateway.post(CHAT, "not-a-token", PROMPT).statusCode())
                            .isEqualTo(401);
                    assertThat(calls).hasValue(0);
                    var first = gateway.post(CHAT, bearer, reply == Reply.JSON ? PROMPT : STREAM_PROMPT);
                    assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
                    assertThat(first.body()).doesNotContain("total_tokens");
                    switch (reply) {
                        case JSON -> assertThat(first.body()).contains("ok");
                        case STREAM ->
                            assertThat(first.body())
                                    .contains("word", "paid", "[DONE]")
                                    .doesNotContain("error");
                        case PARTIAL ->
                            assertThat(first.body())
                                    .contains("word", "paid", "upstream_error")
                                    .doesNotContain("[DONE]");
                    }
                    // Netty may flush the last chunk before the attempt releases its concurrency slot.
                    assertThat(firstSettled.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(first.headers().firstValue("x-ratelimit-remaining-requests"))
                            .contains("3");
                    if (exclude) {
                        var reported = gateway.post(CHAT, bearer, PROMPT);
                        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(200);
                        assertThat(reported.body()).contains("\"total_tokens\":3");
                    }
                    var denied = gateway.post(CHAT, bearer, PROMPT);
                    assertThat(denied.statusCode()).as(denied.body()).isEqualTo(429);
                    assertThat(denied.body()).contains("quota_exceeded");
                    assertThat(denied.headers().firstValue("x-ratelimit-scope")).contains("daily_tokens");
                    assertThat(calls).hasValue(exclude ? 2 : 1);
                }
            }
            var totals = durable.aggregate(team, token.jti(), "model");
            assertThat(totals.estimates().successful()).isEqualTo(reply == Reply.PARTIAL ? 0 : 1);
            assertThat(totals.incomplete()).isEqualTo(reply == Reply.PARTIAL ? 1 : 0);
            assertThat(totals.estimates().total()).isPositive();
            assertThat(totals.reported()).isEqualTo(exclude ? 1 : 0);
            var exported = exports.finish(exclude ? 2 : 1);
            assertThat(exported.toString())
                    .doesNotContain("hello", "synthetic", "word", "paid", team, owner.id(), bearer);
            String state = reply == Reply.PARTIAL ? "estimated_incomplete" : "estimated";
            assertThat(exported)
                    .filteredOn(line -> state.equals(line.path("usage_state").asText()))
                    .singleElement()
                    .satisfies(estimate -> {
                        assertThat(estimate.has("total_tokens")).isFalse();
                        assertThat(estimate.path("stream").asBoolean()).isEqualTo(reply != Reply.JSON);
                        if (reply != Reply.JSON)
                            assertThat(estimate.get("estimated_output_tokens").longValue())
                                    .isEqualTo(2);
                        assertThat(estimate.get("estimated_total_tokens").longValue())
                                .isEqualTo(totals.estimates().total().longValueExact());
                    });
            if (exclude) {
                assertThat(exported)
                        .filteredOn(line -> "provider_reported"
                                .equals(line.path("usage_state").asText()))
                        .singleElement()
                        .satisfies(reported -> {
                            assertThat(reported.get("total_tokens").longValue()).isEqualTo(3);
                            assertThat(reported.has("estimated_total_tokens")).isFalse();
                        });
            }
        } finally {
            upstream.stop(0);
        }
    }
}
