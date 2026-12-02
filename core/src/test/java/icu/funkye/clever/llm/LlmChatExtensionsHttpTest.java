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
import icu.funkye.clever.observability.TelemetryTracer;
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
import org.apache.commons.pool2.impl.DefaultEvictionPolicy;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.RedisClient;
import redis.clients.jedis.SslOptions;
import redis.clients.jedis.exceptions.JedisException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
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

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmChatExtensionsHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String AUTHORIZATION = "Bearer inspector-only-fixture-token";
    private static final int LIMIT = 65536;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("only-a-test-extensions-signing-key-123"));

    @Test
    @Timeout(30)
    void guardsExactAndSemanticLookupsAndBoundsTheGovernedEmbeddingAttempt() throws Exception {
        try (var fixture = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setMaximumPoolSize(4);
            try (var db = new HikariDataSource(config)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("chat-extension-owner", null, null, "hash", false, List.of());
                var team = identities
                        .createTeam("extension-team", "", owner.id(), List.of())
                        .id();
                var cipher =
                        SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
                var registry = new JdbcLlmRegistry(db, cipher);
                var provider = registerProvider(registry, team, fixture.endpoint(), "chat-wire");
                var vectorProvider = registerProvider(registry, team, fixture.endpoint(), "embed-wire");
                var chat = registerModel(registry, provider, "chat", LlmRegistry.Capability.CHAT);
                var embedding = registerModel(registry, vectorProvider, "embedding", LlmRegistry.Capability.EMBEDDINGS);
                String caller = token(registry, owner.id(), team, Set.of(chat.id(), embedding.id()));
                String other = token(registry, owner.id(), team, Set.of(chat.id(), embedding.id()));
                String chatOnly = token(registry, owner.id(), team, Set.of(chat.id()));
                var external = LlmExternalChatInspector.Config.parse(JSON.readTree(
                        """
                    {"endpoint":"%s/analyze", "direction":"both", "mode":"enforce", "action":"block",
                     "language":"en", "entities":["PERSON"], "timeout_ms":1800}
                    """
                                .formatted(fixture.origin())));
                var semantic = new LlmSemanticChatCache.Settings(embedding.id(), 0.98);
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(0, null, 60, external, AUTHORIZATION.substring(7), semantic));

                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        JWT,
                        new JdbcApiTokenStore(db),
                        identities,
                        new SessionTokenService(new JdbcSessionTokenStore(db)));
                var usage = new JdbcLlmUsageStore(db);
                var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var guardrails = new LlmChatGuardrails(new LlmExternalChatInspector(transport, target));
                try (var adapter = new OpenAiChatAdapter(
                        transport, TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage)) {
                    var router = new Router();
                    new OpenAiApi(
                                    new LlmCallerAccess(auth, registry, target),
                                    adapter,
                                    LIMIT,
                                    LIMIT,
                                    null,
                                    TelemetryTracer.disabled(),
                                    guardrails)
                            .register(router);
                    try (var gateway = new NettyHttp1TestServer(router)) {
                        var many = (ObjectNode) JSON.readTree(prompt("clear question"));
                        many.put("n", 2);
                        var blocked = gateway.post(CHAT, caller, many.toString());
                        assertThat(blocked.statusCode()).isEqualTo(400);
                        assertThat(json(blocked).at("/error/param").stringValue(null))
                                .isEqualTo("n");
                        assertThat(fixture.chatCalls).hasValue(0);
                        assertThat(fixture.embeddingCalls).hasValue(0);
                        exercise(gateway, fixture, registry, vectorProvider, usage, caller, other, chatOnly);
                    }
                }
            }
        }
    }

    @Test
    @Timeout(30)
    void openAiModerationUsesTheGuardrailRevisionAndEncryptedCredential() throws Exception {
        try (var fixture = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var admin = HttpClient.newHttpClient()) {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            try (var db = new HikariDataSource(config);
                    var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("moderation-owner", null, null, "hash", false, List.of());
                String team = identities
                        .createTeam("moderation-team", "", owner.id(), List.of())
                        .id();
                var cipher =
                        SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
                var registry = new JdbcLlmRegistry(db, cipher);
                var model = registerModel(
                        registry,
                        registerProvider(registry, team, fixture.endpoint(), "chat-wire"),
                        "chat",
                        LlmRegistry.Capability.CHAT);
                String caller = token(registry, owner.id(), team, Set.of(model.id()));
                var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
                long now = Instant.now().getEpochSecond();
                String manager = sessions.issue(JWT, owner.id(), null, owner.version(), now, now + 3600)
                        .token();
                var auth = new AuthService(
                        CleverConfig.fromSystem(), JWT, new JdbcApiTokenStore(db), identities, sessions);
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var inspector = new LlmExternalChatInspector(
                        transport, targets, URI.create(fixture.endpoint() + "/moderations"));
                var router = new Router();
                new OpenAiApi(
                                new LlmCallerAccess(auth, registry, targets),
                                adapter,
                                LIMIT,
                                LIMIT,
                                null,
                                TelemetryTracer.disabled(),
                                new LlmChatGuardrails(inspector))
                        .register(router);
                new LlmManagementApi(
                                auth, registry, targets, new AuditTrailService(new JdbcAuditTrailStore(db), identities))
                        .register(router, new JdbcLlmUsageStore(db), new JdbcLlmQuotaStore(db));
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String path = "/teams/" + team + "/llm/models/" + model.id() + "/chat-policy";
                    URI policy = gateway.get(path, manager).uri();
                    var configBody = JSON.createObjectNode()
                            .put("version", 0)
                            .putNull("guardrails")
                            .put("cache_ttl_seconds", 0);
                    var external = configBody
                            .putObject("external_guardrails")
                            .put("backend", "openai_moderation")
                            .put("direction", "input")
                            .put("mode", "enforce")
                            .put("action", "block")
                            .put("timeout_ms", 1000);
                    assertThat(putPolicy(admin, policy, manager, configBody).statusCode())
                            .isEqualTo(400);
                    external.put("credential", "moderation-private-key")
                            .put("endpoint", fixture.endpoint() + "/moderations");
                    assertThat(putPolicy(admin, policy, manager, configBody).statusCode())
                            .isEqualTo(400);
                    external.remove("endpoint");
                    var stored = putPolicy(admin, policy, manager, configBody);
                    assertThat(stored.statusCode()).isEqualTo(200);
                    assertThat(json(stored)
                                    .path("external_guardrails")
                                    .path("has_credential")
                                    .asBoolean())
                            .isTrue();
                    assertThat(stored.body()).doesNotContain("moderation-private-key");
                    try (var c = db.getConnection();
                            var s = c.prepareStatement(
                                    "SELECT chat_inspector_secret_enc FROM clever_llm_model WHERE id=?")) {
                        s.setString(1, model.id());
                        try (var r = s.executeQuery()) {
                            assertThat(r.next()).isTrue();
                            assertThat(r.getString(1)).isNotBlank().doesNotContain("moderation-private-key");
                        }
                    }

                    assertThat(gateway.post(CHAT, null, prompt("flag")).statusCode())
                            .isEqualTo(401);
                    assertThat(fixture.moderationCalls.get()).isZero();
                    var blocked = gateway.post(CHAT, caller, prompt("flag"));
                    assertThat(blocked.statusCode()).isEqualTo(422);
                    assertThat(json(blocked).at("/error/code").asText()).isEqualTo("guardrail_blocked");
                    assertThat(blocked.body()).doesNotContain("moderation-private-key");
                    assertThat(fixture.chatCalls.get()).isZero();
                    assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer moderation-private-key");
                    assertThat(fixture.moderationRequest.get().propertyNames())
                            .containsExactlyInAnyOrder("model", "input");
                    assertThat(fixture.moderationRequest.get().path("model").asText())
                            .isEqualTo("omni-moderation-latest");
                    assertThat(fixture.moderationRequest.get().path("input").asText())
                            .isEqualTo("flag");
                    assertThat(answer(gateway.post(CHAT, caller, prompt("allowed"))))
                            .isEqualTo("answer-1");
                    var array = JSON.readTree(prompt("first text"));
                    ((tools.jackson.databind.node.ArrayNode) array.path("messages"))
                            .addObject()
                            .put("role", "user")
                            .put("content", "flag");
                    assertThat(gateway.post(CHAT, caller, array.toString()).statusCode())
                            .isEqualTo(422);
                    assertThat(fixture.moderationRequest.get().path("input").isArray())
                            .isTrue();
                    assertThat(fixture.moderationRequest.get().at("/input/0").asText())
                            .isEqualTo("first text");
                    assertThat(fixture.moderationRequest.get().at("/input/1").asText())
                            .isEqualTo("flag");
                    assertThat(gateway.post(CHAT, caller, prompt("wrong-verdict"))
                                    .statusCode())
                            .isEqualTo(503);

                    fixture.moderationStatus.set(503);
                    assertThat(gateway.post(CHAT, caller, prompt("unavailable")).statusCode())
                            .isEqualTo(503);
                    configBody.put("version", 1);
                    external.remove("credential");
                    external.put("fail_open", true);
                    assertThat(putPolicy(admin, policy, manager, configBody).statusCode())
                            .isEqualTo(200);
                    assertThat(answer(gateway.post(CHAT, caller, prompt("unavailable"))))
                            .isEqualTo("answer-2");
                    fixture.moderationStatus.set(200);

                    var malformed = gateway.post(CHAT, caller, prompt("wrong-verdict"));
                    assertThat(answer(malformed)).isEqualTo("answer-3");
                    int inspectionCount = fixture.moderationCalls.get();
                    assertThat(gateway.post(CHAT, caller, prompt("x".repeat(16_385)))
                                    .statusCode())
                            .isEqualTo(503);
                    assertThat(fixture.moderationCalls.get()).isEqualTo(inspectionCount);
                    configBody.put("version", 2);
                    external.put("mode", "monitor").put("credential", "rotated-moderation-key");
                    assertThat(putPolicy(admin, policy, manager, configBody).statusCode())
                            .isEqualTo(200);
                    assertThat(answer(gateway.post(CHAT, caller, prompt("flag"))))
                            .isEqualTo("answer-4");
                    assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer rotated-moderation-key");

                    configBody.put("version", 3);
                    external.put("mode", "enforce").remove("credential");
                    assertThat(putPolicy(admin, policy, manager, configBody).statusCode())
                            .isEqualTo(200);
                    fixture.moderationBeforeReply.set(() -> {
                        try {
                            registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(4, null, 0));
                        } catch (java.sql.SQLException failure) {
                            throw new IllegalStateException(failure);
                        }
                    });
                    var stale = gateway.post(CHAT, caller, prompt("changing policy"));
                    assertThat(stale.statusCode()).isEqualTo(409);
                    assertThat(json(stale).at("/error/code").asText()).isEqualTo("chat_policy_changed");
                    assertThat(fixture.chatCalls.get()).isEqualTo(4);
                }
            }
        }
    }

    private static HttpResponse<String> putPolicy(HttpClient client, URI uri, String bearer, ObjectNode body)
            throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri)
                        .timeout(TIMEOUT)
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + bearer)
                        .PUT(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void exercise(
            NettyHttp1TestServer gateway,
            Provider fixture,
            JdbcLlmRegistry registry,
            LlmRegistry.Provider vectorProvider,
            JdbcLlmUsageStore usage,
            String caller,
            String other,
            String chatOnly)
            throws Exception {
        var original = gateway.post(CHAT, caller, prompt("clear question"));
        assertThat(answer(original)).isEqualTo("answer-1");
        assertThat(fixture.chatCalls).hasValue(1);
        assertThat(fixture.embeddingCalls).hasValue(1);
        var exact = gateway.post(CHAT, caller, prompt("clear question"));
        assertThat(exact.headers().firstValue("x-clever-cache")).contains("hit");
        assertThat(fixture.embeddingCalls).hasValue(1);
        // Output inspection has a separate budget and must not exhaust the optional embedding work budget.
        fixture.delayedInspection.set("answer-1");
        var similar = gateway.post(CHAT, caller, prompt("similar question"));
        assertThat(fixture.delayedInspection.get()).isNull();
        assertThat(similar.headers().firstValue("x-clever-cache")).contains("semantic-hit");
        assertThat(answer(similar)).isEqualTo(answer(original));
        assertThat(json(similar).path("id")).isNotEqualTo(json(original).path("id"));
        assertThat(json(similar).path("usage")).isEqualTo(json(original).path("usage"));
        assertThat(usage.diagnostics(
                        vectorProvider.teamId(),
                        similar.headers().firstValue("x-clever-request-id").orElseThrow()))
                .extracting(LlmUsageStore.Attempt::operation)
                .containsExactly(LlmRoutingSignal.Kind.EMBEDDINGS.name());
        assertThat(fixture.chatCalls).hasValue(1);
        assertThat(fixture.embeddingCalls).hasValue(2);
        assertThat(fixture.inspectorAuth).hasValue(AUTHORIZATION);
        assertThat(fixture.inspectionCount.get()).isGreaterThanOrEqualTo(6);

        fixture.flagged.set("clear question");
        var blocked = gateway.post(CHAT, caller, prompt("clear question"));
        assertThat(blocked.statusCode()).isEqualTo(422);
        assertThat(json(blocked).path("error").path("code").textValue()).isEqualTo("guardrail_blocked");
        assertThat(fixture.chatCalls).hasValue(1);
        assertThat(fixture.embeddingCalls).hasValue(2);
        fixture.flagged.set("answer-1");
        assertThat(gateway.post(CHAT, caller, prompt("another similar question"))
                        .statusCode())
                .isEqualTo(422);
        assertThat(fixture.chatCalls).hasValue(1);
        assertThat(fixture.embeddingCalls).hasValue(3);
        fixture.flagged.set(null);

        assertThat(answer(gateway.post(CHAT, other, prompt("similar question"))))
                .isEqualTo("answer-2");
        assertThat(answer(gateway.post(CHAT, chatOnly, prompt("similar question"))))
                .isEqualTo("answer-3");
        assertThat(fixture.embeddingCalls).hasValue(4);
        assertThat(answer(gateway.post(CHAT, caller, prompt("unrelated topic"))))
                .isEqualTo("answer-4");
        var history =
                """
                {"model":"chat","messages":[{"role":"system","content":"Instructions"},
                    {"role":"user","content":"clear question"}]}
                """;
        assertThat(answer(gateway.post(CHAT, caller, history))).isEqualTo("answer-5");
        var media =
                """
                {"model":"chat","messages":[{"role":"user","content":[{"type":"text","text":"clear question"},
                    {"type":"image_url","image_url":{"url":"https://example.test/image.png"}}]}]}
                """;
        assertThat(answer(gateway.post(CHAT, caller, media))).isEqualTo("answer-6");
        var tools =
                """
                {"model":"chat","messages":[{"role":"user","content":"clear question"}],
                    "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]}
                """;
        assertThat(answer(gateway.post(CHAT, caller, tools))).isEqualTo("answer-7");
        assertThat(fixture.embeddingCalls).hasValue(5);
        registry.updateProvider(
                new LlmRegistry.Provider(
                        vectorProvider.id(),
                        vectorProvider.teamId(),
                        "new name",
                        vectorProvider.baseUrl(),
                        vectorProvider.adapter(),
                        true,
                        true,
                        vectorProvider.version()),
                false,
                null);
        assertThat(answer(gateway.post(CHAT, caller, prompt("post-revision similarity"))))
                .isEqualTo("answer-8");
        assertThat(fixture.embeddingCalls).hasValue(6);

        var slow = gateway.post(CHAT, caller, prompt("slow embedding"));
        assertThat(fixture.probeEntered.getCount()).isZero();
        assertThat(fixture.probeWasPendingWhenChatRan).hasValue(true);
        assertThat(answer(slow)).isEqualTo("answer-9");
        assertThat(slow.headers().firstValue("x-clever-cache")).isEmpty();
        exerciseCacheDirectives(gateway, fixture, caller);
    }

    private static void exerciseCacheDirectives(NettyHttp1TestServer gateway, Provider fixture, String caller)
            throws Exception {
        int chatCalls = fixture.chatCalls.get();
        int embeddingCalls = fixture.embeddingCalls.get();
        String cached = prompt("post-revision similarity");
        var quotedExtension = gateway.post(
                CHAT, caller, cached, Map.of("Cache-Control", List.of("extension=\"x, no-cache, no-store\"")));
        assertThat(quotedExtension.headers().firstValue("x-clever-cache")).contains("hit");
        var existing = gateway.post(CHAT, caller, cached, Map.of("Cache-Control", List.of("NO-STORE")));
        assertThat(existing.headers().firstValue("x-clever-cache")).contains("hit");
        assertThat(answer(existing)).isEqualTo("answer-8");
        assertThat(fixture.chatCalls).hasValue(chatCalls);
        assertThat(fixture.embeddingCalls).hasValue(embeddingCalls);

        var bypass =
                gateway.post(CHAT, caller, cached, Map.of("Cache-Control", List.of("max-age=0, NO-CACHE", "no-store")));
        assertThat(bypass.headers().firstValue("x-clever-cache")).contains("bypass");
        assertThat(answer(bypass)).isEqualTo("answer-" + ++chatCalls);
        assertThat(fixture.embeddingCalls).hasValue(embeddingCalls);
        assertThat(answer(gateway.post(CHAT, caller, cached))).isEqualTo("answer-8");
        assertThat(fixture.chatCalls).hasValue(chatCalls);

        var refresh = gateway.post(CHAT, caller, cached, Map.of("Cache-Control", List.of("no-cache")));
        String refreshed = "answer-" + ++chatCalls;
        assertThat(answer(refresh)).isEqualTo(refreshed);
        assertThat(refresh.headers().firstValue("x-clever-cache")).contains("bypass");
        assertThat(fixture.embeddingCalls).hasValue(++embeddingCalls);
        assertThat(answer(gateway.post(CHAT, caller, cached))).isEqualTo(refreshed);
        String paraphrase = prompt("unique paraphrase");
        var readOnly = gateway.post(CHAT, caller, paraphrase, Map.of("Cache-Control", List.of("no-store")));
        assertThat(readOnly.headers().firstValue("x-clever-cache")).contains("semantic-hit");
        var semanticHit = gateway.post(CHAT, caller, paraphrase);
        assertThat(semanticHit.headers().firstValue("x-clever-cache")).contains("semantic-hit");
        assertThat(answer(semanticHit)).isEqualTo(refreshed);
        assertThat(fixture.embeddingCalls).hasValue(embeddingCalls + 2);
        var promoted = gateway.post(CHAT, caller, paraphrase);
        assertThat(promoted.headers().firstValue("x-clever-cache")).contains("hit");
        assertThat(answer(promoted)).isEqualTo(refreshed);
        assertThat(fixture.embeddingCalls).hasValue(embeddingCalls + 2);
        assertThat(fixture.chatCalls).hasValue(chatCalls);

        String unrelated = prompt("new uncached topic");
        var noStore = gateway.post(CHAT, caller, unrelated, Map.of("Cache-Control", List.of("no-store")));
        assertThat(answer(noStore)).isEqualTo("answer-" + ++chatCalls);
        assertThat(noStore.headers().firstValue("x-clever-cache")).isEmpty();
        assertThat(answer(gateway.post(CHAT, caller, unrelated))).isEqualTo("answer-" + ++chatCalls);
        assertThat(fixture.chatCalls).hasValue(chatCalls);
    }

    @Test
    @Timeout(45)
    void sharesExactResponsesThroughAnAuthenticatedTlsRedisWithoutMemoryFallback(@TempDir Path temp) throws Exception {
        var binary = System.getenv("CLEVER_TEST_REDIS_SERVER");
        assumeTrue(binary != null && !binary.isBlank(), "Set CLEVER_TEST_REDIS_SERVER to a local Redis 7.2+ binary");
        try (var redis = new RedisFixture(binary, temp);
                var wrongHost = redis.cache("shared-environment", "127.0.0.1", RedisFixture.PASSWORD);
                var wrongPassword = redis.cache("shared-environment", "localhost", "incorrect");
                var provider = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var firstCache = redis.cache("shared-environment");
                var secondCache = redis.cache("shared-environment");
                var separateCache = redis.cache("separate-environment");
                var redisReader = redis.client()) {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            try (var db = new HikariDataSource(config);
                    var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("redis-fixture-owner", null, null, "hash", false, List.of());
                var team = identities
                        .createTeam("redis-fixture-team", "", owner.id(), List.of())
                        .id();
                var cipher =
                        SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
                var registry = new JdbcLlmRegistry(db, cipher);
                var backend = registerProvider(registry, team, provider.endpoint(), "chat-wire");
                var chat = registerModel(registry, backend, "chat", LlmRegistry.Capability.CHAT);
                var vector = registerModel(registry, backend, "embedding", LlmRegistry.Capability.EMBEDDINGS);
                String caller = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                String other = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        JWT,
                        new JdbcApiTokenStore(db),
                        identities,
                        new SessionTokenService(new JdbcSessionTokenStore(db)));
                var access = new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
                assertThat(registry.chatPolicy(team, chat.id()).cacheBackend())
                        .isEqualTo(LlmRegistry.CacheBackend.MEMORY);
                var settings = new LlmSemanticChatCache.Settings(vector.id(), 0.98);
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(
                                0, null, 60, null, null, settings, null, null, null, LlmRegistry.CacheBackend.REDIS));

                try (var a = withCache(access, adapter, firstCache);
                        var b = withCache(access, adapter, secondCache);
                        var separate = withCache(access, adapter, separateCache);
                        var disabled = withCache(access, adapter, null)) {
                    String same = prompt("shared exact request");
                    var first = a.post(CHAT, caller, same);
                    assertThat(answer(first)).isEqualTo("answer-1");
                    assertThat(first.headers().firstValue("x-clever-cache")).contains("miss");
                    String key = redisReader
                            .keys("clever:llm-exact:v1:shared-environment:*")
                            .iterator()
                            .next();
                    var address = new LlmExactChatCache.Key(key.substring(key.lastIndexOf(':') + 1));
                    assertThat(wrongHost.get(address, 65536)).isNull();
                    assertThat(wrongPassword.get(address, 65536)).isNull();
                    assertThat(key).matches("clever:llm-exact:v1:shared-environment:[0-9a-f]{64}");
                    long ttl = redisReader.pttl(key);
                    assertThat(ttl).isPositive().isLessThanOrEqualTo(60000);
                    assertThat(redisReader.get(key)).doesNotContain("provider-1", "shared exact request", "Bearer ");

                    var cross = b.post(CHAT, caller, same);
                    assertThat(answer(cross)).isEqualTo("answer-1");
                    assertThat(cross.headers().firstValue("x-clever-cache")).contains("hit");
                    assertThat(json(cross).path("id").textValue())
                            .isNotEqualTo(json(first).path("id").textValue());
                    assertThat(redisReader.pttl(key)).isLessThanOrEqualTo(ttl);
                    assertThat(provider.chatCalls.get()).isOne();

                    assertThat(answer(b.post(CHAT, other, same))).isEqualTo("answer-2");
                    assertThat(answer(separate.post(CHAT, caller, same))).isEqualTo("answer-3");
                    var unavailable = disabled.post(CHAT, caller, same);
                    assertThat(answer(unavailable)).isEqualTo("answer-4");
                    assertThat(unavailable.headers().firstValue("x-clever-cache"))
                            .isEmpty();
                    assertThat(answer(disabled.post(CHAT, caller, same))).isEqualTo("answer-5");

                    var noWrite = a.post(CHAT, caller, same, Map.of("Cache-Control", List.of("no-cache, no-store")));
                    assertThat(answer(noWrite)).isEqualTo("answer-6");
                    assertThat(noWrite.headers().firstValue("x-clever-cache")).contains("bypass");
                    assertThat(answer(b.post(CHAT, caller, same))).isEqualTo("answer-1");
                    var refresh = a.post(CHAT, caller, same, Map.of("Cache-Control", List.of("no-cache")));
                    assertThat(answer(refresh)).isEqualTo("answer-7");
                    assertThat(answer(b.post(CHAT, caller, same, Map.of("Cache-Control", List.of("no-store")))))
                            .isEqualTo("answer-7");
                    assertThat(provider.embeddingCalls.get()).isZero();

                    redisReader.set(key, "x".repeat(256 * 1024 + 1));
                    assertThat(answer(b.post(CHAT, caller, same))).isEqualTo("answer-8");
                    redisReader.psetex(key, 1, "invalid after expiry");
                    long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
                    while (redisReader.pttl(key) >= 0 && deadline - System.nanoTime() > 0) Thread.sleep(5);
                    assertThat(redisReader.pttl(key)).isEqualTo(-2);
                    assertThat(answer(a.post(CHAT, caller, same))).isEqualTo("answer-9");

                    registry.replaceChatPolicy(
                            team,
                            chat.id(),
                            new LlmRegistry.ChatPolicy(
                                    1,
                                    null,
                                    60,
                                    null,
                                    null,
                                    settings,
                                    null,
                                    null,
                                    null,
                                    LlmRegistry.CacheBackend.REDIS));
                    assertThat(answer(b.post(CHAT, caller, same))).isEqualTo("answer-10");
                    registry.updateProvider(backend, true, "rotated-key");
                    assertThat(answer(a.post(CHAT, caller, same))).isEqualTo("answer-11");

                    // The same database policy cannot fall back to its old memory value during a Redis outage.
                    redis.stop();
                    var outage = a.post(CHAT, caller, same);
                    assertThat(answer(outage)).isEqualTo("answer-12");
                    assertThat(outage.headers().firstValue("x-clever-cache")).isEmpty();
                    assertThat(answer(a.post(CHAT, caller, same))).isEqualTo("answer-13");
                }
            }
        }
    }

    @Test
    @Timeout(45)
    void sharesSemanticEntriesAcrossInstancesWithinTheCurrentPartitionAndExpiry(@TempDir Path temp) throws Exception {
        String binary = System.getenv("CLEVER_TEST_REDIS_VECTOR_SERVER");
        String search = System.getenv("CLEVER_TEST_REDIS_SEARCH_MODULE");
        assumeTrue(
                binary != null && !binary.isBlank() && search != null && !search.isBlank(),
                "Set paths to a disposable Redis 8 server and its Search module");
        try (var redis = new RedisFixture(binary, temp, search);
                var firstCache = redis.cache("vector-shared");
                var secondCache = redis.cache("vector-shared");
                var separateCache = redis.cache("vector-separate");
                var redisReader = redis.client();
                var provider = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            try (var db = new HikariDataSource(config);
                    var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("vector-fixture-owner", null, null, "hash", false, List.of());
                var team = identities
                        .createTeam("vector-fixture-team", "", owner.id(), List.of())
                        .id();
                var cipher =
                        SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
                var registry = new JdbcLlmRegistry(db, cipher);
                var backend = registerProvider(registry, team, provider.endpoint(), "chat-wire");
                var vectorWire = registerProvider(registry, team, provider.endpoint(), "embed-wire");
                var chat = registerModel(registry, backend, "chat", LlmRegistry.Capability.CHAT);
                var vector = registerModel(registry, vectorWire, "embedding", LlmRegistry.Capability.EMBEDDINGS);
                String caller = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                String other = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        JWT,
                        new JdbcApiTokenStore(db),
                        identities,
                        new SessionTokenService(new JdbcSessionTokenStore(db)));
                var access = new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
                var settings = new LlmSemanticChatCache.Settings(vector.id(), 0.98);
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(
                                0, null, 60, null, null, settings, null, null, null, LlmRegistry.CacheBackend.REDIS));

                try (var a = withCache(access, adapter, firstCache);
                        var b = withCache(access, adapter, secondCache);
                        var separate = withCache(access, adapter, separateCache)) {
                    String initial = prompt("first semantic request");
                    var first = a.post(CHAT, caller, initial);
                    assertThat(answer(first)).isEqualTo("answer-1");
                    assertThat(first.headers().firstValue("x-clever-cache")).contains("miss");
                    var exactKeys = redisReader.keys("clever:llm-exact:v1:vector-shared:*");
                    var docs = redisReader.keys("clever:llm-vector:v1:vector-shared:slot:*");
                    assertThat(exactKeys).hasSize(1);
                    assertThat(docs).hasSize(1);
                    String exactKey = exactKeys.iterator().next();
                    String vectorKey = docs.iterator().next();
                    assertThat(redisReader.pexpireTime(vectorKey)).isEqualTo(redisReader.pexpireTime(exactKey));

                    var similar = b.post(CHAT, caller, prompt("same vector but different text"));
                    assertThat(answer(similar)).isEqualTo("answer-1");
                    assertThat(similar.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                    assertThat(provider.chatCalls.get()).isOne();
                    assertThat(provider.embeddingCalls.get()).isEqualTo(2);
                    var promoted = a.post(CHAT, caller, prompt("same vector but different text"));
                    assertThat(answer(promoted)).isEqualTo("answer-1");
                    assertThat(promoted.headers().firstValue("x-clever-cache")).contains("hit");
                    assertThat(provider.embeddingCalls.get()).isEqualTo(2);
                    var fills = redisReader.keys("clever:llm-exact:v1:vector-shared:*");
                    assertThat(fills).hasSize(2);
                    for (String fill : fills) {
                        assertThat(redisReader.pexpireTime(fill)).isEqualTo(redisReader.pexpireTime(exactKey));
                    }

                    var anotherCaller = b.post(CHAT, other, prompt("same vector but different text"));
                    assertThat(answer(anotherCaller)).isEqualTo("answer-2");
                    assertThat(anotherCaller.headers().firstValue("x-clever-cache"))
                            .contains("miss");
                    var anotherDeployment = separate.post(CHAT, caller, prompt("same vector but different text"));
                    assertThat(answer(anotherDeployment)).isEqualTo("answer-3");
                    assertThat(anotherDeployment.headers().firstValue("x-clever-cache"))
                            .contains("miss");

                    assertThat(redisReader.del(exactKey)).isOne();
                    var evicted = b.post(CHAT, caller, prompt("exact reply evicted independently"));
                    assertThat(answer(evicted)).isEqualTo("answer-4");
                    assertThat(evicted.headers().firstValue("x-clever-cache")).contains("miss");
                    var unrelated = a.post(CHAT, caller, prompt("unrelated topic"));
                    assertThat(answer(unrelated)).isEqualTo("answer-5");
                    assertThat(unrelated.headers().firstValue("x-clever-cache")).contains("miss");

                    int before = provider.embeddingCalls.get();
                    var bypass = b.post(
                            CHAT,
                            caller,
                            prompt("skip both caches"),
                            Map.of("Cache-Control", List.of("no-cache, no-store")));
                    assertThat(answer(bypass)).isEqualTo("answer-6");
                    assertThat(bypass.headers().firstValue("x-clever-cache")).contains("bypass");
                    assertThat(provider.embeddingCalls.get()).isEqualTo(before);

                    registry.replaceChatPolicy(
                            team,
                            chat.id(),
                            new LlmRegistry.ChatPolicy(
                                    1,
                                    null,
                                    60,
                                    null,
                                    null,
                                    settings,
                                    null,
                                    null,
                                    null,
                                    LlmRegistry.CacheBackend.REDIS));
                    var revised = a.post(CHAT, caller, prompt("revised policy vector"));
                    assertThat(answer(revised)).isEqualTo("answer-7");
                    registry.updateProvider(vectorWire, true, "rotated-embedding-key");
                    var rotated = b.post(CHAT, caller, prompt("rotated embedding vector"));
                    assertThat(answer(rotated)).isEqualTo("answer-8");
                }
            }
        }
    }

    private static NettyHttp1TestServer withCache(
            LlmCallerAccess access, OpenAiChatAdapter adapter, LlmRedisReplyStore redis) throws Exception {
        var router = new Router();
        new OpenAiApi(access, adapter, LIMIT, LIMIT, null, TelemetryTracer.disabled(), new LlmChatGuardrails(), redis)
                .register(router);
        return new NettyHttp1TestServer(router);
    }

    private static final class RedisFixture implements AutoCloseable {
        private static final String USER = "clever-fixture";
        private static final String PASSWORD = "test-only-redis-password";
        private final Process server;
        private final int port;
        private final SslOptions tls;

        RedisFixture(String binary, Path temp) throws Exception {
            this(binary, temp, null);
        }

        RedisFixture(String binary, Path temp, String search) throws Exception {
            Path cert = temp.resolve("redis.crt");
            Path key = temp.resolve("redis.key");
            Path trust = temp.resolve("trust.p12");
            Path acl = temp.resolve("redis.acl");
            String vectorAccess = search == null
                    ? ""
                    : " ~clever:llm-vector:* +ft.create +ft.info +ft.search"
                            + " +hset +pexpiretime +pexpireat +multi +exec +discard +watch +unwatch +del";
            Files.writeString(
                    acl,
                    "user default off\nuser " + USER + " on >" + PASSWORD
                            + " ~clever:llm-exact:* +get +getrange +set +ping +keys +pttl +psetex +client|setinfo"
                            + vectorAccess + "\n");
            run(
                    temp,
                    "openssl",
                    "req",
                    "-x509",
                    "-newkey",
                    "rsa:2048",
                    "-nodes",
                    "-days",
                    "1",
                    "-keyout",
                    key.toString(),
                    "-out",
                    cert.toString(),
                    "-subj",
                    "/CN=localhost",
                    "-addext",
                    "subjectAltName=DNS:localhost");
            run(
                    temp,
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-importcert",
                    "-noprompt",
                    "-alias",
                    "fixture-redis",
                    "-file",
                    cert.toString(),
                    "-keystore",
                    trust.toString(),
                    "-storetype",
                    "PKCS12",
                    "-storepass",
                    PASSWORD);
            tls = SslOptions.builder()
                    .truststore(trust.toFile(), PASSWORD.toCharArray())
                    .build();
            try (var network = new ServerSocket(0, 1, java.net.InetAddress.ofLiteral("127.0.0.1"))) {
                port = network.getLocalPort();
            }
            var command = new ArrayList<>(List.of(
                    binary,
                    "--port",
                    "0",
                    "--tls-port",
                    Integer.toString(port),
                    "--tls-cert-file",
                    cert.toString(),
                    "--tls-key-file",
                    key.toString(),
                    "--tls-ca-cert-file",
                    cert.toString(),
                    "--tls-auth-clients",
                    "no",
                    "--bind",
                    "127.0.0.1",
                    "--protected-mode",
                    "yes",
                    "--dir",
                    temp.toString(),
                    "--aclfile",
                    acl.toString(),
                    "--appendonly",
                    "no",
                    "--save",
                    ""));
            if (search != null) command.addAll(List.of("--loadmodule", search));
            server = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(temp.resolve("redis.log").toFile())
                    .start();
            try (var probe = client()) {
                long deadline = System.nanoTime() + TIMEOUT.toNanos();
                while (server.isAlive() && deadline - System.nanoTime() > 0) {
                    try {
                        if ("PONG".equals(probe.ping())) return;
                    } catch (JedisException starting) {
                        Thread.sleep(25);
                    }
                }
                throw new IOException("Disposable Redis did not start");
            } catch (Exception failure) {
                stop();
                throw failure;
            }
        }

        private static void run(Path temp, String... command) throws Exception {
            var process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(
                            temp.resolve("fixture-tools.log").toFile()))
                    .start();
            try {
                if (!process.waitFor(8, TimeUnit.SECONDS) || process.exitValue() != 0)
                    throw new IOException("Redis TLS fixture setup failed");
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }

        LlmRedisReplyStore cache(String namespace) {
            return cache(namespace, "localhost", PASSWORD);
        }

        LlmRedisReplyStore cache(String namespace, String host, String password) {
            return LlmRedisReplyStore.open("rediss://" + host + ":" + port, namespace, USER, password, tls);
        }

        RedisClient client() {
            var pool = new GenericObjectPoolConfig<Connection>();
            pool.setJmxEnabled(false);
            pool.setEvictionPolicy(new DefaultEvictionPolicy<>());
            return RedisClient.builder()
                    .poolConfig(pool)
                    .hostAndPort("localhost", port)
                    .clientConfig(DefaultJedisClientConfig.builder()
                            .serverDefaultProtocol()
                            .sslOptions(tls)
                            .connectionTimeoutMillis(200)
                            .socketTimeoutMillis(200)
                            .user(USER)
                            .password(PASSWORD)
                            .build())
                    .build();
        }

        void stop() throws Exception {
            if (!server.isAlive()) return;
            server.destroy();
            if (!server.waitFor(3, TimeUnit.SECONDS)) {
                server.destroyForcibly();
                if (!server.waitFor(3, TimeUnit.SECONDS)) throw new IOException("Disposable Redis did not stop");
            }
        }

        @Override
        public void close() throws Exception {
            stop();
        }
    }

    private static LlmRegistry.Provider registerProvider(
            JdbcLlmRegistry registry, String team, String endpoint, String name) throws Exception {
        var result = new LlmRegistry.Provider(id(), team, name, endpoint, "openai", true, true, 0);
        registry.createProvider(result, "fixture-" + name);
        return result;
    }

    private static LlmRegistry.Model registerModel(
            JdbcLlmRegistry registry, LlmRegistry.Provider provider, String name, LlmRegistry.Capability capability)
            throws Exception {
        var model = new LlmRegistry.Model(
                id(), provider.teamId(), name, provider.id(), "native-" + name, true, 0, capability);
        registry.createModel(model);
        return model;
    }

    private static String token(JdbcLlmRegistry registry, String user, String team, Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var record = new ApiTokenRecord(
                id(), user, "fixture-" + id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(record, models);
        return JWT.issueApiToken(record);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static String prompt(String text) {
        var body = JSON.createObjectNode().put("model", "chat");
        body.putArray("messages").addObject().put("role", "user").put("content", text);
        return body.toString();
    }

    private static JsonNode json(HttpResponse<String> reply) {
        return JSON.readTree(reply.body());
    }

    private static String answer(HttpResponse<String> reply) {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
        return json(reply)
                .path("choices")
                .get(0)
                .path("message")
                .path("content")
                .textValue();
    }

    private static final class Provider implements AutoCloseable {
        private final AtomicInteger chatCalls = new AtomicInteger();
        private final AtomicInteger embeddingCalls = new AtomicInteger();
        private final AtomicInteger inspectionCount = new AtomicInteger();
        private final AtomicInteger moderationCalls = new AtomicInteger();
        private final AtomicInteger moderationStatus = new AtomicInteger(200);
        private final AtomicReference<JsonNode> moderationRequest = new AtomicReference<>();
        private final AtomicReference<Runnable> moderationBeforeReply = new AtomicReference<>();
        private final AtomicReference<String> flagged = new AtomicReference<>();
        private final AtomicReference<String> delayedInspection = new AtomicReference<>();
        private final AtomicReference<String> inspectorAuth = new AtomicReference<>();
        private final AtomicReference<Boolean> probeWasPendingWhenChatRan = new AtomicReference<>(false);
        private final CountDownLatch probeEntered = new CountDownLatch(1);
        private final CountDownLatch releaseProbe = new CountDownLatch(1);
        private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpServer http;

        private Provider() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.setExecutor(workers);
            http.createContext(CHAT, this::chat);
            http.createContext("/v1/embeddings", this::embed);
            http.createContext("/analyze", this::inspect);
            http.createContext("/v1/moderations", this::moderate);
            http.start();
        }

        String origin() {
            return "http://127.0.0.1:" + http.getAddress().getPort();
        }

        String endpoint() {
            return origin() + "/v1";
        }

        void chat(HttpExchange exchange) throws IOException {
            try (exchange) {
                var received = read(exchange);
                String text = received.path("messages").get(0).path("content").stringValue(null);
                if ("slow embedding".equals(text)) {
                    probeWasPendingWhenChatRan.set(probeEntered.getCount() == 0 && releaseProbe.getCount() == 1);
                    releaseProbe.countDown();
                }
                int count = chatCalls.incrementAndGet();
                var output = JSON.createObjectNode()
                        .put("object", "chat.completion")
                        .put("id", "provider-" + count)
                        .put("created", 1)
                        .put("model", "native-chat");
                output.putArray("choices")
                        .addObject()
                        .put("index", 0)
                        .put("finish_reason", "stop")
                        .putObject("message")
                        .put("role", "assistant")
                        .put("content", "answer-" + count);
                output.putObject("usage")
                        .put("prompt_tokens", 2)
                        .put("completion_tokens", 1)
                        .put("total_tokens", 3);
                send(exchange, output);
            }
        }

        void embed(HttpExchange exchange) throws IOException {
            try (exchange) {
                String text = read(exchange).path("input").textValue();
                embeddingCalls.incrementAndGet();
                if ("slow embedding".equals(text)) {
                    probeEntered.countDown();
                    try {
                        if (!releaseProbe.await(4, TimeUnit.SECONDS)) return;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                var response = JSON.createObjectNode().put("object", "list").put("model", "native-embedding");
                var vector = response.putArray("data")
                        .addObject()
                        .put("index", 0)
                        .put("object", "embedding")
                        .putArray("embedding");
                if ("unrelated topic".equals(text) || "new uncached topic".equals(text))
                    vector.add(0).add(1);
                else vector.add(1).add("clear question".equals(text) ? 0 : 0.05);
                response.putObject("usage").put("prompt_tokens", 2).put("total_tokens", 2);
                send(exchange, response);
            }
        }

        void inspect(HttpExchange exchange) throws IOException {
            try (exchange) {
                inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                String text = read(exchange).path("text").textValue();
                inspectionCount.incrementAndGet();
                if (text.equals(delayedInspection.getAndUpdate(current -> text.equals(current) ? null : current))) {
                    try {
                        Thread.sleep(1_100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                var spans = JSON.createArrayNode();
                if (text.equals(flagged.get()))
                    spans.addObject()
                            .put("entity_type", "PERSON")
                            .put("start", 0)
                            .put("end", text.codePointCount(0, text.length()))
                            .put("score", 0.95);
                send(exchange, spans);
            }
        }

        void moderate(HttpExchange exchange) throws IOException {
            try (exchange) {
                moderationCalls.incrementAndGet();
                inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var request = read(exchange);
                moderationRequest.set(request);
                var update = moderationBeforeReply.getAndSet(null);
                if (update != null) update.run();
                if (moderationStatus.get() != 200) {
                    exchange.sendResponseHeaders(moderationStatus.get(), -1);
                    return;
                }
                var response = JSON.createObjectNode();
                var result = response.putArray("results");
                var input = request.path("input");
                if (input.isArray())
                    input.forEach(text -> result.addObject().put("flagged", "flag".equals(text.asText())));
                else if ("wrong-verdict".equals(input.asText()))
                    result.addObject().put("flagged", "false");
                else result.addObject().put("flagged", "flag".equals(input.asText()));
                send(exchange, response);
            }
        }

        private static JsonNode read(HttpExchange exchange) throws IOException {
            return JSON.readTree(exchange.getRequestBody().readAllBytes());
        }

        private static void send(HttpExchange exchange, JsonNode response) throws IOException {
            byte[] body = JSON.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }

        @Override
        public void close() {
            releaseProbe.countDown();
            http.stop(0);
            workers.close();
        }
    }
}
