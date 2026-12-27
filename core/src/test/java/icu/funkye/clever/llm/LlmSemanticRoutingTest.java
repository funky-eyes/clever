package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmSemanticRouting.FailureMode.DEFAULT;
import static icu.funkye.clever.llm.LlmSemanticRouting.FailureMode.ERROR;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmSemanticRoutingTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int BYTE_LIMIT = 65536;

    @Test
    void strictlyValidatesConfigurationAndDoesNotPrintRoutingExamples() {
        var original = settings("embed", DEFAULT);
        assertThat(LlmSemanticRouting.Settings.parse(original.toJson())).isEqualTo(original);
        assertThat(original.toString()).doesNotContain("alpha");
        assertThat(original.examples().getFirst().toString()).doesNotContain("alpha");
        var invalid = List.of(
                original.toJson().put("threshold", "0.9"),
                original.toJson().put("threshold", 1.01),
                original.toJson().put("failure_mode", "ignore"),
                original.toJson().put("unexpected", "secret"));
        for (var value : invalid)
            assertThatThrownBy(() -> LlmSemanticRouting.Settings.parse(value))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid semantic routing settings.");
        assertThatThrownBy(() -> new LlmSemanticRouting.Example("a".repeat(513), "a"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiresExplicitBoundedSessionAffinitySettings() {
        var base = settings("embed", DEFAULT).toJson();
        assertThat(LlmSemanticRouting.Settings.parse(base).toJson()).isEqualTo(base);
        var input = base.deepCopy();
        var options = input.putObject("session_affinity");
        assertThat(LlmSemanticRouting.Settings.parse(input).toJson().path("session_affinity"))
                .isEqualTo(JSON.createObjectNode().put("enabled", false).put("ttl_seconds", 3600));
        options.put("enabled", true);
        var valid = LlmSemanticRouting.Settings.parse(input);
        var defaults = valid.toJson().path("session_affinity");
        assertThat(defaults.path("enabled").booleanValue()).isTrue();
        assertThat(defaults.path("ttl_seconds").longValue()).isEqualTo(3600);
        for (boolean enabled : List.of(false, true)) {
            for (int seconds : List.of(60, 604800)) {
                options.put("enabled", enabled).put("ttl_seconds", seconds);
                assertThat(LlmSemanticRouting.Settings.parse(input).toJson()).isEqualTo(input);
            }
        }
        for (String invalid : List.of(
                "false",
                "null",
                "[]",
                "{\"enabled\":null}",
                "{\"enabled\":1}",
                "{\"enabled\":\"true\"}",
                "{\"extra\":1}",
                "{\"ttl_seconds\":59}",
                "{\"ttl_seconds\":604801}",
                "{\"ttl_seconds\":9223372036854775808}",
                "{\"ttl_seconds\":60.0}",
                "{\"ttl_seconds\":null}",
                "{\"ttl_seconds\":true}",
                "{\"ttl_seconds\":\"60\"}")) {
            input.set("session_affinity", JSON.readTree(invalid));
            assertThatThrownBy(() -> LlmSemanticRouting.Settings.parse(input))
                    .as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void usesOnlyTheLatestEligibleUserText() {
        var history = (ObjectNode)
                JSON.readTree(
                        """
                {"messages":[{"role":"user","content":"old"},
                {"role":"user","content":[{"type":"text","text":"new"},{"type":"text","text":"query"}]},
                {"role":"assistant","content":"ignored"}]}
                """);
        assertThat(LlmSemanticRouting.latestUserText(history)).isEqualTo("new\nquery");
        assertThat(LlmSemanticRouting.latestUserText(request("x".repeat(1025)))).isNull();
        ((ObjectNode) history.path("messages").get(1))
                .putArray("content")
                .addObject()
                .put("type", "image_url");
        assertThat(LlmSemanticRouting.latestUserText(history)).isNull();
    }

    @Test
    void ranksWithAnInclusiveThresholdAndStableExampleOrderAndRejectsMalformedVectors() {
        var settings = settings("embed", DEFAULT);
        var routes = routes("team");
        assertThat(LlmSemanticRouting.rank(settings, routes, vectors(new int[][] {{1, 0}, {1, 0}, {1, 0}}))
                        .route())
                .isEqualTo(routes.getFirst());
        assertThat(LlmSemanticRouting.rank(settings, routes, vectors(new int[][] {{1, 0}, {0, 1}, {-1, 0}}))
                        .route())
                .isNull();
        assertThat(LlmSemanticRouting.rank(settings, routes, vectors(new int[][] {{1, 0}, {1}, {1, 0}})))
                .isNull();
        assertThat(LlmSemanticRouting.rank(settings, routes, vectors(new int[][] {{0, 0}, {1, 0}, {1, 0}})))
                .isNull();
        var unauthorized = List.of(routes.getLast(), routes("outsider").getFirst());
        assertThat(LlmSemanticRouting.rank(settings, unauthorized, vectors(new int[][] {{1, 0}, {1, 0}, {0, 1}}))
                        .route())
                .isNull();
    }

    @Test
    @Timeout(15)
    void batchesAManagedAuthorizedLookupAndAppliesFailurePolicyWithinTheDeadline() throws Exception {
        var connections = new HikariConfig();
        connections.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        connections.setUsername("sa");
        connections.setMaximumPoolSize(4);
        try (var fixture = new EmbeddingProvider();
                var db = new HikariDataSource(connections);
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("routing-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("routing-team", "", owner.id(), List.of())
                    .id();
            var jwt = new LocalJwtService(Optional.of("semantic-routing-fixture-signing-key-123"));
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var providerId = UUID.randomUUID().toString();
            String embedId = UUID.randomUUID().toString();
            registry.createProvider(
                    new LlmRegistry.Provider(
                            providerId, team, "embeddings", fixture.endpoint(), "openai", true, true, 0),
                    "test-owned-embedding-credential");
            registry.createModel(new LlmRegistry.Model(
                    embedId,
                    team,
                    "embedding",
                    providerId,
                    "embedding-native",
                    true,
                    0,
                    LlmRegistry.Capability.EMBEDDINGS));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var callers = new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var authorized = caller(registry, callers, jwt, owner.id(), team, Set.of(embedId));
            var noGrant = caller(registry, callers, jwt, owner.id(), team, Set.of());
            var usage = new JdbcLlmUsageStore(db);
            var routes = routes(team);
            var settings = settings(embedId, DEFAULT);
            try (var adapter = new OpenAiChatAdapter(
                    transport, TIMEOUT, BYTE_LIMIT, BYTE_LIMIT, PlatformRuntimeMetrics.disabled(), usage)) {
                var routing = new LlmSemanticRouting(callers, adapter, TelemetryTracer.disabled());
                var requestId = UUID.randomUUID().toString();
                var selected = routing.select(
                        settings,
                        request("pick alpha"),
                        routes,
                        authorized,
                        requestId,
                        RequestAbortSignal.NONE,
                        adapter.deadline(),
                        () -> {});
                assertThat(selected.route().providerId()).isEqualTo("a");
                assertThat(selected.lookupOffered()).isTrue();
                assertThat(fixture.contents.get()).containsExactly("pick alpha", "alpha", "beta");
                assertThat(fixture.authorization.get()).isEqualTo("Bearer test-owned-embedding-credential");
                assertThat(usage.diagnostics(team, requestId)).singleElement().satisfies(attempt -> {
                    assertThat(attempt.ordinal()).isEqualTo(1);
                    assertThat(attempt.operation()).isEqualTo(LlmRoutingSignal.Kind.EMBEDDINGS.name());
                    assertThat(attempt.providerId()).isEqualTo(providerId);
                });

                assertThat(routing.select(
                                        settings,
                                        request("no match"),
                                        routes,
                                        authorized,
                                        UUID.randomUUID().toString(),
                                        RequestAbortSignal.NONE,
                                        adapter.deadline(),
                                        () -> {})
                                .route())
                        .isEqualTo(routes.getLast());
                assertThat(routing.select(
                                        settings,
                                        request("denied"),
                                        routes,
                                        noGrant,
                                        UUID.randomUUID().toString(),
                                        RequestAbortSignal.NONE,
                                        adapter.deadline(),
                                        () -> {})
                                .route())
                        .isEqualTo(routes.getLast());
                assertThat(fixture.calls).hasValue(2);
                assertThatThrownBy(() -> routing.select(
                                settings(embedId, ERROR),
                                request("denied"),
                                routes,
                                noGrant,
                                UUID.randomUUID().toString(),
                                RequestAbortSignal.NONE,
                                adapter.deadline(),
                                () -> {}))
                        .satisfies(error ->
                                assertThat(((OpenAiApi.Failure) error).code).isEqualTo("semantic_routing_unavailable"));
                assertThat(fixture.calls).hasValue(2);

                var delayed = workers.submit(() -> routing.select(
                        settings,
                        request("held"),
                        routes,
                        authorized,
                        UUID.randomUUID().toString(),
                        RequestAbortSignal.NONE,
                        adapter.deadline(),
                        () -> {}));
                try {
                    assertThat(fixture.entered.await(3, TimeUnit.SECONDS)).isTrue();
                    // Keep the HTTP fixture blocked until the bounded router returns to normal inference.
                    assertThat(delayed.get(2, TimeUnit.SECONDS).route()).isEqualTo(routes.getLast());
                } finally {
                    fixture.release.countDown();
                }
                assertThat(fixture.calls).hasValue(3);
            }
        }
    }

    private static LlmCallerAccess.Caller caller(
            JdbcLlmRegistry registry,
            LlmCallerAccess access,
            LocalJwtService jwt,
            String owner,
            String team,
            Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var id = UUID.randomUUID().toString();
        var record =
                new ApiTokenRecord(id, owner, id, Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(record, models);
        return access.verify(new GatewayRequest(
                "POST",
                "/v1/chat/completions",
                "",
                Map.of("Authorization", List.of("Bearer " + jwt.issueApiToken(record))),
                new byte[0],
                null));
    }

    private static LlmSemanticRouting.Settings settings(String model, LlmSemanticRouting.FailureMode mode) {
        return new LlmSemanticRouting.Settings(
                model,
                0.9,
                "b",
                mode,
                List.of(new LlmSemanticRouting.Example("alpha", "a"), new LlmSemanticRouting.Example("beta", "b")));
    }

    private static List<LlmRegistry.Route> routes(String team) {
        return List.of(
                new LlmRegistry.Route(team, "chat", "chat-id", 0, "a", 0, "http://a", 0, "openai"),
                new LlmRegistry.Route(team, "chat", "chat-id", 0, "b", 0, "http://b", 1, "openai"));
    }

    private static ObjectNode request(String text) {
        var body = JSON.createObjectNode().put("model", "chat");
        body.putArray("messages").addObject().put("role", "user").put("content", text);
        return body;
    }

    private static GatewayResponse vectors(int[][] rows) {
        var body = JSON.createObjectNode().put("object", "list").put("model", "embedding-native");
        var data = body.putArray("data");
        for (int i = 0; i < rows.length; i++) {
            var vector =
                    data.addObject().put("index", i).put("object", "embedding").putArray("embedding");
            for (var value : rows[i]) vector.add(value);
        }
        return OpenAiApi.json(200, body);
    }

    private static final class EmbeddingProvider implements AutoCloseable {
        private final HttpServer http;
        private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<List<String>> contents = new AtomicReference<>();
        private final AtomicReference<String> authorization = new AtomicReference<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        private EmbeddingProvider() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.setExecutor(workers);
            http.createContext("/v1/embeddings", this::embed);
            http.start();
        }

        private String endpoint() {
            return "http://127.0.0.1:" + http.getAddress().getPort() + "/v1";
        }

        private void embed(HttpExchange exchange) throws IOException {
            try (exchange) {
                calls.incrementAndGet();
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
                var batch = new ArrayList<String>();
                for (var item : body.path("input")) batch.add(item.textValue());
                contents.set(List.copyOf(batch));
                String latest = batch.getFirst();
                if ("held".equals(latest)) {
                    entered.countDown();
                    try {
                        if (!release.await(4, TimeUnit.SECONDS)) return;
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                var response = vectors(new int[][] {{"no match".equals(latest) ? -1 : 1, 0}, {1, 0}, {0, 1}});
                byte[] bytes = response.body();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        @Override
        public void close() {
            release.countDown();
            http.stop(0);
            workers.close();
        }
    }
}
