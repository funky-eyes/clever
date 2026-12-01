package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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

import static org.assertj.core.api.Assertions.assertThat;

class LlmConditionalQuotaHttpTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_BYTES = 64 * 1024;
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-conditional-quota-signing-key"));
    private static final SecretCipher CIPHER =
            SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
    private static final UpstreamTargetPolicy TARGETS = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
    private static final String CHAT = "/v1/chat/completions";
    private static final String PROMPT =
            """
            {"model":"chat","messages":[{"role":"user","content":"hello"}]}
            """;
    private static final byte[] COMPLETION =
            """
            {"id":"upstream-id","object":"chat.completion","created":1,"model":"native",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
            """
                    .getBytes(StandardCharsets.UTF_8);

    @Test
    @Timeout(30)
    void enforcesPolicyAcrossRealGatewaysWithTargetFallbackAndVersionedChanges() throws Exception {
        var primaryHits = new AtomicInteger();
        var backupHits = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/primary" + CHAT, exchange -> complete(exchange, primaryHits));
        upstream.createContext("/backup" + CHAT, exchange -> complete(exchange, backupHits));
        upstream.start();
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        cfg.setMaximumPoolSize(3);
        try (var db = new HikariDataSource(cfg);
                var replica = new HikariDataSource(cfg);
                var transport = new ApacheLlmTransport(4, TIMEOUT);
                var http = HttpClient.newHttpClient();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var outsider = identities.createUser("outside", null, null, "hash", false, List.of());
            var team = identities.createTeam("owner", "", owner.id(), List.of()).id();
            identities.createTeam("other", "", outsider.id(), List.of());
            long now = Instant.now().getEpochSecond();
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            String admin = sessions.issue(JWT, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            String foreign = sessions.issue(JWT, outsider.id(), null, outsider.version(), now, now + 3600)
                    .token();
            var registry = new JdbcLlmRegistry(db, CIPHER);
            var endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var primary = provider(registry, team, "primary", endpoint);
            var backup = provider(registry, team, "backup", endpoint);
            var model = new LlmRegistry.Model(id(), team, "chat", primary.id(), "native", true, 0);
            registry.createModel(model);
            registry.replaceFallbacks(
                    team,
                    model.id(),
                    new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup.id(), "native"))));
            var credential = new ApiTokenRecord(
                    id(), owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(credential, Set.of(model.id()));
            String apiKey = JWT.issueApiToken(credential);
            String policies = "/teams/" + team + "/llm/quota-policies";
            String global = "/llm/quota-policies";
            var usage = new JdbcLlmUsageStore(db);
            var secondUsage = new JdbcLlmUsageStore(replica);
            try (var a = adapter(transport, usage);
                    var b = adapter(transport, secondUsage);
                    var first = gateway(db, usage, a);
                    var second = gateway(replica, secondUsage, b)) {
                assertThat(first.get(policies, null).statusCode()).isEqualTo(401);
                assertThat(first.get(policies, foreign).statusCode()).isEqualTo(403);
                assertThat(first.get(global, admin).statusCode()).isEqualTo(403);
                var fresh = first.get(policies, admin);
                assertThat(json(fresh, 200).path("items")).isEmpty();
                URI base = fresh.uri();
                String policy =
                        """
                        {"name":"primary cap","match":{"provider_id":"%s"},"window":"day","max_requests":1}
                        """
                                .formatted(primary.id());
                assertThat(first.post(policies, foreign, policy).statusCode()).isEqualTo(403);
                assertThat(first.post(policies, admin, policy.replace("\"day\"", "\"sliding\""))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(send(http, base.resolve(policies), "POST", admin, "text/plain", policy)
                                .statusCode())
                        .isEqualTo(415);
                assertThat(json(second.get(policies, admin), 200).path("items")).isEmpty();
                var created = json(first.post(policies, admin, policy), 201);
                assertThat(created.path("version").asLong()).isZero();
                assertThat(first.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(second.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(primaryHits).hasValue(1);
                assertThat(backupHits).hasValue(1);

                var shared = JSON.createObjectNode()
                        .put("name", "team cap")
                        .put("window", "day")
                        .put("max_requests", 1);
                var saved = json(second.post(policies, admin, shared.toString()), 201);
                URI item = base.resolve(policies + "/" + saved.path("id").asText());
                var go = new CountDownLatch(1);
                var requestA = workers.submit(() -> {
                    go.await();
                    return first.post(CHAT, apiKey, PROMPT);
                });
                var requestB = workers.submit(() -> {
                    go.await();
                    return second.post(CHAT, apiKey, PROMPT);
                });
                go.countDown();
                var replyA = requestA.get(10, TimeUnit.SECONDS);
                var replyB = requestB.get(10, TimeUnit.SECONDS);
                assertThat(List.of(replyA.statusCode(), replyB.statusCode())).containsExactlyInAnyOrder(200, 429);
                var refused = replyA.statusCode() == 429 ? replyA : replyB;
                assertThat(json(refused, 429).path("error").path("code").asText())
                        .isEqualTo("quota_exceeded");
                assertThat(Long.parseLong(
                                refused.headers().firstValue("retry-after").orElseThrow()))
                        .isPositive();
                assertThat(primaryHits).hasValue(1);
                assertThat(backupHits).hasValue(2);
                assertThat(usage.aggregate(team, credential.jti(), model.id()).attempts())
                        .isEqualTo(3);

                shared.put("version", 0).put("max_requests", 2);
                assertThat(json(send(http, item, "PUT", admin, "application/json", shared.toString()), 200)
                                .path("version")
                                .asLong())
                        .isEqualTo(1);
                assertThat(send(http, item, "PUT", admin, "application/json", shared.toString())
                                .statusCode())
                        .isEqualTo(409);
                assertThat(second.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(first.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(429);
                assertThat(backupHits).hasValue(3);
                assertThat(send(http, URI.create(item + "?version=1"), "DELETE", admin, null, null)
                                .statusCode())
                        .isEqualTo(204);
                assertThat(second.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(primaryHits).hasValue(1);
                assertThat(backupHits).hasValue(4);
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static LlmRegistry.Provider provider(JdbcLlmRegistry registry, String team, String name, String endpoint)
            throws Exception {
        var provider =
                new LlmRegistry.Provider(id(), team, name, endpoint + "/" + name + "/v1", "openai", true, true, 0);
        registry.createProvider(provider, "provider-only-secret");
        return provider;
    }

    private static NettyHttp1TestServer gateway(DataSource db, JdbcLlmUsageStore usage, OpenAiChatAdapter adapter)
            throws Exception {
        var identities = new JdbcIdentityStore(db);
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                JWT,
                new JdbcApiTokenStore(db),
                identities,
                new SessionTokenService(new JdbcSessionTokenStore(db)));
        var router = new Router();
        var registry = new JdbcLlmRegistry(db, CIPHER);
        var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
        new LlmManagementApi(auth, registry, TARGETS, audit).register(router, usage, new JdbcLlmQuotaStore(db));
        new OpenAiApi(new LlmCallerAccess(auth, registry, TARGETS), adapter, MAX_BYTES).register(router);
        return new NettyHttp1TestServer(router);
    }

    private static OpenAiChatAdapter adapter(ApacheLlmTransport transport, JdbcLlmUsageStore usage) {
        return new OpenAiChatAdapter(transport, TIMEOUT, MAX_BYTES, MAX_BYTES, new PlatformRuntimeMetrics(), usage);
    }

    private static JsonNode json(HttpResponse<String> reply, int status) {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(status);
        return JSON.readTree(reply.body());
    }

    private static HttpResponse<String> send(
            HttpClient http, URI uri, String method, String token, String contentType, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("authorization", "Bearer " + token);
        if (contentType != null) request.header("content-type", contentType);
        return http.send(
                request.method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void complete(HttpExchange exchange, AtomicInteger hits) throws IOException {
        try (exchange) {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, COMPLETION.length);
            exchange.getResponseBody().write(COMPLETION);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
