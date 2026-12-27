package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.JdbcStoreContext;
import icu.funkye.clever.persistence.LlmJdbcModule;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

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
                    LlmUrlRewrites.configure(router, LlmUrlRewritesTest.CHAT);
                    try (var gateway = new NettyHttp1TestServer(router)) {
                        for (String changedPrompt :
                                List.of("policy changed during inspection", "malformed policy change")) {
                            var initial = registry.chatPolicy(team, chat.id());
                            fixture.presidioBeforeReply.set(() -> {
                                try {
                                    registry.replaceChatPolicy(
                                            team,
                                            chat.id(),
                                            new LlmRegistry.ChatPolicy(
                                                    initial.version(),
                                                    null,
                                                    61,
                                                    external,
                                                    AUTHORIZATION.substring(7),
                                                    semantic));
                                } catch (SQLException e) {
                                    throw new IllegalStateException(e);
                                }
                            });
                            int inspections = fixture.inspectionCount.get();
                            var stale = gateway.post(CHAT, caller, prompt(changedPrompt));
                            assertThat(registry.chatPolicy(team, chat.id()).version())
                                    .isGreaterThan(initial.version());
                            assertThat(stale.statusCode())
                                    .as("%s: %s", changedPrompt, stale.body())
                                    .isEqualTo(409);
                            assertThat(json(stale).at("/error/code").asText()).isEqualTo("chat_policy_changed");
                            assertThat(fixture.inspectionCount)
                                    .as(changedPrompt)
                                    .hasValue(inspections + 1);
                            assertThat(fixture.chatCalls).as(changedPrompt).hasValue(0);
                            assertThat(fixture.embeddingCalls).as(changedPrompt).hasValue(0);
                        }

                        String history =
                                """
                                {"model":"chat","messages":[{"role":"system","content":"private instruction"},
                                {"role":"user","content":"question"}]}
                                """;
                        assertThat(gateway.post(CHAT, caller, history).statusCode())
                                .isEqualTo(200);
                        assertThat(fixture.embeddingCalls).hasValue(0);
                        String blocks =
                                """
                                {"model":"chat","messages":[{"role":"user","content":"earlier"},
                                 {"role":"assistant","content":"answer"},
                                 {"role":"user","content":[{"type":"text","text":"block "},
                                  {"type":"text","text":"question"}]}]}
                                """;
                        int beforeDefault = fixture.chatCalls.get();
                        assertThat(gateway.post(CHAT, caller, blocks).headers().firstValue("x-clever-cache"))
                                .isEmpty();
                        assertThat(gateway.post(CHAT, caller, blocks).headers().firstValue("x-clever-cache"))
                                .isEmpty();
                        assertThat(fixture.chatCalls).hasValue(beforeDefault + 2);
                        assertThat(fixture.embeddingCalls).hasValue(0);
                        var current = registry.chatPolicy(team, chat.id());
                        var enabled = LlmSemanticChatCache.Settings.parse(
                                semantic.toJson().put("include_history", true));
                        registry.replaceChatPolicy(
                                team,
                                chat.id(),
                                new LlmRegistry.ChatPolicy(
                                        current.version(), null, 60, external, AUTHORIZATION.substring(7), enabled));
                        fixture.chatCalls.set(0);
                        fixture.embeddingCalls.set(0);
                        var firstBlock = gateway.post(CHAT, caller, blocks);
                        assertThat(firstBlock.statusCode())
                                .as(firstBlock.body())
                                .isEqualTo(200);
                        assertThat(fixture.chatCalls).hasValue(1);
                        assertThat(fixture.embeddingCalls).hasValue(1);
                        try (var exports = new LlmCloudUsageCapture(transport, usage, true)) {
                            var exactBlock = gateway.post(CHAT, caller, blocks);
                            assertThat(exactBlock.headers().firstValue("x-clever-cache"))
                                    .contains("hit");
                            assertThat(fixture.embeddingCalls).hasValue(1);
                            var similarBlock = gateway.post(CHAT, caller, blocks.replace("question", "similar"));
                            assertThat(similarBlock.headers().firstValue("x-clever-cache"))
                                    .contains("semantic-hit");
                            assertThat(fixture.chatCalls).hasValue(1);
                            assertThat(gateway.post(CHAT, other, blocks.replace("question", "similar"))
                                            .headers()
                                            .firstValue("x-clever-cache"))
                                    .isEmpty();
                            assertThat(fixture.chatCalls).hasValue(2);
                            fixture.flagged.set("block blocked-text");
                            int embedsBeforeBlock = fixture.embeddingCalls.get();
                            var blockedBlock = gateway.post(CHAT, caller, blocks.replace("question", "blocked-text"));
                            assertThat(blockedBlock.statusCode())
                                    .as(blockedBlock.body())
                                    .isEqualTo(422);
                            assertThat(fixture.embeddingCalls).hasValue(embedsBeforeBlock);
                            assertThat(fixture.chatCalls).hasValue(2);
                            // Two embedding lookups and the other caller's generation still settle normally.
                            var uploaded = exports.finish(5);
                            assertThat(uploaded)
                                    .filteredOn(n -> "cache_hit"
                                            .equals(n.path("event_type").asText()))
                                    .allSatisfy(n -> {
                                        assertThat(n.path("saved_total_tokens").longValue())
                                                .isEqualTo(3);
                                        assertThat(n.has("total_tokens")).isFalse();
                                        assertThat(n.toString())
                                                .doesNotContain(caller, "block", "question", "similar", "answer");
                                    })
                                    .extracting(n -> n.path("cache_layer").asText())
                                    .containsExactlyInAnyOrder("exact", "semantic");
                            assertThat(uploaded)
                                    .filteredOn(n -> n.has("total_tokens"))
                                    .extracting(n -> n.path("total_tokens").longValue())
                                    .containsExactlyInAnyOrder(2L, 2L, 3L);
                        }
                        fixture.flagged.set(null);
                        int chatCallsBeforeSplit = fixture.chatCalls.get();
                        int embeddingsBeforeSplit = fixture.embeddingCalls.get();
                        var splitSurrogate = gateway.post(
                                CHAT,
                                caller,
                                blocks.replace("block ", "a\\uD83D").replace("question", "\\uDE03b"));
                        assertThat(splitSurrogate.statusCode())
                                .as(splitSurrogate.body())
                                .isEqualTo(200);
                        assertThat(splitSurrogate.headers().allValues("x-clever-cache"))
                                .as(splitSurrogate.body())
                                .isEmpty();
                        assertThat(fixture.chatCalls.get() - chatCallsBeforeSplit)
                                .isEqualTo(1);
                        assertThat(fixture.embeddingCalls.get() - embeddingsBeforeSplit)
                                .isZero();
                        // #447: an invalid array stop bypasses the enabled cache too.
                        int chatCallsBeforeStop = fixture.chatCalls.get();
                        int embeddingsBeforeStop = fixture.embeddingCalls.get();
                        var invalidStop = gateway.post(
                                CHAT, caller, blocks.replace("\"model\":", "\"stop\":[\"ok\",\"\\uDC00\"],\"model\":"));
                        assertThat(invalidStop.statusCode())
                                .as(invalidStop.body())
                                .isEqualTo(200);
                        assertThat(invalidStop.headers().allValues("x-clever-cache"))
                                .as(invalidStop.body())
                                .isEmpty();
                        assertThat(fixture.chatCalls.get() - chatCallsBeforeStop)
                                .isEqualTo(1);
                        assertThat(fixture.embeddingCalls.get() - embeddingsBeforeStop)
                                .isZero();
                        fixture.chatCalls.set(0);
                        fixture.embeddingCalls.set(0);
                        exercise(gateway, fixture, registry, vectorProvider, usage, caller, other, chatOnly);

                        // #447: a provider credential rotated while a cached reply is inspected must deny that reply.
                        registry.replaceChatPolicy(
                                team,
                                chat.id(),
                                new LlmRegistry.ChatPolicy(
                                        registry.chatPolicy(team, chat.id()).version(),
                                        null,
                                        60,
                                        external,
                                        AUTHORIZATION.substring(7),
                                        null));
                        String rotated = prompt("rotation test");
                        var warmReply = gateway.post(CHAT, caller, rotated);
                        assertThat(warmReply.statusCode()).as(warmReply.body()).isEqualTo(200);
                        // Debug cache headers are off by default, so a plain miss reports no header.
                        assertThat(warmReply.headers().firstValue("x-clever-cache"))
                                .isEmpty();
                        String warmAnswer = answer(warmReply);
                        int beforeRotation = fixture.chatCalls.get();
                        try (var replays = new LlmCloudUsageCapture(transport, usage, true)) {
                            // The reply is served from the cache before any inspection hook is installed.
                            var warmHit = gateway.post("/chat", caller, rotated);
                            assertThat(warmHit.headers().firstValue("x-clever-cache"))
                                    .contains("hit");
                            assertThat(answer(warmHit)).isEqualTo(warmAnswer);
                            assertThat(fixture.chatCalls).hasValue(beforeRotation);
                            fixture.presidioBeforeReply.set(() -> {
                                fixture.presidioBeforeReply.set(() -> {
                                    try {
                                        registry.updateProvider(provider, true, "rotated-key");
                                    } catch (SQLException e) {
                                        throw new IllegalStateException(e);
                                    }
                                });
                            });
                            var denied = gateway.post(CHAT, caller, rotated);
                            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
                            assertThat(json(denied).at("/error/code").asText()).isEqualTo("model_access_denied");
                            assertThat(denied.body()).doesNotContain(warmAnswer);
                            assertThat(fixture.chatCalls).hasValue(beforeRotation);
                            // Rejected replays must not be counted even if their underlying entry was a match.
                            var accepted = replays.finish(1).getFirst();
                            assertThat(accepted.path("cache_layer").asText()).isEqualTo("exact");
                            assertThat(accepted.toString())
                                    .doesNotContain(caller, "rotated-key", warmAnswer, "rotation test");
                        }
                        var fresh = gateway.post(CHAT, caller, rotated);
                        assertThat(fresh.statusCode()).as(fresh.body()).isEqualTo(200);
                        assertThat(answer(fresh)).isNotEqualTo(warmAnswer);
                        assertThat(fixture.chatCalls).hasValue(beforeRotation + 1);
                    }
                }
            }
        }
    }

    @Test
    @Timeout(30)
    void openAiModerationUsesTheGuardrailRevisionAndEncryptedCredential() throws Exception {
        exerciseModeration(LlmExternalChatInspector.Backend.OPENAI_MODERATION);
    }

    @Test
    @Timeout(30)
    void lakeraRechecksWarmChatAndFencesPolicyChanges() throws Exception {
        exerciseModeration(LlmExternalChatInspector.Backend.LAKERA);
    }

    @Test
    @Timeout(30)
    void presidioPipelineSeparatesCredentialScopeAndDeliveryFromPolicyManagement() throws Exception {
        exerciseModeration(LlmExternalChatInspector.Backend.PRESIDIO_PIPELINE);
    }

    @Test
    @Timeout(30)
    void customScreeningRevisesAndRechecksCachedAndStreamedContent() throws Exception {
        exerciseModeration(LlmExternalChatInspector.Backend.CUSTOM);
    }

    private static void exerciseModeration(LlmExternalChatInspector.Backend backend) throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        exerciseModeration(backend, StandardDatabaseDialect.H2, config);
    }

    private static void exerciseModeration(
            LlmExternalChatInspector.Backend backend, StandardDatabaseDialect dialect, HikariConfig config)
            throws Exception {
        try (var fixture = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var admin = HttpClient.newHttpClient()) {
            try (var db = new HikariDataSource(config);
                    var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT)) {
                new JdbcSchemaMigrator(db, dialect).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("moderation-owner-" + id(), null, null, "hash", false, List.of());
                String team = identities
                        .createTeam("moderation-team-" + id(), "", owner.id(), List.of())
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
                        transport,
                        targets,
                        URI.create(fixture.endpoint() + "/moderations"),
                        URI.create(fixture.origin() + "/v2/guard"),
                        URI.create(fixture.origin()));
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
                    if (backend == LlmExternalChatInspector.Backend.PRESIDIO_PIPELINE) {
                        verifyPresidioPipeline(gateway, fixture, admin, policy, manager, caller);
                        assertEncrypted(db, model.id(), "pipeline-rotated-key");
                        assertThat(registry.chatPolicy(team, model.id()).inspectorCredential())
                                .isEqualTo("pipeline-rotated-key");
                        return;
                    }
                    if (backend == LlmExternalChatInspector.Backend.CUSTOM) {
                        verifyScreening(gateway, fixture, admin, policy, manager, caller);
                        assertEncrypted(db, model.id(), "rotated-screening-key");
                        assertThat(registry.chatPolicy(team, model.id()).inspectorCredential())
                                .isEqualTo("rotated-screening-key");
                        return;
                    }
                    if (backend == LlmExternalChatInspector.Backend.LAKERA) {
                        verifyLakera(gateway, fixture, admin, policy, manager, caller);
                        assertEncrypted(db, model.id(), "scoped-lakera-key");
                        assertProjectBinding(db, registry, team, model.id());
                        return;
                    }
                    assertThat(json(gateway.get(path, manager))
                                    .path("cache_scope")
                                    .asText())
                            .isEqualTo("caller");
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
                    assertEncrypted(db, model.id(), "moderation-private-key");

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
                    String history = toolHistory("s\\u0061fe");
                    int beforeOutage = fixture.moderationCalls.get();
                    var refused = gateway.post(CHAT, caller, history);
                    assertThat(refused.statusCode()).isEqualTo(503);
                    assertThat(json(refused).at("/error/code").asText()).isEqualTo("guardrail_unavailable");
                    assertThat(fixture.moderationCalls).hasValue(beforeOutage + 1);
                    assertThat(fixture.moderationRequest.get().path("input"))
                            .isEqualTo(JSON.valueToTree(List.of("hello", "lookup", "{\"q\":\"safe\"}", "done")));
                    assertThat(fixture.chatCalls).hasValue(1);
                    configBody.put("version", 1);
                    var switchService = configBody.deepCopy();
                    var presidio = switchService
                            .putObject("external_guardrails")
                            .put("direction", "input")
                            .put("mode", "enforce")
                            .put("action", "block")
                            .put("endpoint", fixture.origin() + "/analyze")
                            .put("language", "en")
                            .put("timeout_ms", 1500);
                    presidio.putArray("entities").add("EMAIL_ADDRESS");
                    // Switching backends cannot silently send the stored OpenAI key to an analyzer.
                    assertThat(putPolicy(admin, policy, manager, switchService).statusCode())
                            .isEqualTo(400);
                    presidio.putNull("credential");
                    presidio.withArray("entities").add("EMAIL_ADDRESS");
                    assertThat(putPolicy(admin, policy, manager, switchService).statusCode())
                            .isEqualTo(400);
                    assertThat(fixture.inspectionCount.get()).isZero();
                    assertThat(registry.chatPolicy(team, model.id()).inspectorCredential())
                            .isEqualTo("moderation-private-key");
                    external.remove("credential");
                    external.put("fail_open", true);
                    assertThat(putPolicy(admin, policy, manager, configBody).statusCode())
                            .isEqualTo(200);
                    assertThat(answer(gateway.post(CHAT, caller, prompt("unavailable"))))
                            .isEqualTo("answer-2");
                    assertThat(answer(gateway.post(CHAT, caller, history))).isEqualTo("answer-3");
                    assertThat(fixture.moderationCalls).hasValue(beforeOutage + 3);
                    assertThat(fixture.chatCalls).hasValue(3);
                    // A service failure can be bypassed. An over-limit input must still stop locally.
                    assertThat(gateway.post(CHAT, caller, toolHistory("x".repeat(16_385)))
                                    .statusCode())
                            .isEqualTo(503);
                    assertThat(fixture.moderationCalls).hasValue(beforeOutage + 3);
                    assertThat(fixture.chatCalls).hasValue(3);
                    fixture.moderationStatus.set(200);

                    var malformed = gateway.post(CHAT, caller, prompt("wrong-verdict"));
                    assertThat(answer(malformed)).isEqualTo("answer-4");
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
                            .isEqualTo("answer-5");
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
                    assertThat(fixture.chatCalls.get()).isEqualTo(5);

                    var scoped = JSON.createObjectNode()
                            .put(
                                    "version",
                                    registry.chatPolicy(team, model.id()).version())
                            .putNull("guardrails")
                            .put("cache_ttl_seconds", 0)
                            .put("cache_scope", "team");
                    var scopedReply = putPolicy(admin, policy, manager, scoped);
                    assertThat(scopedReply.statusCode()).isEqualTo(200);
                    assertThat(json(scopedReply).path("cache_scope").asText()).isEqualTo("team");
                    assertThat(registry.chatPolicy(team, model.id()).cacheScope())
                            .isEqualTo(LlmRegistry.CacheScope.TEAM);
                    assertThat(json(gateway.get(path, manager))
                                    .path("cache_scope")
                                    .asText())
                            .isEqualTo("team");
                    var malformedScope = scoped.deepCopy()
                            .put(
                                    "version",
                                    registry.chatPolicy(team, model.id()).version())
                            .put("cache_scope", "tenant");
                    assertThat(putPolicy(admin, policy, manager, malformedScope).statusCode())
                            .isEqualTo(400);
                    assertThat(registry.chatPolicy(team, model.id()).cacheScope())
                            .isEqualTo(LlmRegistry.CacheScope.TEAM);
                    var nullScope = scoped.deepCopy()
                            .put(
                                    "version",
                                    registry.chatPolicy(team, model.id()).version())
                            .putNull("cache_scope");
                    assertThat(putPolicy(admin, policy, manager, nullScope).statusCode())
                            .isEqualTo(400);
                    assertThat(registry.chatPolicy(team, model.id()).cacheScope())
                            .isEqualTo(LlmRegistry.CacheScope.TEAM);
                    var booleanScope = scoped.deepCopy()
                            .put(
                                    "version",
                                    registry.chatPolicy(team, model.id()).version())
                            .put("cache_scope", true);
                    assertThat(putPolicy(admin, policy, manager, booleanScope).statusCode())
                            .isEqualTo(400);
                    assertThat(registry.chatPolicy(team, model.id()).cacheScope())
                            .isEqualTo(LlmRegistry.CacheScope.TEAM);
                    var staleScope = scoped.deepCopy()
                            .put(
                                    "version",
                                    registry.chatPolicy(team, model.id()).version() - 1)
                            .put("cache_scope", "caller");
                    assertThat(putPolicy(admin, policy, manager, staleScope).statusCode())
                            .isEqualTo(409);
                    assertThat(registry.chatPolicy(team, model.id()).cacheScope())
                            .isEqualTo(LlmRegistry.CacheScope.TEAM);
                    scoped.put("version", registry.chatPolicy(team, model.id()).version())
                            .remove("cache_scope");
                    var retained = putPolicy(admin, policy, manager, scoped);
                    assertThat(retained.statusCode()).isEqualTo(200);
                    assertThat(json(retained).path("cache_scope").asText()).isEqualTo("team");
                    assertThat(registry.chatPolicy(team, model.id()).cacheScope())
                            .isEqualTo(LlmRegistry.CacheScope.TEAM);
                    scoped.put("version", registry.chatPolicy(team, model.id()).version())
                            .put("cache_scope", "caller");
                    var reset = putPolicy(admin, policy, manager, scoped);
                    assertThat(reset.statusCode()).isEqualTo(200);
                    assertThat(json(reset).path("cache_scope").asText()).isEqualTo("caller");
                    assertThat(registry.chatPolicy(team, model.id()).cacheScope())
                            .isEqualTo(LlmRegistry.CacheScope.CALLER);
                    long version = registry.chatPolicy(team, model.id()).version();
                    verifyOptInModeration(gateway, fixture, admin, policy, manager, caller, version);
                    assertEncrypted(db, model.id(), "moderation-compat-key");
                    assertThat(registry.chatPolicy(team, model.id()).version()).isEqualTo(version + 1);
                }
            }
        }
    }

    private static void verifyOptInModeration(
            NettyHttp1TestServer gateway,
            Provider fixture,
            HttpClient admin,
            URI policy,
            String manager,
            String caller,
            long revision)
            throws Exception {
        var seen = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var response = new AtomicReference<>("allow");
        var models = new java.util.concurrent.CopyOnWriteArrayList<String>();
        fixture.http.createContext("/moderation-compat/moderations", exchange -> {
            try (exchange) {
                fixture.inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var req = Provider.read(exchange);
                String text = req.path("input").asText();
                seen.add(text);
                models.add(req.path("model").asText());
                boolean output = text.startsWith("answer-") || "split-marker".equals(text);
                var reply = JSON.createObjectNode();
                if (!output || !"unavailable".equals(response.get())) {
                    boolean block = output ? "deny".equals(response.get()) : "stop".equals(text);
                    reply.putArray("results")
                            .addObject()
                            .put("flagged", false)
                            .putObject("category_scores")
                            .put("violence", block ? 0.50 : 0.49);
                }
                Provider.send(exchange, reply);
            }
        });
        int previous = fixture.chatCalls.get();
        var body = JSON.createObjectNode()
                .put("version", revision)
                .putNull("guardrails")
                .put("cache_ttl_seconds", 60);
        var external = LlmScreeningServiceTest.openAiOptions();
        body.set("external_guardrails", external);
        var settings = external.withObjectProperty("moderation");
        settings.put("endpoint", "https://127.0.0.1/moderation-compat")
                .put("model", "safety-v2")
                .putObject("category_thresholds")
                .put("violence", 0.5);
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("credential", "moderation-compat-key");
        settings.put("endpoint", "https://127.0.0.2/moderation-compat");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        settings.put("endpoint", "https://127.0.0.1/moderation-compat");
        var saved = putPolicy(admin, policy, manager, body);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).doesNotContain("moderation-compat-key");
        assertThat(json(saved)
                        .at("/external_guardrails/moderation/category_thresholds/violence")
                        .asDouble())
                .isEqualTo(0.5);
        external.remove("credential");
        body.put("version", revision + 1);
        settings.put("endpoint", "https://127.0.0.1/another");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        assertThat(gateway.post(CHAT, null, prompt("test")).statusCode()).isEqualTo(401);
        assertThat(seen).isEmpty();
        assertThat(gateway.post(CHAT, caller, prompt("stop")).statusCode()).isEqualTo(422);
        assertThat(fixture.chatCalls).hasValue(previous);
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer moderation-compat-key");
        var warm = prompt("allow");
        String expected = "answer-" + (previous + 1);
        assertThat(answer(gateway.post(CHAT, caller, warm))).isEqualTo(expected);
        assertThat(gateway.post(CHAT, caller, warm).headers().firstValue("x-clever-cache"))
                .contains("hit");
        response.set("deny");
        var denied = gateway.post(CHAT, caller, warm);
        assertThat(denied.statusCode()).isEqualTo(422);
        assertThat(denied.body()).contains("guardrail_blocked").doesNotContain(expected, "moderation-compat-key");
        assertThat(seen).containsExactly("stop", "allow", expected, "allow", expected, "allow", expected);
        assertThat(fixture.chatCalls).hasValue(previous + 1);
        response.set("unavailable");
        var unavailable = gateway.post(CHAT, caller, prompt("fresh"));
        assertThat(unavailable.statusCode()).isEqualTo(502);
        assertThat(unavailable.body()).contains("guardrail_unavailable").doesNotContain("answer-");
        var stream = ((ObjectNode) JSON.readTree(prompt("stream")))
                .put("stream", true)
                .toString();
        assertThat(gateway.post(CHAT, caller, stream).body())
                .contains("guardrail_unavailable")
                .doesNotContain("split-", "marker", "[DONE]");
        response.set("deny");
        assertThat(gateway.post(CHAT, caller, stream).body())
                .contains("guardrail_blocked")
                .doesNotContain("split-", "marker", "[DONE]");
        assertThat(seen.getLast()).isEqualTo("split-marker");
        assertThat(models).containsOnly("safety-v2");
    }

    private static void verifyPresidioPipeline(
            NettyHttp1TestServer gateway, Provider fixture, HttpClient admin, URI policy, String manager, String caller)
            throws Exception {
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        fixture.http.createContext("/first/analyze", exchange -> {
            try (exchange) {
                fixture.inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                String text = Provider.read(exchange).path("text").asText();
                calls.add("analyze " + text);
                var hits = JSON.createArrayNode();
                if (text.equals("Ada") || text.equals("deny")) {
                    hits.addObject()
                            .put("entity_type", text.equals("Ada") ? "PERSON" : "EMAIL_ADDRESS")
                            .put("start", 0)
                            .put("end", 3)
                            .put("score", 0.95)
                            .put("recognizer_metadata", "internal");
                }
                Provider.send(exchange, hits);
            }
        });
        fixture.http.createContext("/second/anonymize", exchange -> {
            try (exchange) {
                var request = Provider.read(exchange);
                calls.add("mask " + request.path("text").asText());
                fixture.inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                if (request.at("/analyzer_results/0").has("recognizer_metadata")) throw new AssertionError();
                Provider.send(exchange, JSON.createObjectNode().put("text", "<PERSON>"));
            }
        });
        var body =
                JSON.createObjectNode().put("version", 0).putNull("guardrails").put("cache_ttl_seconds", 60);
        var external = PresidioPipelineTest.policy().put("credential", "pipeline-private-key");
        body.set("external_guardrails", external);
        var options = (ObjectNode) external.get("presidio");
        options.put("analyzer_url", "https://127.0.0.1/first");
        options.put("anonymizer_url", "https://127.0.0.2/second");
        var blocked = external.remove("credential");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.set("credential", blocked);
        options.put("anonymizer_url", "https://127.0.0.1/second");
        assertThat(putPolicy(admin, policy, caller, body).statusCode()).isIn(401, 403);
        var saved = putPolicy(admin, policy, manager, body);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("presidio_pipeline", "anonymizer_url").doesNotContain("pipeline-private-key");
        external.remove("credential");
        body.put("version", 1);
        options.put("anonymizer_url", "https://127.0.0.1/other");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        assertThat(gateway.post(CHAT, null, prompt("Ada")).statusCode()).isEqualTo(401);
        assertThat(calls).isEmpty();
        assertThat(gateway.post(CHAT, caller, prompt("deny")).statusCode()).isEqualTo(422);
        assertThat(fixture.chatCalls).hasValue(0);
        assertThat(calls).containsExactly("analyze deny");
        assertThat(answer(gateway.post(CHAT, caller, prompt("Ada")))).isEqualTo("answer-1");
        assertThat(fixture.delivered.get()).isEqualTo("<PERSON>");
        assertThat(calls).containsExactly("analyze deny", "analyze Ada", "mask Ada", "analyze answer-1");
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer pipeline-private-key");
        options.put("anonymizer_url", "https://127.0.0.1/second");
        external.putNull("credential");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        assertThat(gateway.post(CHAT, caller, prompt("deny")).statusCode()).isEqualTo(422);
        assertThat(fixture.inspectorAuth.get()).isNull();
        external.put("credential", "pipeline-rotated-key");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(409);
        body.put("version", 2);
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        assertThat(gateway.post(CHAT, caller, prompt("deny")).statusCode()).isEqualTo(422);
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer pipeline-rotated-key");
    }

    private static void verifyScreening(
            NettyHttp1TestServer gateway, Provider fixture, HttpClient admin, URI policy, String manager, String caller)
            throws Exception {
        var decisions = new AtomicReference<>("allow");
        var inputs = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var outputs = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var aliases = new java.util.concurrent.CopyOnWriteArrayList<String>();
        fixture.http.createContext("/v1/review", exchange -> {
            try (exchange) {
                fixture.inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var req = Provider.read(exchange);
                aliases.add(req.path("model").asText(""));
                var value = req.at("/segments/0").asText();
                boolean in = "input".equals(req.path("direction").asText());
                (in ? inputs : outputs).add(value);
                var before = fixture.moderationBeforeReply.getAndSet(null);
                if (before != null) before.run();
                var reply = JSON.createObjectNode();
                String action = in
                        ? ("refuse".equals(value) ? "block" : "rewrite-me".equals(value) ? "rewrite" : "allow")
                        : decisions.get();
                if ("inject".equals(action)) {
                    reply.put("decision", "rewrite").putArray("segments").add("forbidden");
                    Provider.send(exchange, reply);
                    return;
                }
                reply.put("decision", action);
                if ("rewrite".equals(action)) reply.putArray("segments").add("safe");
                Provider.send(exchange, reply);
            }
        });
        var body = JSON.createObjectNode().put("version", 0).put("cache_ttl_seconds", 60);
        body.set(
                "guardrails",
                JSON.readTree(
                        """
                   {"mode":"enforce","rules":[{"direction":"output","action":"block","literal":"forbidden"}]}
                   """));
        var external =
                LlmScreeningServiceTest.policy("custom").put("fail_open", false).put("action", "redact");
        body.set("external_guardrails", external);
        external.put("endpoint", "https://127.0.0.1/v1/review");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("credential", "screening-private-key");
        assertThat(putPolicy(admin, policy, caller, body).statusCode()).isIn(401, 403);
        var saved = putPolicy(admin, policy, manager, body);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).doesNotContain("screening-private-key");
        external.remove("credential");
        body.put("version", 1);
        external.put("endpoint", "https://127.0.0.1/v1/alternate");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("endpoint", "https://127.0.0.1/v1/review");
        assertThat(gateway.post(CHAT, null, prompt("x")).statusCode()).isEqualTo(401);
        assertThat(inputs).isEmpty();
        assertThat(gateway.post(CHAT, caller, prompt("refuse")).statusCode()).isEqualTo(422);
        assertThat(fixture.chatCalls).hasValue(0);
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer screening-private-key");
        var warm = prompt("warm");
        assertThat(answer(gateway.post(CHAT, caller, warm))).isEqualTo("answer-1");
        assertThat(gateway.post(CHAT, caller, warm).headers().firstValue("x-clever-cache"))
                .contains("hit");
        decisions.set("block");
        var denied = gateway.post(CHAT, caller, warm);
        assertThat(denied.statusCode()).isEqualTo(422);
        assertThat(denied.body()).doesNotContain("answer-1", "screening-private-key");
        assertThat(inputs).containsExactly("refuse", "warm", "warm", "warm");
        assertThat(outputs).containsExactly("answer-1", "answer-1", "answer-1");
        assertThat(fixture.chatCalls).hasValue(1);
        decisions.set("rewrite");
        var rewritten = gateway.post(CHAT, caller, prompt("rewrite-me"));
        assertThat(answer(rewritten)).isEqualTo("safe");
        assertThat(fixture.delivered.get()).isEqualTo("safe");
        assertThat(rewritten.body()).doesNotContain("answer-2", "rewrite-me");
        var stream = ((ObjectNode) JSON.readTree(prompt("stream")))
                .put("stream", true)
                .toString();
        assertThat(gateway.post(CHAT, caller, stream).body())
                .contains("safe", "[DONE]")
                .doesNotContain("split-", "marker");
        assertThat(outputs.getLast()).isEqualTo("split-marker");
        decisions.set("inject");
        var rejected = gateway.post(CHAT, caller, warm);
        assertThat(rejected.statusCode()).isEqualTo(422);
        assertThat(rejected.body()).contains("guardrail_blocked").doesNotContain("forbidden", "answer-1");
        assertThat(gateway.post(CHAT, caller, stream).body())
                .contains("guardrail_blocked")
                .doesNotContain("forbidden", "split-", "marker", "[DONE]");
        decisions.set("invalid");
        assertThat(gateway.post(CHAT, caller, stream).body())
                .contains("guardrail_unavailable")
                .doesNotContain("split-", "marker", "[DONE]");
        decisions.set("block");
        assertThat(gateway.post(CHAT, caller, stream).body())
                .contains("guardrail_blocked")
                .doesNotContain("split-", "marker", "[DONE]");
        decisions.set("allow");
        var revision = new AtomicInteger();
        external.put("credential", "rotated-screening-key").put("include_model", true);
        fixture.moderationBeforeReply.set(() -> {
            try {
                revision.set(putPolicy(admin, policy, manager, body).statusCode());
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        });
        int before = fixture.chatCalls.get();
        var stale = gateway.post(CHAT, caller, prompt("rotating"));
        assertThat(revision).hasValue(200);
        assertThat(stale.body()).contains("chat_policy_changed").doesNotContain("rotated-screening-key");
        assertThat(fixture.chatCalls).hasValue(before);
        assertThat(gateway.post(CHAT, caller, prompt("rotating")).statusCode()).isEqualTo(200);
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer rotated-screening-key");
        assertThat(aliases.subList(0, aliases.size() - 2)).containsOnly("");
        assertThat(aliases.subList(aliases.size() - 2, aliases.size())).containsExactly("chat", "chat");
        aliases.clear();
        assertThat(gateway.post(CHAT, caller, prompt("rotating")).headers().firstValue("x-clever-cache"))
                .contains("hit");
        assertThat(gateway.post(CHAT, caller, stream).body()).contains("[DONE]");
        assertThat(aliases).containsExactly("chat", "chat", "chat", "chat");
    }

    private static void assertEncrypted(HikariDataSource db, String id, String secret) throws java.sql.SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement("SELECT chat_inspector_secret_enc FROM clever_llm_model WHERE id=?")) {
            s.setString(1, id);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getString(1)).isNotBlank().doesNotContain(secret);
            }
        }
    }

    private static void assertProjectBinding(HikariDataSource db, JdbcLlmRegistry registry, String team, String model)
            throws Exception {
        var saved = registry.chatPolicy(team, model);
        assertThat(saved.inspectorCredential()).isEqualTo("scoped-lakera-key");
        var original = saved.externalGuardrails().toJson();
        assertThat(original.path("project_id").asText()).isEqualTo("project-West_42");
        try (var c = db.getConnection();
                var update = c.prepareStatement(
                        "UPDATE clever_llm_model SET chat_external_guardrails=? WHERE id=? AND team_id=?")) {
            update.setString(2, model);
            update.setString(3, team);
            try {
                var noProject = original.deepCopy();
                noProject.remove("project_id");
                for (var mismatch : List.of(
                        original.deepCopy().put("project_id", "project-west_42"),
                        noProject,
                        original.deepCopy().put("lakera_base_url", "https://127.0.0.1/moved"))) {
                    update.setString(1, mismatch.toString());
                    assertThat(update.executeUpdate()).isOne();
                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> registry.chatPolicy(team, model))
                            .isInstanceOf(SQLException.class)
                            .hasMessageNotContaining("scoped-lakera-key");
                }
            } finally {
                update.setString(1, original.toString());
                assertThat(update.executeUpdate()).isOne();
            }
        }
        assertThat(registry.chatPolicy(team, model).inspectorCredential()).isEqualTo("scoped-lakera-key");
    }

    private static void verifyLakera(
            NettyHttp1TestServer gateway, Provider fixture, HttpClient admin, URI policy, String manager, String caller)
            throws Exception {
        var calls = new AtomicInteger();
        var projects = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var response = new AtomicReference<>(JSON.createObjectNode().put("flagged", false));
        fixture.http.createContext("/v2/guard", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                fixture.inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var request = Provider.read(exchange);
                projects.add(
                        request.has("project_id") ? request.path("project_id").asText() : "default");
                fixture.moderationRequest.set(request);
                var update = fixture.moderationBeforeReply.getAndSet(null);
                if (update != null) update.run();
                Provider.send(exchange, response.get());
            }
        });
        var body =
                JSON.createObjectNode().put("version", 0).putNull("guardrails").put("cache_ttl_seconds", 60);
        var external = body.putObject("external_guardrails")
                .put("backend", "lakera")
                .put("direction", "input")
                .put("mode", "enforce")
                .put("action", "block")
                .put("timeout_ms", 2000);
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.putNull("credential");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("credential", "lakera-private-key");
        assertThat(putPolicy(admin, policy, caller, body).statusCode()).isIn(401, 403);
        var stored = putPolicy(admin, policy, manager, body);
        assertThat(stored.statusCode()).isEqualTo(200);
        assertThat(stored.body()).doesNotContain("lakera-private-key");
        assertThat(json(stored).at("/external_guardrails/has_credential").asBoolean())
                .isTrue();
        assertThat(json(stored).at("/external_guardrails/backend").asText()).isEqualTo("lakera");

        body.put("version", 1);
        external.remove("credential");
        external.put("backend", "openai_moderation");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("backend", "lakera");
        var warm = prompt("warm");
        assertThat(gateway.post(CHAT, null, warm).statusCode()).isEqualTo(401);
        assertThat(calls).hasValue(0);
        assertThat(answer(gateway.post(CHAT, caller, warm))).isEqualTo("answer-1");
        assertThat(gateway.post(CHAT, caller, warm).headers().firstValue("x-clever-cache"))
                .contains("hit");
        assertThat(calls).hasValue(2);
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer lakera-private-key");
        assertThat(fixture.moderationRequest.get().at("/messages/0/content").asText())
                .isEqualTo("warm");
        response.set(JSON.createObjectNode().put("flagged", true));
        var blocked = gateway.post(CHAT, caller, warm);
        assertThat(blocked.statusCode()).isEqualTo(422);
        assertThat(json(blocked).at("/error/code").asText()).isEqualTo("guardrail_blocked");
        assertThat(blocked.body()).doesNotContain("answer-1", "lakera-private-key");
        var stream = ((ObjectNode) JSON.readTree(warm)).put("stream", true);
        var denied = gateway.post(CHAT, caller, stream.toString());
        assertThat(denied.statusCode()).isEqualTo(422);
        assertThat(json(denied).at("/error/code").asText()).isEqualTo("guardrail_blocked");
        assertThat(calls).hasValue(4);
        assertThat(fixture.chatCalls).hasValue(1);

        response.set(JSON.createObjectNode().put("flagged", "false"));
        assertThat(gateway.post(CHAT, caller, warm).statusCode()).isEqualTo(503);
        assertThat(fixture.chatCalls).hasValue(1);
        external.put("fail_open", true);
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        assertThat(answer(gateway.post(CHAT, caller, warm))).isEqualTo("answer-2");
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer lakera-private-key");
        response.set(JSON.createObjectNode().put("flagged", true));
        assertThat(gateway.post(CHAT, caller, warm).statusCode()).isEqualTo(422);
        body.put("version", 2);
        external.put("mode", "monitor").put("credential", "rotated-lakera-key");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        assertThat(answer(gateway.post(CHAT, caller, warm))).isEqualTo("answer-3");
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer rotated-lakera-key");

        var revision = new AtomicInteger();
        body.put("version", 3);
        external.put("mode", "enforce").remove("credential");
        fixture.moderationBeforeReply.set(() -> {
            try {
                revision.set(putPolicy(admin, policy, manager, body).statusCode());
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        var stale = gateway.post(CHAT, caller, prompt("in flight"));
        assertThat(revision).hasValue(200);
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(json(stale).at("/error/code").asText()).isEqualTo("chat_policy_changed");
        assertThat(fixture.chatCalls).hasValue(3);
        assertThat(fixture.moderationCalls).hasValue(0);
        assertThat(fixture.inspectionCount).hasValue(0);

        body.put("version", 4);
        external.put("direction", "output").put("output_fail_open", true);
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.remove("fail_open");
        var updated = putPolicy(admin, policy, manager, body);
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
        assertThat(json(updated).at("/external_guardrails/output_fail_open").booleanValue())
                .isTrue();
        int priorCalls = calls.get();
        var cold = prompt("output only");
        var refused = gateway.post(CHAT, caller, cold);
        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(refused.body()).contains("guardrail_blocked").doesNotContain("answer-4", "rotated-lakera-key");
        assertThat(calls).hasValue(priorCalls + 1);
        assertThat(fixture.moderationRequest.get().at("/messages/0/role").asText())
                .isEqualTo("assistant");
        assertThat(fixture.moderationRequest.get().at("/messages/0/content").asText())
                .isEqualTo("answer-4");
        response.set(JSON.createObjectNode().put("flagged", false));
        assertThat(answer(gateway.post(CHAT, caller, cold))).isEqualTo("answer-5");
        assertThat(gateway.post(CHAT, caller, cold).headers().firstValue("x-clever-cache"))
                .contains("hit");
        assertThat(calls).hasValue(priorCalls + 3);
        response.set(JSON.createObjectNode().put("flagged", true));
        var warmDenied = gateway.post(CHAT, caller, cold);
        assertThat(warmDenied.statusCode()).isEqualTo(422);
        assertThat(warmDenied.body()).doesNotContain("answer-5", "rotated-lakera-key");
        assertThat(calls).hasValue(priorCalls + 4);
        assertThat(fixture.chatCalls).hasValue(5);
        response.set(JSON.createObjectNode().put("flagged", false));
        body.put("version", 5);
        external.put("direction", "both").put("fail_open", true).put("output_fail_open", false);
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        var dual = prompt("dual");
        assertThat(answer(gateway.post(CHAT, caller, dual))).isEqualTo("answer-6");
        assertThat(calls).hasValue(priorCalls + 6);
        assertThat(fixture.moderationRequest.get().at("/messages/0/role").asText())
                .isEqualTo("assistant");
        assertThat(fixture.moderationRequest.get().at("/messages/0/content").asText())
                .isEqualTo("answer-6");
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer rotated-lakera-key");

        body.put("version", 6);
        external.put("direction", "output").remove("fail_open");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        response.set(JSON.createObjectNode().put("flagged", true));
        var held = gateway.post(CHAT, caller, stream.toString());
        assertThat(held.statusCode()).isEqualTo(200);
        assertThat(held.body())
                .contains("guardrail_blocked")
                .doesNotContain("split-", "marker", "[DONE]", "rotated-lakera-key");
        assertThat(fixture.moderationRequest.get().at("/messages/0/content").asText())
                .isEqualTo("split-marker");
        assertThat(fixture.moderationRequest.get().at("/messages/0/role").asText())
                .isEqualTo("assistant");
        response.set(JSON.createObjectNode());
        assertThat(gateway.post(CHAT, caller, stream.toString()).body())
                .contains("guardrail_unavailable")
                .doesNotContain("split-", "marker", "[DONE]");
        response.set(JSON.createObjectNode().put("flagged", false));
        assertThat(gateway.post(CHAT, caller, stream.toString()).body()).contains("split-", "marker", "[DONE]");
        assertThat(calls).hasValue(priorCalls + 9);

        body.put("version", 7);
        external.put("mode", "monitor");
        revision.set(0);
        fixture.moderationBeforeReply.set(() -> {
            try {
                revision.set(putPolicy(admin, policy, manager, body).statusCode());
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        var staleOutput = gateway.post(CHAT, caller, prompt("revision during output"));
        assertThat(revision).hasValue(200);
        assertThat(staleOutput.statusCode()).isEqualTo(409);
        assertThat(staleOutput.body()).contains("chat_policy_changed").doesNotContain("answer-", "rotated-lakera-key");
        assertThat(projects).hasSize(calls.get()).containsOnly("default");
        projects.clear();
        body.put("version", 8);
        external.put("direction", "both").put("mode", "enforce").put("project_id", "project-West_42");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("credential", "scoped-lakera-key");
        assertThat(putPolicy(admin, policy, caller, body).statusCode()).isIn(401, 403);
        assertThat(putPolicy(admin, policy, manager, body.deepCopy().put("version", 7))
                        .statusCode())
                .isEqualTo(409);
        external.put("project_id", "project-Bad/Path");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("project_id", "project-West_42");
        var selected = putPolicy(admin, policy, manager, body);
        assertThat(selected.statusCode()).as(selected.body()).isEqualTo(200);
        assertThat(selected.body()).doesNotContain("scoped-lakera-key");
        assertThat(json(selected).at("/external_guardrails/project_id").asText())
                .isEqualTo("project-West_42");
        assertThat(projects).isEmpty();

        body.put("version", 9);
        external.remove("credential");
        external.remove("project_id");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("project_id", "project-west_42");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("project_id", "project-West_42");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        int priorInference = fixture.chatCalls.get();
        assertThat(gateway.post(CHAT, caller, dual).statusCode()).isEqualTo(200);
        assertThat(gateway.post(CHAT, caller, dual).headers().firstValue("x-clever-cache"))
                .contains("hit");
        assertThat(fixture.chatCalls).hasValue(priorInference + 1);
        assertThat(gateway.post(CHAT, caller, stream.toString()).body()).contains("[DONE]");
        assertThat(projects).hasSize(6).containsOnly("project-West_42");
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer scoped-lakera-key");

        var omitted = body.deepCopy().put("version", 10);
        omitted.remove("external_guardrails");
        var retainedProject = putPolicy(admin, policy, manager, omitted);
        assertThat(retainedProject.statusCode()).isEqualTo(200);
        assertThat(json(retainedProject).at("/external_guardrails/project_id").asText())
                .isEqualTo("project-West_42");

        // Switching back to the service default is also a project boundary.
        body.put("version", 11);
        external.remove("project_id");
        external.putNull("credential");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("credential", "default-lakera-key");
        var restored = putPolicy(admin, policy, manager, body);
        assertThat(restored.statusCode()).isEqualTo(200);
        assertThat(json(restored).path("external_guardrails").has("project_id")).isFalse();
        projects.clear();
        assertThat(gateway.post(CHAT, caller, dual).statusCode()).isEqualTo(200);
        assertThat(projects).containsExactly("default", "default");
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer default-lakera-key");
        assertThat(fixture.chatCalls).hasValue(priorInference + 3);

        body.put("version", 12);
        external.put("credential", "scoped-lakera-key").put("project_id", "project-West_42");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(200);
        body.put("version", 13);
        external.remove("credential");
        external.put("lakera_base_url", "https://127.0.0.1/private");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("credential", "scoped-lakera-key").put("lakera_base_url", "https://127.0.0.2/private");
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
        external.put("lakera_base_url", "https://127.0.0.1/private");
        fixture.http.createContext("/private/v2/guard", exchange -> {
            try (exchange) {
                fixture.inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var input = Provider.read(exchange);
                assertThat(input.path("project_id").asText()).isEqualTo("project-West_42");
                Provider.send(exchange, JSON.createObjectNode().put("flagged", true));
            }
        });
        var custom = putPolicy(admin, policy, manager, body);
        assertThat(custom.statusCode()).isEqualTo(200);
        assertThat(custom.body()).contains("https://127.0.0.1/private").doesNotContain("scoped-lakera-key");
        int sent = fixture.chatCalls.get();
        assertThat(gateway.post(CHAT, caller, dual).statusCode()).isEqualTo(422);
        assertThat(fixture.chatCalls).hasValue(sent);
        assertThat(fixture.inspectorAuth.get()).isEqualTo("Bearer scoped-lakera-key");
        external.remove("credential");
        external.remove("lakera_base_url");
        body.put("version", 14);
        assertThat(putPolicy(admin, policy, manager, body).statusCode()).isEqualTo(400);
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
        var similarHistory = gateway.post(CHAT, caller, history.replace("clear question", "similar question"));
        assertThat(similarHistory.headers().firstValue("x-clever-cache")).contains("semantic-hit");
        assertThat(answer(similarHistory)).isEqualTo("answer-5");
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
        assertThat(fixture.embeddingCalls).hasValue(7);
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
        assertThat(fixture.embeddingCalls).hasValue(8);

        var slow = gateway.post(CHAT, caller, prompt("slow embedding"));
        assertThat(fixture.probeEntered.getCount()).isZero();
        assertThat(fixture.probeWasPendingWhenChatRan).hasValue(true);
        assertThat(answer(slow)).isEqualTo("answer-9");
        assertThat(slow.headers().firstValue("x-clever-cache")).isEmpty();

        // #447: an embedding reply with a top-level error is malformed, so no semantic hit may come from it.
        int chatBeforeMixed = fixture.chatCalls.get();
        int embeddingsBeforeMixed = fixture.embeddingCalls.get();
        var mixedVector =
                gateway.post(CHAT, caller, prompt("mixed vector"), Map.of("Cache-Control", List.of("no-store")));
        assertThat(mixedVector.statusCode()).as(mixedVector.body()).isEqualTo(200);
        assertThat(answer(mixedVector)).isEqualTo("answer-" + (chatBeforeMixed + 1));
        assertThat(mixedVector.headers().firstValue("x-clever-cache")).isEmpty();
        assertThat(mixedVector.body()).doesNotContain("private-vector-error");
        assertThat(fixture.chatCalls).hasValue(chatBeforeMixed + 1);
        assertThat(fixture.embeddingCalls).hasValue(embeddingsBeforeMixed + 1);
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

        for (String field : List.of(
                "ext=\"x, no-store",
                "No-StOrE=1",
                "no-cache = \"field\"",
                "ext=bad\"prefix, no-store, suffix\"",
                "ext\"prefix, no-store, suffix\"=token",
                "no-cache no-store",
                "bad name=\"no-cache, no-store\"",
                "ext=token no-cache",
                "no-store;private")) {
            var malformed = gateway.post(CHAT, caller, cached, Map.of("Cache-Control", List.of(field)));
            assertThat(malformed.headers().allValues("x-clever-cache"))
                    .as(field)
                    .containsExactly("bypass");
            assertThat(answer(malformed)).as(field).isEqualTo("answer-" + ++chatCalls);
            assertThat(answer(gateway.post(CHAT, caller, cached))).as(field).isEqualTo("answer-8");
            assertThat(fixture.chatCalls).hasValue(chatCalls);
            assertThat(fixture.embeddingCalls).as(field).hasValue(embeddingCalls);
        }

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

        fixture.flagged.set("{\"q\":\"sensitive\"}");
        var deniedTool = gateway.post(
                CHAT,
                caller,
                """
                {"model":"chat","messages":[{"role":"user","content":"tool-output"}],
                 "tools":[{"type":"function","function":{"name":"lookup"}}]}
                """);
        assertThat(deniedTool.statusCode()).as(deniedTool.body()).isEqualTo(422);
        assertThat(json(deniedTool).at("/error/code").asText()).isEqualTo("guardrail_blocked");
        assertThat(deniedTool.body()).doesNotContain("sensitive", "tool_calls");
        assertThat(fixture.chatCalls).hasValue(chatCalls + 1);

        var deniedHistory = gateway.post(
                CHAT,
                caller,
                """
                {"model":"chat","messages":[{"role":"user","content":"hello"},
                 {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                  "function":{"name":"lookup","arguments":"{\\\"q\\\":\\\"sensitive\\\"}"}}]},
                 {"role":"tool","tool_call_id":"call_1","content":"done"}]}
                """);
        assertThat(deniedHistory.statusCode()).as(deniedHistory.body()).isEqualTo(422);
        assertThat(json(deniedHistory).at("/error/code").asText()).isEqualTo("guardrail_blocked");
        assertThat(fixture.chatCalls).hasValue(chatCalls + 1);
    }

    @Test
    @Timeout(30)
    void evictedBestMatchCannotHideALiveSemanticReply() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config);
                var provider = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("cache-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("cache-team", "", owner.id(), List.of())
                    .id();
            var registry = new JdbcLlmRegistry(
                    db, SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            var chat = registerModel(
                    registry,
                    registerProvider(registry, team, provider.endpoint(), "chat-wire"),
                    "chat",
                    LlmRegistry.Capability.CHAT);
            var vector = registerModel(
                    registry,
                    registerProvider(registry, team, provider.endpoint(), "embed-wire"),
                    "embedding",
                    LlmRegistry.Capability.EMBEDDINGS);
            String caller = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var settings = new LlmSemanticChatCache.Settings(vector.id(), 0.98);
            registry.replaceChatPolicy(team, chat.id(), new LlmRegistry.ChatPolicy(0, null, 60, null, null, settings));
            var access = new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            try (var gateway = withChatCache(
                    access,
                    adapter,
                    new LlmExactChatCache(2, LIMIT, System::nanoTime),
                    new LlmCacheHeaders(true),
                    false,
                    false)) {
                // The first prompt has an identical vector to the paraphrase. Force a separate live
                // answer for the next closest prompt, then displace only the first reply.
                assertThat(answer(gateway.post(CHAT, caller, prompt("first question"))))
                        .isEqualTo("answer-1");
                var refresh = gateway.post(
                        CHAT, caller, prompt("clear question"), Map.of("Cache-Control", List.of("no-cache")));
                assertThat(answer(refresh)).isEqualTo("answer-2");
                assertThat(answer(gateway.post(CHAT, caller, prompt("unrelated topic"))))
                        .isEqualTo("answer-3");
                assertThat(provider.embeddingCalls).hasValue(3);
                String phrase = prompt("paraphrased question");
                var hit = gateway.post(CHAT, caller, phrase);
                assertThat(answer(hit)).isEqualTo("answer-2");
                assertThat(hit.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                assertThat(hit.headers().firstValue("x-clever-cache-similarity"))
                        .contains("0.9988");
                var exact = gateway.post(CHAT, caller, phrase);
                assertThat(answer(exact)).isEqualTo("answer-2");
                assertThat(exact.headers().firstValue("x-clever-cache")).contains("hit");
                assertThat(provider.embeddingCalls).hasValue(4);
                assertThat(provider.chatCalls).hasValue(3);
            }
        }
    }

    @Test
    @Timeout(45)
    void sharesChatResponsesInJvmSuite() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setMaximumPoolSize(4);
        sharedCache(StandardDatabaseDialect.H2, config);
    }

    // Keep each backend independently time-bounded and visible in the Storage Matrix report.
    @Test
    @Timeout(45)
    void postgres() throws Exception {
        sharedCache(StandardDatabaseDialect.POSTGRESQL, storageConfig("POSTGRES"));
    }

    @Test
    @Timeout(45)
    void mysql() throws Exception {
        sharedCache(StandardDatabaseDialect.MYSQL, storageConfig("MYSQL"));
    }

    @Test
    @Timeout(30)
    void postgresOpenAi() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.OPENAI_MODERATION,
                StandardDatabaseDialect.POSTGRESQL,
                storageConfig("POSTGRES"));
    }

    @Test
    @Timeout(30)
    void mysqlOpenAi() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.OPENAI_MODERATION,
                StandardDatabaseDialect.MYSQL,
                storageConfig("MYSQL"));
    }

    @Test
    @Timeout(30)
    void postgresLakera() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.LAKERA, StandardDatabaseDialect.POSTGRESQL, storageConfig("POSTGRES"));
    }

    @Test
    @Timeout(30)
    void mysqlLakera() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.LAKERA, StandardDatabaseDialect.MYSQL, storageConfig("MYSQL"));
    }

    @Test
    @Timeout(30)
    void postgresPresidio() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.PRESIDIO_PIPELINE,
                StandardDatabaseDialect.POSTGRESQL,
                storageConfig("POSTGRES"));
    }

    @Test
    @Timeout(30)
    void mysqlPresidio() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.PRESIDIO_PIPELINE,
                StandardDatabaseDialect.MYSQL,
                storageConfig("MYSQL"));
    }

    @Test
    @Timeout(30)
    void postgresCustom() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.CUSTOM, StandardDatabaseDialect.POSTGRESQL, storageConfig("POSTGRES"));
    }

    @Test
    @Timeout(30)
    void mysqlCustom() throws Exception {
        exerciseModeration(
                LlmExternalChatInspector.Backend.CUSTOM, StandardDatabaseDialect.MYSQL, storageConfig("MYSQL"));
    }

    private static HikariConfig storageConfig(String name) {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank(), name + " test database not configured");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv(prefix + "USER"));
        config.setPassword(System.getenv(prefix + "PASSWORD"));
        config.setMaximumPoolSize(4);
        return config;
    }

    private void sharedCache(StandardDatabaseDialect dialect, HikariConfig config) throws Exception {
        try (var db = new HikariDataSource(config);
                var firstCacheDb = new CacheDataSource(config);
                var secondCacheDb = new CacheDataSource(config);
                var provider = new Provider();
                var transport = new ApacheLlmTransport(2, TIMEOUT);
                var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT)) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            if (dialect == StandardDatabaseDialect.H2) {
                try (var c = db.getConnection();
                        var statement = c.createStatement()) {
                    statement.execute(
                            """
                            CREATE TABLE clever_llm_chat_cache (
                              slot INTEGER PRIMARY KEY, digest VARCHAR(64), generation VARCHAR(36),
                              expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64), embedding BLOB)
                            """);
                }
            }
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("cache-owner-" + id(), null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("cache-team-" + id(), "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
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
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);

            var firstCache = dialect == StandardDatabaseDialect.H2
                    ? new LlmJdbcChatCache(firstCacheDb, true)
                    : sharedStore(firstCacheDb, dialect, cipher);
            var secondCache = dialect == StandardDatabaseDialect.H2
                    ? new LlmJdbcChatCache(secondCacheDb, true)
                    : sharedStore(secondCacheDb, dialect, cipher);
            var peerRouter = chatCacheRouter(
                    new LlmCallerAccess(auth, new JdbcLlmRegistry(db, cipher), targets),
                    adapter,
                    new LlmExactChatCache(secondCache),
                    LlmCacheHeaders.configured(null),
                    false,
                    false);
            try (var a = withCache(new LlmCallerAccess(auth, registry, targets), adapter, firstCache);
                    var b = new NettyHttp1TestServer(peerRouter)) {
                assertThat(registry.chatPolicy(team, chat.id()).cacheBackend())
                        .isEqualTo(LlmRegistry.CacheBackend.AUTO);
                String initial = prompt("first semantic request");
                assertThat(answer(a.post(CHAT, caller, initial))).isEqualTo("answer-1");
                assertThat(answer(b.post(CHAT, caller, initial))).isEqualTo("answer-2");
                assertThat(firstCacheDb.requests.get() + secondCacheDb.requests.get())
                        .isZero();
                assertThat(provider.embeddingCalls.get()).isZero();

                var settings = new LlmSemanticChatCache.Settings(vector.id(), 0.98);
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(0, null, 60, null, null, settings, null, null, null));
                var first = a.post(CHAT, caller, initial);
                assertThat(answer(first)).isEqualTo("answer-3");
                assertThat(first.headers().firstValue("x-clever-cache")).contains("miss");

                var exact = b.post(CHAT, caller, initial);
                assertThat(answer(exact)).isEqualTo("answer-3");
                assertThat(exact.headers().firstValue("x-clever-cache")).contains("hit");
                assertThat(provider.embeddingCalls.get()).isOne();

                var similar = b.post(CHAT, caller, prompt("same vector but different text"));
                assertThat(answer(similar)).isEqualTo("answer-3");
                assertThat(similar.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                assertThat(provider.chatCalls.get()).isEqualTo(3);
                assertThat(provider.embeddingCalls.get()).isEqualTo(2);
                assertThat(answer(b.post(CHAT, other, initial))).isEqualTo("answer-4");

                int before = secondCacheDb.requests.get();
                var bypass = b.post(CHAT, caller, initial, Map.of("Cache-Control", List.of("no-cache, no-store")));
                assertThat(answer(bypass)).isEqualTo("answer-5");
                assertThat(bypass.headers().firstValue("x-clever-cache")).contains("bypass");
                assertThat(secondCacheDb.requests.get()).isEqualTo(before);

                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(1, null, 60, null, null, settings, null, null, null));
                assertThat(answer(b.post(CHAT, caller, initial))).isEqualTo("answer-6");
                registry.updateProvider(vectorWire, true, "rotated-embedding-key");
                String rotated = prompt("rotated embedding vector");
                assertThat(answer(a.post(CHAT, caller, rotated))).isEqualTo("answer-7");

                firstCacheDb.unavailable = true;
                var uncached = a.post(CHAT, caller, initial);
                assertThat(answer(uncached)).isEqualTo("answer-8");
                assertThat(uncached.headers().firstValue("x-clever-cache")).isEmpty();
                var peerHit = b.post(CHAT, caller, rotated);
                assertThat(peerHit.headers().firstValue("x-clever-cache")).contains("hit");
                assertThat(answer(peerHit)).isEqualTo("answer-7");
                firstCacheDb.unavailable = false;
                var recovered = a.post(CHAT, caller, rotated);
                assertThat(recovered.headers().firstValue("x-clever-cache")).contains("hit");
                assertThat(answer(recovered)).isEqualTo("answer-7");
                assertThat(provider.chatCalls).hasValue(8);

                var claims = JWT.verify(caller);
                var key = LlmExactChatCache.key(
                        JSON.readValue(rotated, ObjectNode.class),
                        "local:" + claims.jti(),
                        registry.candidates(claims.jti(), team, "chat"),
                        registry.chatPolicy(team, chat.id()).version());
                var original = firstCache.read(key, LIMIT);
                assertThat(original).isNotNull();
                // Expire only this fixture's row. Both lookup paths must reject it even before cleanup.
                expireSharedReply(db, key);
                var readOnly = Map.of("Cache-Control", List.of("no-store"));
                String similarText = prompt("similar after rotation");
                assertThat(answer(b.post(CHAT, caller, rotated, readOnly))).isEqualTo("answer-9");
                assertThat(answer(a.post(CHAT, caller, similarText, readOnly))).isEqualTo("answer-10");
                purgeExpiredReply(db, secondCache, key);
                assertThat(answer(a.post(CHAT, caller, rotated))).isEqualTo("answer-11");
                var refreshed = b.post(CHAT, caller, similarText, readOnly);
                assertThat(refreshed.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                assertThat(answer(refreshed)).isEqualTo("answer-11");

                // H2 lacks the MySQL conditional upsert used for promotion.
                if (dialect != StandardDatabaseDialect.H2)
                    verifySharedPromotion(db, firstCache, secondCache, key, original);

                // A warm reply cannot bypass revocation on either gateway.
                int embeddings = provider.embeddingCalls.get();
                int cacheReads = firstCacheDb.requests.get() + secondCacheDb.requests.get();
                assertThat(new JdbcApiTokenStore(db)
                                .revoke(
                                        claims.jti(),
                                        owner.id(),
                                        false,
                                        Instant.now().getEpochSecond()))
                        .isTrue();
                assertThat(a.post(CHAT, caller, rotated).statusCode()).isEqualTo(401);
                assertThat(b.post(CHAT, caller, similarText).statusCode()).isEqualTo(401);
                assertThat(provider.chatCalls).hasValue(11);
                assertThat(provider.embeddingCalls).hasValue(embeddings);
                assertThat(firstCacheDb.requests.get() + secondCacheDb.requests.get())
                        .isEqualTo(cacheReads);

                var currentPolicy = registry.chatPolicy(team, chat.id());
                var historySettings = new LlmSemanticChatCache.Settings(vector.id(), 0.98, true);
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(currentPolicy.version(), null, 60, null, null, historySettings));
                String textBlocks =
                        """
                        {"model":"chat","messages":[{"role":"user","content":[
                        {"type":"text","text":"shared "},{"type":"text","text":"question"}]}]}
                        """;
                var firstBlock = a.post(CHAT, other, textBlocks);
                assertThat(firstBlock.statusCode()).as(firstBlock.body()).isEqualTo(200);
                assertThat(firstBlock.headers().firstValue("x-clever-cache")).contains("miss");
                var peerExact = b.post(CHAT, other, textBlocks);
                assertThat(peerExact.headers().firstValue("x-clever-cache")).contains("hit");
                var peerSemantic = b.post(CHAT, other, textBlocks.replace("question", "paraphrase"));
                assertThat(peerSemantic.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                assertThat(answer(peerExact)).isEqualTo(answer(firstBlock));
                assertThat(answer(peerSemantic)).isEqualTo(answer(firstBlock));
                assertThat(provider.chatCalls).hasValue(12);
                assertThat(peerSemantic.headers().firstValue("x-clever-cache-layer"))
                        .isEmpty();
                assertThat(peerSemantic.headers().firstValue("x-clever-cache-similarity"))
                        .isEmpty();
                assertThat(provider.embeddingInput.get()).isEqualTo("shared paraphrase");
                var roleSettings = LlmSemanticChatCache.Settings.parse(
                        historySettings.toJson().put("include_user_role", true));
                var version = registry.chatPolicy(team, chat.id()).version();
                registry.replaceChatPolicy(
                        team, chat.id(), new LlmRegistry.ChatPolicy(version, null, 60, null, null, roleSettings));
                var changed = b.post(CHAT, other, textBlocks);
                assertThat(changed.headers().firstValue("x-clever-cache")).contains("miss");
                assertThat(provider.embeddingInput.get()).isEqualTo("user: shared question\n");
                var near = a.post(CHAT, other, prompt("shared paraphrase"));
                assertThat(near.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                assertThat(provider.embeddingInput.get()).isEqualTo("user: shared paraphrase\n");
                assertThat(answer(near)).isEqualTo(answer(changed)).isNotEqualTo(answer(firstBlock));
                assertThat(provider.chatCalls).hasValue(13);

                // Opt-in team sharing: with SHARED backend and TEAM scope a warm reply written by one caller is reused
                // by every caller on the same team, but only because the policy explicitly asked for it.
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(
                                version + 1,
                                null,
                                60,
                                null,
                                null,
                                historySettings,
                                null,
                                null,
                                null,
                                LlmRegistry.CacheBackend.SHARED,
                                LlmRegistry.CacheScope.TEAM));
                var fresh = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                String sharedQuestion = prompt("shared question");
                var teamWarm = a.post(CHAT, other, sharedQuestion);
                assertThat(answer(teamWarm)).isEqualTo("answer-14");
                assertThat(teamWarm.headers().firstValue("x-clever-cache")).contains("miss");
                assertThat(provider.chatCalls).hasValue(14);
                var teamExact = b.post(CHAT, fresh, sharedQuestion);
                assertThat(answer(teamExact)).isEqualTo("answer-14");
                assertThat(teamExact.headers().firstValue("x-clever-cache")).contains("hit");
                assertThat(provider.chatCalls).hasValue(14);
                int embeddingsBeforeDenied = provider.embeddingCalls.get();
                var denied = token(registry, owner.id(), team, Set.of(vector.id()));
                var deniedResponse = b.post(CHAT, denied, sharedQuestion);
                assertThat(deniedResponse.statusCode()).isEqualTo(403);
                assertThat(deniedResponse.body()).doesNotContain("answer-14");
                assertThat(provider.chatCalls).hasValue(14);
                assertThat(provider.embeddingCalls).hasValue(embeddingsBeforeDenied);
                verifyPromotionRevocation(
                        db, registry, owner.id(), team, chat.id(), vector.id(), b, peerRouter, secondCacheDb, provider);
                var teamSemantic = b.post(CHAT, fresh, prompt("shared paraphrase"));
                assertThat(answer(teamSemantic)).isEqualTo("answer-14");
                assertThat(teamSemantic.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                assertThat(provider.chatCalls).hasValue(14);
                // A semantic hit may be promoted so a repeat resolves without another dispatch. JDBC
                // promotion is best effort (occupied slot, timeout, H2 lacking IF), so accept an exact
                // or a residual semantic hit, but never an extra provider call or a different answer.
                var promoted = b.post(CHAT, fresh, prompt("shared paraphrase"));
                assertThat(answer(promoted)).isEqualTo("answer-14");
                assertThat(promoted.headers().firstValue("x-clever-cache"))
                        .hasValueSatisfying(value -> assertThat(value).isIn("semantic-hit", "hit"));
                assertThat(provider.chatCalls).hasValue(14);

                // A warm shared reply cannot bypass revocation of the fresh credential.
                var freshClaims = JWT.verify(fresh);
                int teamReads = firstCacheDb.requests.get() + secondCacheDb.requests.get();
                assertThat(new JdbcApiTokenStore(db)
                                .revoke(
                                        freshClaims.jti(),
                                        owner.id(),
                                        false,
                                        Instant.now().getEpochSecond()))
                        .isTrue();
                assertThat(b.post(CHAT, fresh, sharedQuestion).statusCode()).isEqualTo(401);
                assertThat(provider.chatCalls).hasValue(14);
                assertThat(firstCacheDb.requests.get() + secondCacheDb.requests.get())
                        .isEqualTo(teamReads);

                // Restoring the caller-scoped policy means the team reply is no longer reused.
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(
                                registry.chatPolicy(team, chat.id()).version(), null, 60, null, null, historySettings));
                var afterRestore = a.post(CHAT, other, sharedQuestion);
                assertThat(answer(afterRestore)).isEqualTo("answer-15");
                assertThat(afterRestore.headers().firstValue("x-clever-cache")).contains("miss");

                // Strict team promotion on the in-process MEMORY backend is deterministic: the first
                // caller misses, a same-team peer gets a semantic hit on different text, and the
                // original caller then resolves the same paraphrase as an exact hit, all with the
                // single warm dispatch and an identical answer.
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(
                                registry.chatPolicy(team, chat.id()).version(),
                                null,
                                60,
                                null,
                                null,
                                historySettings,
                                null,
                                null,
                                null,
                                LlmRegistry.CacheBackend.MEMORY,
                                LlmRegistry.CacheScope.TEAM));
                var peer = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                try (var local = withCache(
                        new LlmCallerAccess(auth, registry, targets),
                        adapter,
                        null,
                        LlmCacheHeaders.configured("true"))) {
                    int memoryBefore = provider.chatCalls.get();
                    String memoryQuestion = prompt("memory question");
                    var memoryWarm = local.post(CHAT, other, memoryQuestion);
                    assertThat(answer(memoryWarm)).isEqualTo("answer-16");
                    assertThat(memoryWarm.headers().firstValue("x-clever-cache"))
                            .contains("miss");
                    assertThat(provider.chatCalls).hasValue(memoryBefore + 1);
                    var memorySemantic = local.post(CHAT, peer, prompt("memory paraphrase"));
                    assertThat(answer(memorySemantic)).isEqualTo("answer-16");
                    assertThat(memorySemantic.headers().firstValue("x-clever-cache"))
                            .contains("semantic-hit");
                    assertThat(provider.embeddingInput.get()).isEqualTo("memory paraphrase");
                    assertThat(provider.chatCalls).hasValue(memoryBefore + 1);
                    var memoryExact = local.post(CHAT, other, prompt("memory paraphrase"));
                    assertThat(answer(memoryExact)).isEqualTo("answer-16");
                    assertThat(memoryExact.headers().firstValue("x-clever-cache"))
                            .contains("hit");
                    assertThat(provider.chatCalls).hasValue(memoryBefore + 1);
                }
                // Purge management surface: fresh authenticated management gateway sharing these stores.
                var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
                long now = Instant.now().getEpochSecond();
                String manager = sessions.issue(JWT, owner.id(), null, owner.version(), now, now + 3600)
                        .token();
                var managementRouter = new Router();
                new LlmManagementApi(
                                auth, registry, targets, new AuditTrailService(new JdbcAuditTrailStore(db), identities))
                        .register(managementRouter, new JdbcLlmUsageStore(db), new JdbcLlmQuotaStore(db));
                try (var management = new NettyHttp1TestServer(managementRouter)) {
                    purgeScenario(
                            registry,
                            provider,
                            a,
                            b,
                            management,
                            team,
                            chat.id(),
                            other,
                            peer,
                            manager,
                            historySettings);
                }
                // Identical vectors must still match after a database round trip at the strictest threshold.
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(
                                registry.chatPolicy(team, chat.id()).version(),
                                null,
                                60,
                                null,
                                null,
                                new LlmSemanticChatCache.Settings(vector.id(), 1),
                                null,
                                null,
                                null,
                                LlmRegistry.CacheBackend.SHARED,
                                LlmRegistry.CacheScope.CALLER));
                String diagonalCaller = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                int diagonalChat = provider.chatCalls.get();
                int diagonalEmbeddings = provider.embeddingCalls.get();
                String diagonalWarm = prompt("diagonal cache warm prompt");
                String diagonalNear = prompt("diagonal cache different wording");
                var diagonalMiss = a.post(CHAT, diagonalCaller, diagonalWarm);
                assertThat(answer(diagonalMiss)).isEqualTo("answer-" + (diagonalChat + 1));
                assertThat(diagonalMiss.headers().firstValue("x-clever-cache")).contains("miss");
                assertThat(provider.chatCalls.get() - diagonalChat).isOne();
                var diagonalHit = b.post(CHAT, diagonalCaller, diagonalNear);
                assertThat(diagonalHit.statusCode()).isEqualTo(200);
                assertThat(diagonalHit.headers().firstValue("x-clever-cache")).contains("semantic-hit");
                assertThat(answer(diagonalHit)).isEqualTo(answer(diagonalMiss));
                assertThat(provider.chatCalls.get() - diagonalChat).isEqualTo(1);
                assertThat(provider.embeddingCalls.get() - diagonalEmbeddings).isEqualTo(2);
                assertThat(provider.embeddingInput.get()).isEqualTo("diagonal cache different wording");
                // Restore the caller-scoped policy for the subsequent checks.
                registry.replaceChatPolicy(
                        team,
                        chat.id(),
                        new LlmRegistry.ChatPolicy(
                                registry.chatPolicy(team, chat.id()).version(), null, 60, null, null, historySettings));
            }
            var access = new LlmCallerAccess(auth, registry, targets);
            for (var cache : new LlmJdbcChatCache[] {null, secondCache}) {
                var freshCaller = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                try (var debug = withCache(access, adapter, cache, LlmCacheHeaders.configured("true"))) {
                    verifyCacheHeaders(debug, provider, freshCaller);
                    if (cache != null) {
                        secondCacheDb.unavailable = true;
                        try {
                            var outage = debug.post(CHAT, freshCaller, prompt("clear question"));
                            assertThat(outage.statusCode()).isEqualTo(200);
                            assertThat(outage.headers().allValues("x-clever-cache"))
                                    .containsExactly("miss");
                            assertThat(outage.headers().allValues("x-clever-cache-layer"))
                                    .isEmpty();
                            assertThat(outage.headers().allValues("x-clever-cache-similarity"))
                                    .isEmpty();
                        } finally {
                            secondCacheDb.unavailable = false;
                        }
                    }
                }
            }
            registry.replaceChatPolicy(
                    team,
                    chat.id(),
                    new LlmRegistry.ChatPolicy(
                            registry.chatPolicy(team, chat.id()).version(), null, 60));
            // The two pools must agree on the exact replay policy, including after a process upgrade.
            var debug = LlmCacheHeaders.configured("true");
            try (var extended = withChatCache(
                            access, adapter, new LlmExactChatCache(firstCache, true), debug, false, false);
                    var receiver = withChatCache(
                            new LlmCallerAccess(auth, new JdbcLlmRegistry(db, cipher), targets),
                            adapter,
                            new LlmExactChatCache(secondCache, true),
                            debug,
                            false,
                            false);
                    var conservative = withCache(access, adapter, secondCache, debug)) {
                var credential = token(registry, owner.id(), team, Set.of(chat.id()));
                var peer = token(registry, owner.id(), team, Set.of(chat.id()));
                int originalEmbeddings = provider.embeddingCalls.get();
                for (var text : List.of("declined answer", "short answer", "empty answer")) {
                    int calls = provider.chatCalls.get();
                    var question = prompt(text);
                    var miss = extended.post(CHAT, credential, question);
                    assertThat(miss.statusCode()).as(miss.body()).isEqualTo(200);
                    assertThat(miss.headers().allValues("x-clever-cache")).containsExactly("miss");
                    var hit = receiver.post(CHAT, credential, question);
                    assertThat(hit.statusCode()).as(hit.body()).isEqualTo(200);
                    assertThat(hit.headers().allValues("x-clever-cache")).containsExactly("hit");
                    assertThat(json(hit).path("choices")).isEqualTo(json(miss).path("choices"));
                    assertThat(json(hit).path("id")).isNotEqualTo(json(miss).path("id"));
                    assertThat(provider.chatCalls.get()).isEqualTo(calls + 1);
                    var outside = receiver.post(CHAT, peer, question);
                    var off = conservative.post(CHAT, credential, question);
                    for (var fresh : List.of(outside, off)) {
                        assertThat(fresh.statusCode()).as(fresh.body()).isEqualTo(200);
                        assertThat(fresh.headers().allValues("x-clever-cache")).containsExactly("miss");
                    }
                    assertThat(provider.chatCalls.get()).isEqualTo(calls + 3);
                }
                int beforeRevocation = provider.chatCalls.get();
                int beforeReads = firstCacheDb.requests.get() + secondCacheDb.requests.get();
                assertThat(new JdbcApiTokenStore(db)
                                .revoke(
                                        JWT.verify(credential).jti(),
                                        owner.id(),
                                        false,
                                        Instant.now().getEpochSecond()))
                        .isTrue();
                for (var replica : List.of(extended, receiver)) {
                    for (var text : List.of("declined answer", "short answer", "empty answer")) {
                        var denied = replica.post(CHAT, credential, prompt(text));
                        assertThat(denied.statusCode()).isEqualTo(401);
                        assertThat(denied.headers().allValues("x-clever-cache")).isEmpty();
                        assertThat(denied.body()).doesNotContain("declined", "answer-");
                    }
                }
                assertThat(firstCacheDb.requests.get() + secondCacheDb.requests.get())
                        .isEqualTo(beforeReads);
                assertThat(provider.chatCalls).hasValue(beforeRevocation);
                assertThat(provider.embeddingCalls).hasValue(originalEmbeddings);
            }
            for (var cache : new LlmJdbcChatCache[] {null, secondCache}) {
                var freshToken = token(registry, owner.id(), team, Set.of(chat.id()));
                try (var exactGateway = withCache(access, adapter, cache, LlmCacheHeaders.configured("true"), true)) {
                    var requestString = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\","
                            + "\"content\":[{\"type\":\"text\",\"text\":\"first\"},"
                            + "{\"type\":\"text\",\"text\":\"second\"}]}]}";
                    int chatCallsBefore = provider.chatCalls.get();
                    int embeddingCallsBefore = provider.embeddingCalls.get();

                    var miss = exactGateway.post(CHAT, freshToken, requestString);
                    assertThat(miss.statusCode()).isEqualTo(200);
                    assertThat(miss.headers().allValues("x-clever-cache")).containsExactly("miss");
                    var hit = exactGateway.post(CHAT, freshToken, requestString);
                    assertThat(hit.statusCode()).isEqualTo(200);
                    assertThat(hit.headers().allValues("x-clever-cache")).containsExactly("hit");
                    assertThat(answer(hit)).isEqualTo(answer(miss));
                    assertThat(provider.chatCalls.get() - chatCallsBefore).isEqualTo(1);
                    assertThat(provider.embeddingCalls.get() - embeddingCallsBefore)
                            .isZero();

                    var reversedRequest = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\","
                            + "\"content\":[{\"type\":\"text\",\"text\":\"second\"},"
                            + "{\"type\":\"text\",\"text\":\"first\"}]}]}";
                    int chatCallsAfterHit = provider.chatCalls.get();
                    var reversedMiss = exactGateway.post(CHAT, freshToken, reversedRequest);
                    assertThat(reversedMiss.statusCode()).isEqualTo(200);
                    assertThat(reversedMiss.headers().allValues("x-clever-cache"))
                            .containsExactly("miss");
                    assertThat(provider.chatCalls.get() - chatCallsAfterHit).isEqualTo(1);

                    int chatCallsAfterReversed = provider.chatCalls.get();
                    var literalMiss = exactGateway.post(CHAT, freshToken, prompt("firstsecond"));
                    assertThat(literalMiss.statusCode()).isEqualTo(200);
                    assertThat(literalMiss.headers().allValues("x-clever-cache"))
                            .containsExactly("miss");
                    assertThat(provider.chatCalls.get() - chatCallsAfterReversed)
                            .isEqualTo(1);

                    // #447: a provider usage total that disagrees with its parts is never a reusable reply.
                    int chatCallsBeforeInconsistent = provider.chatCalls.get();
                    String inconsistentUsage = prompt("inconsistent usage total");
                    var inconsistentFirst = exactGateway.post(CHAT, freshToken, inconsistentUsage);
                    assertThat(inconsistentFirst.statusCode())
                            .as(inconsistentFirst.body())
                            .isEqualTo(200);
                    assertThat(inconsistentFirst.headers().allValues("x-clever-cache"))
                            .containsExactly("miss");
                    assertThat(json(inconsistentFirst)
                                    .path("usage")
                                    .path("total_tokens")
                                    .intValue())
                            .isEqualTo(5);
                    var inconsistentSecond = exactGateway.post(CHAT, freshToken, inconsistentUsage);
                    assertThat(inconsistentSecond.statusCode())
                            .as(inconsistentSecond.body())
                            .isEqualTo(200);
                    assertThat(inconsistentSecond.headers().allValues("x-clever-cache"))
                            .as(inconsistentSecond.body())
                            .containsExactly("miss");
                    assertThat(answer(inconsistentSecond)).isNotEqualTo(answer(inconsistentFirst));
                    assertThat(provider.chatCalls.get() - chatCallsBeforeInconsistent)
                            .isEqualTo(2);

                    // #447: plain assistant text holding an unpaired surrogate escape is never cached.
                    int chatCallsBeforeSurrogate = provider.chatCalls.get();
                    String surrogateText = prompt("plain surrogate text");
                    for (int attempt = 0; attempt < 2; attempt++) {
                        var surrogateReply = exactGateway.post(CHAT, freshToken, surrogateText);
                        assertThat(surrogateReply.statusCode())
                                .as(surrogateReply.body())
                                .isEqualTo(200);
                        assertThat(surrogateReply.headers().allValues("x-clever-cache"))
                                .as(surrogateReply.body())
                                .containsExactly("miss");
                        assertThat(answer(surrogateReply)).endsWith(String.valueOf((char) 0xD800));
                    }
                    assertThat(provider.chatCalls.get() - chatCallsBeforeSurrogate)
                            .isEqualTo(2);

                    // #447: a non-text message.refusal is rejected, never forwarded nor cached.
                    int calls = provider.chatCalls.get();
                    String refusal = prompt("malformed refusal");
                    var replies = List.of(
                            exactGateway.post(CHAT, freshToken, refusal), exactGateway.post(CHAT, freshToken, refusal));
                    assertThat(provider.chatCalls.get() - calls).isEqualTo(2);
                    for (var reply : replies) {
                        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(502);
                        assertThat(reply.body())
                                .doesNotContain("private-refusal-marker")
                                .doesNotContain("answer-");
                    }

                    // A valid answer and usage that also carry a top-level error object are a malformed reply.
                    int callsBeforeMixedError = provider.chatCalls.get();
                    String mixedError = prompt("mixed chat error");
                    for (int attempt = 0; attempt < 2; attempt++) {
                        var mixedReply = exactGateway.post(CHAT, freshToken, mixedError);
                        assertThat(mixedReply.statusCode())
                                .as(mixedReply.body())
                                .isEqualTo(502);
                        assertThat(mixedReply.headers().allValues("x-clever-cache"))
                                .as(mixedReply.body())
                                .isEmpty();
                        assertThat(mixedReply.body())
                                .doesNotContain("private-mixed-error-marker")
                                .doesNotContain("answer-");
                    }
                    assertThat(provider.chatCalls.get() - callsBeforeMixedError).isEqualTo(2);

                    // #447: split or unpaired request surrogate escapes never hit or fill the cache.
                    int embeddingsBeforeSplits = provider.embeddingCalls.get();
                    for (String split : List.of(
                            prompt("MARK").replace("MARK", "x\\uD800"),
                            requestString.replace("first", "a\\uD83D").replace("second", "\\uDE03b"),
                            prompt("scalar").replace("\"model\":", "\"stop\":\"\\uD800\",\"model\":"),
                            prompt("array").replace("\"model\":", "\"stop\":[\"ok\",\"\\uDC00\"],\"model\":"))) {
                        int chatCallsBeforeSplit = provider.chatCalls.get();
                        for (int attempt = 0; attempt < 2; attempt++) {
                            var splitReply = exactGateway.post(CHAT, freshToken, split);
                            assertThat(splitReply.statusCode())
                                    .as(splitReply.body())
                                    .isEqualTo(200);
                            assertThat(splitReply.headers().allValues("x-clever-cache"))
                                    .as(splitReply.body())
                                    .isEmpty();
                        }
                        assertThat(provider.chatCalls.get() - chatCallsBeforeSplit)
                                .isEqualTo(2);
                        assertThat(provider.embeddingCalls.get() - embeddingsBeforeSplits)
                                .isZero();
                    }
                }
            }
            for (var cache : new LlmJdbcChatCache[] {null, secondCache}) {
                var controlToken = token(registry, owner.id(), team, Set.of(chat.id()));
                try (var control = withCache(access, adapter, cache, LlmCacheHeaders.configured("true"))) {
                    var requestString = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\","
                            + "\"content\":[{\"type\":\"text\",\"text\":\"first\"},"
                            + "{\"type\":\"text\",\"text\":\"second\"}]}]}";
                    int chatCallsBefore = provider.chatCalls.get();
                    int embeddingCallsBefore = provider.embeddingCalls.get();

                    var first = control.post(CHAT, controlToken, requestString);
                    assertThat(first.statusCode()).isEqualTo(200);
                    assertThat(first.headers().allValues("x-clever-cache")).isEmpty();
                    var second = control.post(CHAT, controlToken, requestString);
                    assertThat(second.statusCode()).isEqualTo(200);
                    assertThat(second.headers().allValues("x-clever-cache")).isEmpty();
                    assertThat(provider.chatCalls.get() - chatCallsBefore).isEqualTo(2);
                    assertThat(provider.embeddingCalls.get() - embeddingCallsBefore)
                            .isZero();
                }
            }
            registry.replaceChatPolicy(
                    team,
                    chat.id(),
                    new LlmRegistry.ChatPolicy(
                            registry.chatPolicy(team, chat.id()).version(),
                            null,
                            60,
                            null,
                            null,
                            new LlmSemanticChatCache.Settings(vector.id(), 0.98, true)));
            // Ambiguous request directives must not probe embeddings or touch the shared cache.
            try (var isolated = withCache(access, adapter, secondCache, LlmCacheHeaders.configured("true"))) {
                var credential = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                int cacheRequests = secondCacheDb.requests.get();
                int embeddings = provider.embeddingCalls.get();
                for (var control : List.of(
                        List.of("max-age=5", "ext=\"x, no-cache"),
                        List.of("no-store=1"),
                        List.of("No-Cache = \"field\""),
                        List.of("ext=bad\"prefix, no-store, suffix\""),
                        List.of("no-cache no-store"),
                        List.of("bad name=\"no-cache, no-store\""),
                        List.of("ext=token no-cache"),
                        List.of("no-store;private"))) {
                    int calls = provider.chatCalls.get();
                    for (int i = 0; i < 2; i++) {
                        var bypassed = isolated.post(
                                CHAT, credential, prompt("ambiguous control"), Map.of("Cache-Control", control));
                        assertThat(bypassed.statusCode()).isEqualTo(200);
                        assertThat(bypassed.headers().allValues("x-clever-cache"))
                                .containsExactly("bypass");
                    }
                    assertThat(provider.chatCalls.get() - calls).isEqualTo(2);
                    assertThat(provider.embeddingCalls).hasValue(embeddings);
                    assertThat(secondCacheDb.requests).hasValue(cacheRequests);
                }
            }

            String jsonObjectRequest = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\","
                    + "\"content\":\"json-answer\"}],\"response_format\":{\"type\":\"json_object\"}}";
            // JSON-object responses stay outside exact reuse unless the operator opts in.
            for (var cache : new LlmJdbcChatCache[] {null, secondCache}) {
                var jsonToken = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                try (var jsonGateway = withCache(access, adapter, cache, LlmCacheHeaders.configured("true"))) {
                    int chatCallsBefore = provider.chatCalls.get();

                    var first = jsonGateway.post(CHAT, jsonToken, jsonObjectRequest);
                    assertThat(first.statusCode()).isEqualTo(200);
                    assertThat(first.headers().allValues("x-clever-cache")).isEmpty();
                    var second = jsonGateway.post(CHAT, jsonToken, jsonObjectRequest);
                    assertThat(second.statusCode()).isEqualTo(200);
                    assertThat(second.headers().allValues("x-clever-cache")).isEmpty();
                    assertThat(answer(first)).isEqualTo("{\"call\":" + (chatCallsBefore + 1) + "}");
                    assertThat(answer(second)).isEqualTo("{\"call\":" + (chatCallsBefore + 2) + "}");
                    assertThat(provider.chatCalls.get() - chatCallsBefore).isEqualTo(2);
                }
            }
            String jsonObjectBlocks =
                    jsonObjectRequest.replace("\"json-answer\"", "[{\"type\":\"text\",\"text\":\"json-answer\"}]");
            // Semantic history cannot substitute for the explicit block opt-in.
            for (var cache : new LlmJdbcChatCache[] {null, secondCache}) {
                var jsonToken = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                try (var jsonGateway =
                        withCache(access, adapter, cache, LlmCacheHeaders.configured("true"), false, true)) {
                    int chatCallsBefore = provider.chatCalls.get();
                    int embeddingCallsBefore = provider.embeddingCalls.get();

                    var first = jsonGateway.post(CHAT, jsonToken, jsonObjectBlocks);
                    assertThat(first.statusCode()).isEqualTo(200);
                    assertThat(first.headers().allValues("x-clever-cache")).isEmpty();
                    var second = jsonGateway.post(CHAT, jsonToken, jsonObjectBlocks);
                    assertThat(second.statusCode()).isEqualTo(200);
                    assertThat(second.headers().allValues("x-clever-cache")).isEmpty();
                    assertThat(answer(first)).isEqualTo("{\"call\":" + (chatCallsBefore + 1) + "}");
                    assertThat(answer(second)).isEqualTo("{\"call\":" + (chatCallsBefore + 2) + "}");
                    assertThat(provider.chatCalls.get() - chatCallsBefore).isEqualTo(2);
                    assertThat(provider.embeddingCalls.get() - embeddingCallsBefore)
                            .isZero();
                }
            }
            for (boolean blocksEnabled : new boolean[] {false, true}) {
                String jsonPrompt = blocksEnabled ? jsonObjectBlocks : jsonObjectRequest;
                // Opt-in: the strict JSON-object answer is reused with a fresh response identity and no embeddings.
                for (var cache : new LlmJdbcChatCache[] {null, secondCache}) {
                    var jsonToken = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                    try (var jsonGateway = withCache(
                            access, adapter, cache, LlmCacheHeaders.configured("true"), blocksEnabled, true)) {
                        int chatCallsBefore = provider.chatCalls.get();
                        int embeddingCallsBefore = provider.embeddingCalls.get();

                        var miss = jsonGateway.post(CHAT, jsonToken, jsonPrompt);
                        assertThat(miss.statusCode()).isEqualTo(200);
                        assertThat(miss.headers().allValues("x-clever-cache")).containsExactly("miss");
                        var missBody = json(miss);
                        assertThat(answer(miss)).isEqualTo("{\"call\":" + (chatCallsBefore + 1) + "}");
                        var hit = jsonGateway.post(CHAT, jsonToken, jsonPrompt);
                        assertThat(hit.statusCode()).isEqualTo(200);
                        assertThat(hit.headers().allValues("x-clever-cache")).containsExactly("hit");
                        assertThat(hit.headers().allValues("x-clever-cache-layer"))
                                .containsExactly("exact");
                        var hitBody = json(hit);
                        assertThat(answer(hit)).isEqualTo(answer(miss));
                        assertThat(hitBody.path("id").textValue())
                                .isNotEqualTo(missBody.path("id").textValue());
                        assertThat(provider.chatCalls.get() - chatCallsBefore).isEqualTo(1);
                        var otherCaller = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                        var otherMiss = jsonGateway.post(CHAT, otherCaller, jsonPrompt);
                        assertThat(otherMiss.statusCode()).isEqualTo(200);
                        assertThat(otherMiss.headers().allValues("x-clever-cache"))
                                .containsExactly("miss");
                        assertThat(answer(otherMiss)).isEqualTo("{\"call\":" + (chatCallsBefore + 2) + "}");
                        assertThat(provider.chatCalls.get() - chatCallsBefore).isEqualTo(2);
                        assertThat(provider.embeddingCalls.get() - embeddingCallsBefore)
                                .isZero();
                    }
                }
                // A malformed assistant response from the provider is never stored even with the opt-in.
                for (var cache : new LlmJdbcChatCache[] {null, secondCache}) {
                    var jsonToken = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
                    try (var jsonGateway = withCache(
                            access, adapter, cache, LlmCacheHeaders.configured("true"), blocksEnabled, true)) {
                        if (!blocksEnabled) {
                            var malformed = jsonPrompt.replace("json-answer", "json-surrogate");
                            int before = provider.chatCalls.get();
                            for (int i = 0; i < 2; i++) {
                                var response = jsonGateway.post(CHAT, jsonToken, malformed);
                                assertThat(response.statusCode()).isEqualTo(200);
                                assertThat(answer(response)).isEqualTo("{\"q\":[\"\\uD800\"]}");
                                assertThat(response.headers().allValues("x-clever-cache"))
                                        .containsExactly("miss");
                            }
                            assertThat(provider.chatCalls.get() - before).isEqualTo(2);
                        }
                        var invalidAssistant = jsonPrompt.replace("json-answer", "json-invalid");
                        int chatCallsBefore = provider.chatCalls.get();

                        var first = jsonGateway.post(CHAT, jsonToken, invalidAssistant);
                        assertThat(first.statusCode()).isEqualTo(200);
                        assertThat(first.headers().allValues("x-clever-cache")).containsExactly("miss");
                        var second = jsonGateway.post(CHAT, jsonToken, invalidAssistant);
                        assertThat(second.statusCode()).isEqualTo(200);
                        assertThat(second.headers().allValues("x-clever-cache")).containsExactly("miss");
                        assertThat(answer(first)).startsWith("answer-");
                        assertThat(answer(second)).startsWith("answer-");
                        assertThat(provider.chatCalls.get() - chatCallsBefore).isEqualTo(2);
                    }
                }
            }

            // #447: a route with an incompatible fallback must still cache a strict JSON-object answer exactly.
            var anthropic = new LlmRegistry.Provider(
                    id(), team, "anth-" + id(), provider.endpoint(), "anthropic", true, true, 0);
            registry.createProvider(anthropic, "fixture-anthropic");
            registry.replaceFallbacks(
                    team,
                    chat.id(),
                    new LlmRegistry.Fallbacks(
                            registry.fallbacks(team, chat.id()).version(),
                            List.of(new LlmRegistry.Target(anthropic.id(), "claude-sonnet-4-5"))));
            registry.replaceChatPolicy(
                    team,
                    chat.id(),
                    new LlmRegistry.ChatPolicy(
                            registry.chatPolicy(team, chat.id()).version(), null, 60));
            String fallbackToken = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
            try (var fallbackGateway =
                    withCache(access, adapter, null, LlmCacheHeaders.configured("true"), false, true)) {
                int before = provider.chatCalls.get();
                var miss = fallbackGateway.post(CHAT, fallbackToken, jsonObjectRequest);
                assertThat(miss.statusCode()).as(miss.body()).isEqualTo(200);
                assertThat(miss.headers().allValues("x-clever-cache")).containsExactly("miss");
                var hit = fallbackGateway.post(CHAT, fallbackToken, jsonObjectRequest);
                assertThat(hit.statusCode()).as(hit.body()).isEqualTo(200);
                assertThat(hit.headers().allValues("x-clever-cache")).containsExactly("hit");
                assertThat(answer(hit)).isEqualTo(answer(miss));
                assertThat(provider.chatCalls.get() - before).isEqualTo(1);
            }

            // An incompatible fallback must not divide the key of an ordinary text reply either.
            var bedrock = new LlmRegistry.Provider(
                    id(), team, "bedrock-" + id(), provider.endpoint(), "bedrock", true, true, 0);
            registry.createProvider(
                    bedrock,
                    "{\"region\":\"us-east-1\",\"access_key_id\":\"AKIAIOSFODNN7EXAMPLE\","
                            + "\"secret_access_key\":\"wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY\","
                            + "\"session_token\":\"test-sts-token\"}");
            registry.replaceFallbacks(
                    team,
                    chat.id(),
                    new LlmRegistry.Fallbacks(
                            registry.fallbacks(team, chat.id()).version(),
                            List.of(new LlmRegistry.Target(bedrock.id(), "anthropic.claude-3-haiku-20240307-v1:0"))));
            String bedrockToken = token(registry, owner.id(), team, Set.of(chat.id(), vector.id()));
            try (var bedrockGateway = withCache(access, adapter, null, LlmCacheHeaders.configured("true"))) {
                String bedrockRequest =
                        """
                        {"model":"chat","presence_penalty":1,"messages":[{"role":"user","content":"hello"}]}
                        """;
                int bedrockBefore = provider.chatCalls.get();
                var bedrockMiss = bedrockGateway.post(CHAT, bedrockToken, bedrockRequest);
                assertThat(bedrockMiss.statusCode()).as(bedrockMiss.body()).isEqualTo(200);
                assertThat(bedrockMiss.headers().allValues("x-clever-cache")).containsExactly("miss");
                var bedrockHit = bedrockGateway.post(CHAT, bedrockToken, bedrockRequest);
                assertThat(bedrockHit.statusCode()).as(bedrockHit.body()).isEqualTo(200);
                assertThat(bedrockHit.headers().allValues("x-clever-cache")).containsExactly("hit");
                assertThat(answer(bedrockHit)).isEqualTo(answer(bedrockMiss));
                assertThat(provider.chatCalls.get() - bedrockBefore).isEqualTo(1);
            }
        }
    }

    private static void purgeScenario(
            JdbcLlmRegistry registry,
            Provider provider,
            NettyHttp1TestServer a,
            NettyHttp1TestServer b,
            NettyHttp1TestServer management,
            String team,
            String chatId,
            String other,
            String peer,
            String manager,
            LlmSemanticChatCache.Settings historySettings)
            throws Exception {
        long base = registry.chatPolicy(team, chatId).version();
        registry.replaceChatPolicy(
                team,
                chatId,
                new LlmRegistry.ChatPolicy(
                        base,
                        null,
                        60,
                        null,
                        null,
                        historySettings,
                        null,
                        null,
                        null,
                        LlmRegistry.CacheBackend.SHARED,
                        LlmRegistry.CacheScope.TEAM));
        String purge = "/teams/" + team + "/llm/models/" + chatId + "/chat-policy/cache/purge";
        String exact = prompt("purge exact"), paraphrase = prompt("purge paraphrase");
        int calls = provider.chatCalls.get();
        String warmText = answer(a.post(CHAT, other, exact));
        assertThat(warmText).isEqualTo("answer-" + (calls + 1));
        assertThat(provider.chatCalls).hasValue(++calls);
        assertThat(answer(b.post(CHAT, peer, exact))).isEqualTo(warmText);
        var semantic = b.post(CHAT, peer, paraphrase);
        assertThat(semantic.headers().firstValue("x-clever-cache")).contains("semantic-hit");
        assertThat(answer(semantic)).isEqualTo(warmText);
        assertThat(provider.chatCalls).hasValue(calls);
        var beforePurge = registry.chatPolicy(team, chatId);
        long current = beforePurge.version();
        var stale = management.post(
                purge,
                manager,
                JSON.createObjectNode().put("version", current - 1).toString());
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(registry.chatPolicy(team, chatId)).isEqualTo(beforePurge);
        assertThat(answer(a.post(CHAT, other, exact))).isEqualTo(warmText);
        assertThat(provider.chatCalls).hasValue(calls);
        var purged = management.post(
                purge, manager, JSON.createObjectNode().put("version", current).toString());
        assertThat(purged.statusCode()).isEqualTo(200);
        assertThat(json(purged).path("version").longValue()).isEqualTo(current + 1);
        var afterPurge = registry.chatPolicy(team, chatId);
        assertThat(afterPurge.version()).isEqualTo(current + 1);
        assertThat(afterPurge)
                .usingRecursiveComparison()
                .ignoringFields("version")
                .isEqualTo(beforePurge);
        int probes = provider.embeddingCalls.get();
        var fresh = b.post(CHAT, peer, prompt("purged paraphrase"), Map.of("Cache-Control", List.of("no-store")));
        assertThat(provider.embeddingCalls).hasValue(probes + 1);
        assertThat(provider.embeddingInput.get()).isEqualTo("purged paraphrase");
        assertThat(answer(fresh)).isEqualTo("answer-" + (calls + 1));
        assertThat(provider.chatCalls).hasValue(++calls);
        var missed = a.post(CHAT, other, exact);
        assertThat(missed.headers().firstValue("x-clever-cache")).contains("miss");
        assertThat(answer(missed)).isEqualTo("answer-" + (calls + 1));
        assertThat(provider.chatCalls).hasValue(++calls);
        long raced = registry.chatPolicy(team, chatId).version();
        var purgeReply = new java.util.concurrent.CompletableFuture<HttpResponse<String>>();
        provider.pendingHook.set(() -> {
            try {
                purgeReply.complete(management.post(
                        purge,
                        manager,
                        JSON.createObjectNode().put("version", raced).toString()));
            } catch (Exception e) {
                purgeReply.completeExceptionally(e);
            }
        });
        String inflight = prompt("unrelated topic");
        var rejected = a.post(CHAT, other, inflight);
        assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(409);
        assertThat(rejected.body()).contains("chat_policy_changed").doesNotContain("answer-" + (calls + 1));
        assertThat(provider.chatCalls).hasValue(++calls);
        var purgeDone = purgeReply.get(10, TimeUnit.SECONDS);
        assertThat(purgeDone.statusCode()).isEqualTo(200);
        assertThat(json(purgeDone).path("version").longValue()).isEqualTo(raced + 1);
        var retried = a.post(CHAT, other, inflight);
        assertThat(retried.headers().firstValue("x-clever-cache")).contains("miss");
        String retriedText = answer(retried);
        assertThat(retriedText).isEqualTo("answer-" + (calls + 1));
        assertThat(provider.chatCalls).hasValue(++calls);
        var peerHit = b.post(CHAT, peer, inflight);
        assertThat(peerHit.headers().firstValue("x-clever-cache")).contains("hit");
        assertThat(answer(peerHit)).isEqualTo(retriedText);
        assertThat(provider.chatCalls).hasValue(calls);
    }

    private static void verifyCacheHeaders(NettyHttp1TestServer gateway, Provider provider, String caller)
            throws Exception {
        var cold = prompt("clear question");
        int before = provider.chatCalls.get();
        for (int i = 0; i < 2; i++) {
            var readOnly = gateway.post(CHAT, caller, cold, Map.of("Cache-Control", List.of("no-store")));
            assertThat(readOnly.statusCode()).as(readOnly.body()).isEqualTo(200);
            assertThat(readOnly.headers().allValues("x-clever-cache")).containsExactly("miss");
            assertThat(readOnly.headers().allValues("x-clever-cache-layer")).isEmpty();
            assertThat(readOnly.headers().allValues("x-clever-cache-similarity"))
                    .isEmpty();
        }
        var initial = gateway.post(CHAT, caller, cold);
        assertThat(initial.headers().allValues("x-clever-cache")).containsExactly("miss");
        var exact = gateway.post(CHAT, caller, cold);
        assertThat(answer(exact)).isEqualTo(answer(initial));
        assertThat(exact.headers().allValues("x-clever-cache")).containsExactly("hit");
        assertThat(exact.headers().allValues("x-clever-cache-layer")).containsExactly("exact");
        assertThat(exact.headers().allValues("x-clever-cache-similarity")).isEmpty();

        var other = prompt("similar question");
        var similar = gateway.post(CHAT, caller, other, Map.of("Cache-Control", List.of("no-store")));
        assertThat(answer(similar)).isEqualTo(answer(initial));
        assertThat(similar.headers().allValues("x-clever-cache")).containsExactly("semantic-hit");
        assertThat(similar.headers().allValues("x-clever-cache-layer")).containsExactly("semantic");
        assertThat(similar.headers().allValues("x-clever-cache-similarity")).containsExactly("0.9988");
        var replay = gateway.post(CHAT, caller, cold);
        assertThat(replay.headers().allValues("x-clever-cache-layer")).containsExactly("exact");
        assertThat(replay.headers().allValues("x-clever-cache-similarity")).isEmpty();
        assertThat(provider.chatCalls).hasValue(before + 3);

        var bypass = gateway.post(CHAT, caller, other, Map.of("Cache-Control", List.of("no-cache, no-store")));
        assertThat(bypass.headers().allValues("x-clever-cache")).containsExactly("bypass");
        assertThat(bypass.headers().allValues("x-clever-cache-layer")).isEmpty();
        assertThat(bypass.headers().allValues("x-clever-cache-similarity")).isEmpty();
        var unauthorized = gateway.post(CHAT, null, other);
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        assertThat(unauthorized.headers().allValues("x-clever-cache")).isEmpty();
        assertThat(unauthorized.headers().allValues("x-clever-cache-similarity"))
                .isEmpty();
        assertThat(provider.chatCalls).hasValue(before + 4);

        var tools =
                """
                {"model":"chat","messages":[{"role":"user","content":"clear question"}],
                 "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]}
                """;
        var ineligible = gateway.post(CHAT, caller, tools);
        assertThat(ineligible.statusCode()).isEqualTo(200);
        assertThat(ineligible.headers().allValues("x-clever-cache")).isEmpty();
        assertThat(ineligible.headers().allValues("x-clever-cache-layer")).isEmpty();
        assertThat(ineligible.headers().allValues("x-clever-cache-similarity")).isEmpty();
        assertThat(provider.chatCalls).hasValue(before + 5);
    }

    private static void verifyCancelledPromotion(Router router, String racing, String paraphrase, CacheDataSource cache)
            throws Exception {
        var closed = new CompletableFuture<Void>();
        var abort = new RequestAbortSignal() {
            @Override
            public boolean isAborted() {
                return closed.isDone();
            }

            @Override
            public CompletableFuture<Void> whenAborted() {
                return closed;
            }
        };
        // Close the request on the promotion lease and simulate an optional cache write failure.
        // The direct handler result is observable even though a closed client cannot read it.
        cache.onPromotion(() -> {
            closed.complete(null);
            cache.unavailable = true;
        });
        try {
            var request = new GatewayRequest(
                    "POST",
                    CHAT,
                    null,
                    Map.of("authorization", List.of("Bearer " + racing), "content-type", List.of("application/json")),
                    paraphrase.getBytes(StandardCharsets.UTF_8),
                    new InetSocketAddress("127.0.0.1", 9000),
                    Map.of(),
                    null,
                    abort);
            var response = router.lookup("POST", CHAT).handler().handle(request);
            assertThat(abort.isAborted()).isTrue();
            assertThat(response.status()).isEqualTo(502);
            assertThat(JSON.readTree(response.body()).at("/error/code").textValue())
                    .isEqualTo("upstream_error");
            assertThat(response.headers()).doesNotContainKey("x-clever-cache");
        } finally {
            cache.unavailable = false;
            cache.onLease = null;
        }
    }

    private static void verifyPromotionRevocation(
            HikariDataSource db,
            JdbcLlmRegistry registry,
            String owner,
            String team,
            String chat,
            String vector,
            NettyHttp1TestServer peer,
            Router router,
            CacheDataSource cache,
            Provider provider)
            throws Exception {
        String racing = token(registry, owner, team, Set.of(chat, vector));
        String jti = JWT.verify(racing).jti();
        var routes = registry.candidates(jti, team, "chat");
        var policy = registry.chatPolicy(team, chat);
        var occupied = occupiedSlots(db);
        // Avoid the source slot (promotion would skip its JDBC lease) and any unrelated live row.
        String paraphrase = null;
        for (int i = 0; i < 1024; i++) {
            String candidate = prompt("shared during promotion " + i);
            var key = LlmExactChatCache.key(
                    JSON.readValue(candidate, ObjectNode.class),
                    "local:" + jti,
                    routes,
                    policy.version(),
                    true,
                    policy.cacheScope());
            if (!occupied.get(Integer.parseInt(key.digest(), 0, 3, 16) % 1024)) {
                paraphrase = candidate;
                break;
            }
        }
        assertThat(paraphrase).isNotNull();
        int reads = cache.requests.get();
        int generations = provider.chatCalls.get();
        int embeddings = provider.embeddingCalls.get();
        var withoutPromotion = peer.post(CHAT, racing, paraphrase, Map.of("Cache-Control", List.of("no-store")));
        assertThat(answer(withoutPromotion)).isEqualTo("answer-14");
        assertThat(withoutPromotion.headers().firstValue("x-clever-cache")).contains("semantic-hit");
        assertThat(cache.requests).hasValue(reads + 3);

        verifyCancelledPromotion(router, racing, paraphrase, cache);
        assertThat(cache.requests).hasValue(reads + 7);
        // Optional promotion failure must not stop an authorized semantic reply.
        cache.onPromotion(() -> cache.unavailable = true);
        try {
            var missedWrite = peer.post(CHAT, racing, paraphrase);
            assertThat(answer(missedWrite)).isEqualTo("answer-14");
            assertThat(missedWrite.headers().firstValue("x-clever-cache")).contains("semantic-hit");
            assertThat(cache.requests).hasValue(reads + 11);
        } finally {
            cache.unavailable = false;
            cache.onLease = null;
        }
        var revoke = new FutureTask<>(() -> new JdbcApiTokenStore(db)
                .revoke(jti, owner, false, Instant.now().getEpochSecond()));
        cache.onPromotion(revoke);
        try {
            var denied = peer.post(CHAT, racing, paraphrase);
            assertThat(cache.requests).hasValue(reads + 15);
            assertThat(revoke.get(1, TimeUnit.SECONDS)).isTrue();
            assertThat(provider.embeddingCalls).hasValue(embeddings + 4);
            assertThat(provider.chatCalls).hasValue(generations);
            assertThat(denied.statusCode()).isEqualTo(401);
            assertThat(denied.body()).doesNotContain("answer-14");
            assertThat(denied.headers().firstValue("x-clever-cache")).isEmpty();
        } finally {
            cache.onLease = null;
        }
    }

    private static BitSet occupiedSlots(HikariDataSource db) throws SQLException {
        var occupied = new BitSet();
        try (var c = db.getConnection();
                var query = c.createStatement();
                var rows = query.executeQuery("SELECT slot FROM clever_llm_chat_cache")) {
            while (rows.next()) occupied.set(rows.getInt(1));
        }
        return occupied;
    }

    private static void verifySharedPromotion(
            HikariDataSource db,
            LlmJdbcChatCache writer,
            LlmJdbcChatCache peer,
            LlmExactChatCache.Key source,
            LlmJdbcChatCache.Snapshot original)
            throws SQLException {
        // Choose an unused slot so a collision cannot explain the rejected stale promotion.
        int slot = occupiedSlots(db).nextClearBit(0);
        assertThat(slot).isLessThan(1024);
        var target = new LlmExactChatCache.Key("%03x".formatted(slot) + "a".repeat(61));
        var current = peer.read(source, LIMIT);
        assertThat(current).isNotNull();
        assertThat(current.generation()).isNotEqualTo(original.generation());
        assertThat(current.value()).isNotEqualTo(original.value());

        // A peer served the old generation before the first gateway purged and replaced it.
        peer.promote(new LlmJdbcChatCache.Match(source, original.generation(), 1), target, original);
        assertThat(writer.read(target, LIMIT)).isNull();

        var fresh = new LlmJdbcChatCache.Match(source, current.generation(), 1);
        peer.promote(fresh, target, current);
        var promoted = writer.read(target, LIMIT);
        assertThat(promoted).isNotNull();
        assertThat(promoted.value()).isEqualTo(current.value());
        assertThat(promoted.expiresAt()).isEqualTo(current.expiresAt());
        assertThat(promoted.generation()).isNotEqualTo(current.generation());

        // Repeating promotion must leave a live target generation untouched.
        peer.promote(fresh, target, current);
        assertThat(writer.read(target, LIMIT).generation()).isEqualTo(promoted.generation());
    }

    private static void expireSharedReply(HikariDataSource db, LlmExactChatCache.Key key) throws SQLException {
        try (var c = db.getConnection();
                var expire = c.prepareStatement(
                        "UPDATE clever_llm_chat_cache SET expires_at=0 WHERE digest=? AND embedding IS NOT NULL")) {
            expire.setString(1, key.digest());
            assertThat(expire.executeUpdate()).isOne();
        }
    }

    private static void purgeExpiredReply(HikariDataSource db, LlmJdbcChatCache cache, LlmExactChatCache.Key key)
            throws SQLException {
        cache.purgeExpired();
        try (var c = db.getConnection();
                var find = c.prepareStatement("SELECT 1 FROM clever_llm_chat_cache WHERE digest=?")) {
            find.setString(1, key.digest());
            try (var rows = find.executeQuery()) {
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static LlmJdbcChatCache sharedStore(
            HikariDataSource db, StandardDatabaseDialect dialect, SecretCipher cipher) {
        var stores = StoreRegistry.builder();
        new LlmJdbcModule().register(stores, new JdbcStoreContext(db, dialect, cipher));
        return (LlmJdbcChatCache) stores.build().require(LlmSharedChatCache.class);
    }

    private static NettyHttp1TestServer withCache(
            LlmCallerAccess access, OpenAiChatAdapter adapter, LlmJdbcChatCache cache) throws Exception {
        return withCache(access, adapter, cache, LlmCacheHeaders.configured(null), false);
    }

    private static NettyHttp1TestServer withCache(
            LlmCallerAccess access, OpenAiChatAdapter adapter, LlmJdbcChatCache cache, LlmCacheHeaders headers)
            throws Exception {
        return withCache(access, adapter, cache, headers, false);
    }

    private static NettyHttp1TestServer withCache(
            LlmCallerAccess access,
            OpenAiChatAdapter adapter,
            LlmJdbcChatCache cache,
            LlmCacheHeaders headers,
            boolean exactTextBlocks)
            throws Exception {
        return withCache(access, adapter, cache, headers, exactTextBlocks, false);
    }

    private static NettyHttp1TestServer withCache(
            LlmCallerAccess access,
            OpenAiChatAdapter adapter,
            LlmJdbcChatCache cache,
            LlmCacheHeaders headers,
            boolean exactTextBlocks,
            boolean exactJsonObject)
            throws Exception {
        return withChatCache(access, adapter, new LlmExactChatCache(cache), headers, exactTextBlocks, exactJsonObject);
    }

    private static NettyHttp1TestServer withChatCache(
            LlmCallerAccess access,
            OpenAiChatAdapter adapter,
            LlmExactChatCache cache,
            LlmCacheHeaders headers,
            boolean exactTextBlocks,
            boolean exactJsonObject)
            throws Exception {
        return new NettyHttp1TestServer(
                chatCacheRouter(access, adapter, cache, headers, exactTextBlocks, exactJsonObject));
    }

    private static Router chatCacheRouter(
            LlmCallerAccess access,
            OpenAiChatAdapter adapter,
            LlmExactChatCache cache,
            LlmCacheHeaders headers,
            boolean exactTextBlocks,
            boolean exactJsonObject) {
        var router = new Router();
        new OpenAiApi(
                        access,
                        adapter,
                        LIMIT,
                        LIMIT,
                        null,
                        TelemetryTracer.disabled(),
                        new LlmChatGuardrails(),
                        cache,
                        null,
                        SecurityAuditService.disabled(),
                        headers,
                        exactTextBlocks,
                        exactJsonObject)
                .register(router);
        return router;
    }

    private static final class CacheDataSource extends HikariDataSource {
        private final AtomicInteger requests = new AtomicInteger();
        private volatile boolean unavailable;
        private volatile IntConsumer onLease;

        CacheDataSource(HikariConfig config) {
            super(config);
        }

        void onPromotion(Runnable action) {
            // The first three leases read the exact key, nearest vector and matched payload.
            int promotion = requests.get() + 4;
            onLease = index -> {
                if (index == promotion) action.run();
            };
        }

        @Override
        public Connection getConnection() throws SQLException {
            int index = requests.incrementAndGet();
            var callback = onLease;
            if (callback != null) callback.accept(index);
            if (unavailable) throw new SQLException("Test cache storage unavailable");
            return super.getConnection();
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

    private static String toolHistory(String query) {
        var body = JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", "{\"q\":\"" + query + "\"}");
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        return body.toString();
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
        private final AtomicReference<Runnable> pendingHook = new AtomicReference<>();
        private final AtomicInteger chatCalls = new AtomicInteger();
        private final AtomicReference<String> delivered = new AtomicReference<>();
        private final AtomicInteger embeddingCalls = new AtomicInteger();
        private final AtomicReference<String> embeddingInput = new AtomicReference<>();
        private final AtomicInteger inspectionCount = new AtomicInteger();
        private final AtomicInteger moderationCalls = new AtomicInteger();
        private final AtomicInteger moderationStatus = new AtomicInteger(200);
        private final AtomicReference<JsonNode> moderationRequest = new AtomicReference<>();
        private final AtomicReference<Runnable> presidioBeforeReply = new AtomicReference<>();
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
                delivered.set(text);
                if ("slow embedding".equals(text)) {
                    probeWasPendingWhenChatRan.set(probeEntered.getCount() == 0 && releaseProbe.getCount() == 1);
                    releaseProbe.countDown();
                }
                int count = chatCalls.incrementAndGet();
                var hook = pendingHook.getAndSet(null);
                if (hook != null) hook.run();
                if (received.path("stream").asBoolean(false)) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    var out = exchange.getResponseBody();
                    for (String textPart : List.of("split-", "marker", "")) {
                        var frame = JSON.createObjectNode()
                                .put("object", "chat.completion.chunk")
                                .put("id", "stream")
                                .put("created", 1)
                                .put("model", "native-chat");
                        var choice = frame.putArray("choices").addObject().put("index", 0);
                        var delta = choice.putObject("delta");
                        if (textPart.isEmpty()) choice.put("finish_reason", "stop");
                        else {
                            choice.putNull("finish_reason");
                            if (textPart.equals("split-")) delta.put("role", "assistant");
                            delta.put("content", textPart);
                        }
                        out.write(OpenAiStreamChunks.frame(JSON.writeValueAsBytes(frame)));
                    }
                    out.write(OpenAiStreamChunks.DONE);
                    return;
                }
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
                var content = received.path("messages").get(0).path("content");
                // The json-answer marker may also arrive as one bounded text block.
                boolean jsonAnswer = "json-answer".equals(text)
                        || (content.isArray()
                                && content.size() == 1
                                && "text".equals(content.get(0).path("type").textValue())
                                && "json-answer"
                                        .equals(content.get(0).path("text").textValue()));
                if (jsonAnswer
                        && "json_object"
                                .equals(received.path("response_format")
                                        .path("type")
                                        .textValue())) {
                    ((ObjectNode) output.path("choices").get(0).path("message"))
                            .put("content", "{\"call\":" + count + "}");
                }
                if ("json-surrogate".equals(text)) {
                    ((ObjectNode) output.at("/choices/0/message")).put("content", "{\"q\":[\"\\uD800\"]}");
                }
                if ("tool-output".equals(text)) {
                    var choice = (ObjectNode) output.path("choices").get(0);
                    choice.put("finish_reason", "tool_calls");
                    var message = (ObjectNode) choice.path("message");
                    message.putNull("content");
                    message.putArray("tool_calls")
                            .addObject()
                            .put("id", "call_1")
                            .put("type", "function")
                            .putObject("function")
                            .put("name", "lookup")
                            .put("arguments", "{\"q\":\"sensitive\"}");
                }
                var usage = output.putObject("usage")
                        .put("prompt_tokens", 2)
                        .put("completion_tokens", 1)
                        .put("total_tokens", 3);
                if ("inconsistent usage total".equals(text)) usage.put("total_tokens", 5);
                if ("declined answer".equals(text))
                    ((ObjectNode) output.at("/choices/0/message"))
                            .putNull("content")
                            .put("refusal", "declined");
                if ("short answer".equals(text)) ((ObjectNode) output.at("/choices/0")).put("finish_reason", "length");
                if ("empty answer".equals(text)) ((ObjectNode) output.at("/choices/0/message")).put("content", "");
                if ("malformed refusal".equals(text)) {
                    // A structured message.refusal next to a valid answer is a malformed reply.
                    ((ObjectNode) output.at("/choices/0/message"))
                            .putObject("refusal")
                            .put("text", "private-refusal-marker");
                }
                if ("mixed chat error".equals(text)) {
                    // A top-level error object next to a valid answer and usage is a malformed reply.
                    output.putObject("error").put("message", "private-mixed-error-marker");
                }
                if ("plain surrogate text".equals(text)) {
                    // An unpaired surrogate in plain assistant text is never cached.
                    ((ObjectNode) output.at("/choices/0/message")).put("content", "answer-" + count + (char) 0xD800);
                }
                send(exchange, output);
            }
        }

        void embed(HttpExchange exchange) throws IOException {
            try (exchange) {
                String text = read(exchange).path("input").textValue();
                embeddingInput.set(text);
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
                else if (text != null && text.startsWith("diagonal cache "))
                    vector.add(1).add(1);
                else vector.add(1).add("clear question".equals(text) ? 0 : 0.05);
                response.putObject("usage").put("prompt_tokens", 2).put("total_tokens", 2);
                // A valid vector that also carries a top-level error object is a malformed reply.
                if ("mixed vector".equals(text)) response.putObject("error").put("message", "private-vector-error");
                send(exchange, response);
            }
        }

        void inspect(HttpExchange exchange) throws IOException {
            try (exchange) {
                inspectorAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                String text = read(exchange).path("text").textValue();
                inspectionCount.incrementAndGet();
                var update = presidioBeforeReply.getAndSet(null);
                if (update != null) update.run();
                // A malformed analyzer document must not hide an authorization change seen during inspection.
                if ("malformed policy change".equals(text)) {
                    send(exchange, JSON.createObjectNode());
                    return;
                }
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
