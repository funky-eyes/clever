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
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.REDACT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;

class LlmChatPolicyHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-chat-policy-signing-key-123"));

    @Test
    @Timeout(30)
    void enforcesBeforeProviderAndCacheAndIsolatesCachedChatByCallerTeamAndRevision() throws Exception {
        var hits = new AtomicInteger();
        var received = new AtomicReference<JsonNode>();
        var streamFinish = new AtomicReference<CountDownLatch>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> complete(exchange, hits, received, streamFinish));
        upstream.start();
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setMaximumPoolSize(4);
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("chat-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("chat-team", "", owner.id(), List.of())
                    .id();
            var outside = identities.createUser("chat-outsider", null, null, "hash", false, List.of());
            var otherTeam = identities
                    .createTeam("chat-other", "", outside.id(), List.of())
                    .id();
            var registry = new JdbcLlmRegistry(
                    db, SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            var model = model(registry, team, base);
            var other = model(registry, otherTeam, base);
            String first = token(registry, owner.id(), model);
            String second = token(registry, owner.id(), model);
            String foreign = token(registry, outside.id(), other);
            var rules = List.of(
                    new LlmChatGuardrails.Rule(INPUT, BLOCK, "deny-this"),
                    new LlmChatGuardrails.Rule(INPUT, REDACT, "input-marker"),
                    new LlmChatGuardrails.Rule(OUTPUT, REDACT, "output-marker"));
            var monitor = new LlmChatGuardrails.Policy(MONITOR, rules);
            var enforce = new LlmChatGuardrails.Policy(ENFORCE, rules);
            updatePolicy(registry, model, 0, monitor);
            updatePolicy(registry, other, 0, null);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), JWT, new JdbcApiTokenStore(db), identities, sessions);
            long now = Instant.now().getEpochSecond();
            String operator = sessions.issue(JWT, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var usage = new JdbcLlmUsageStore(db);
            try (var adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                var router = new Router();
                new OpenAiApi(new LlmCallerAccess(auth, registry, target), adapter, 65536).register(router);
                new LlmManagementApi(auth, registry, target, null).register(router, usage);
                try (var gateway = new NettyHttp1TestServer(router);
                        var exports = new LlmCloudUsageCapture(transport, usage);
                        var cacheExports = new LlmCloudUsageCapture(transport, usage, true)) {
                    var original = gateway.post(CHAT, first, prompt("hello"));
                    var equivalent = gateway.post(
                            CHAT,
                            first,
                            "{\"messages\":[{\"content\":\"hello\",\"role\":\"user\"}],\"model\":\"chat\"}");
                    assertThat(message(original)).isEqualTo(message(equivalent)).isEqualTo("answer");
                    assertThat(equivalent.headers().firstValue("x-clever-cache"))
                            .contains("hit");
                    assertThat(json(original, 200).path("id"))
                            .isNotEqualTo(json(equivalent, 200).path("id"));
                    assertThat(json(original, 200).path("usage"))
                            .isEqualTo(json(equivalent, 200).path("usage"));
                    assertThat(original.headers().firstValue("x-clever-request-id"))
                            .isNotEqualTo(equivalent.headers().firstValue("x-clever-request-id"));
                    assertThat(hits).hasValue(1);
                    var event = exports.finish(1).getFirst();
                    var combined = cacheExports.finish(2);
                    assertThat(combined).containsOnlyOnce(event);
                    var saved = combined.stream()
                            .filter(n -> !n.equals(event))
                            .findFirst()
                            .orElseThrow();
                    assertThat(saved.propertyNames())
                            .containsExactlyInAnyOrder(
                                    "schema_version",
                                    "event_type",
                                    "cache_layer",
                                    "occurred_at",
                                    "saved_input_tokens",
                                    "saved_output_tokens",
                                    "saved_total_tokens");
                    assertThat(saved.path("event_type").asString()).isEqualTo("cache_hit");
                    assertThat(saved.path("cache_layer").asString()).isEqualTo("exact");
                    assertThat(saved.path("schema_version").asString()).isEqualTo("1.0");
                    assertThat(Instant.parse(saved.path("occurred_at").asString())
                                    .toEpochMilli())
                            .isPositive();
                    assertThat(saved.path("saved_input_tokens").longValue()).isEqualTo(5);
                    assertThat(saved.path("saved_output_tokens").longValue()).isEqualTo(3);
                    assertThat(saved.path("saved_total_tokens").longValue()).isEqualTo(8);
                    assertThat(saved.toString())
                            .doesNotContain(first, team, "test-provider-only-secret", "hello", "answer", "provider-id");
                    assertThat(event.path("total_tokens").longValue()).isEqualTo(8);
                    assertThat(event.path("stream").booleanValue()).isFalse();
                    assertThat(event.toString())
                            .doesNotContain(first, team, "test-provider-only-secret", "hello", "answer", "provider-id");
                    assertThat(message(gateway.post(CHAT, second, prompt("hello"))))
                            .isEqualTo("answer");
                    assertThat(message(gateway.post(CHAT, foreign, prompt("hello"))))
                            .isEqualTo("answer");
                    assertThat(message(gateway.post(
                                    CHAT,
                                    first,
                                    "{\"temperature\":0.1," + prompt("hello").substring(1))))
                            .isEqualTo("answer");
                    assertThat(hits).hasValue(4);

                    assertThat(message(gateway.post(CHAT, first, prompt("deny-this"))))
                            .isEqualTo("answer");
                    assertThat(message(gateway.post(CHAT, first, prompt("deny-this"))))
                            .isEqualTo("answer");
                    assertThat(hits).hasValue(6);
                    updatePolicy(registry, model, 1, enforce);
                    assertThat(json(gateway.post(CHAT, first, prompt("deny-this")), 422)
                                    .path("error")
                                    .path("code")
                                    .textValue())
                            .isEqualTo("guardrail_blocked");
                    assertThat(hits).hasValue(6);
                    assertThat(gateway.post(CHAT, first, prompt("hello"))
                                    .headers()
                                    .firstValue("x-clever-cache"))
                            .isEmpty();
                    assertThat(message(gateway.post(CHAT, first, prompt("input-marker"))))
                            .isEqualTo("answer");
                    assertThat(received.get()
                                    .path("messages")
                                    .get(0)
                                    .path("content")
                                    .textValue())
                            .isEqualTo("[REDACTED]");
                    assertThat(message(gateway.post(CHAT, first, prompt("needs-mask"))))
                            .isEqualTo("[REDACTED]");
                    assertThat(message(gateway.post(CHAT, first, prompt("needs-mask"))))
                            .isEqualTo("[REDACTED]");
                    assertThat(message(gateway.post(CHAT, foreign, prompt("needs-mask"))))
                            .isEqualTo("output-marker");
                    assertThat(hits).hasValue(11);

                    String streamRequest =
                            "{\"stream\":true," + prompt("needs-mask").substring(1);
                    var stream = gateway.post(CHAT, first, streamRequest);
                    assertThat(stream.statusCode()).isEqualTo(200);
                    assertThat(stream.body()).contains("[REDACTED]", "[DONE]").doesNotContain("output-", "marker");
                    assertThat(stream.headers().firstValue("x-clever-cache")).isEmpty();
                    assertThat(hits).hasValue(12);
                    String summary = "/v1/request-explanations";
                    assertThat(explanation(gateway, summary + lookup(stream), first)
                                    .path("reason")
                                    .asText())
                            .isEqualTo("completed");

                    updatePolicy(
                            registry,
                            model,
                            2,
                            new LlmChatGuardrails.Policy(
                                    ENFORCE, List.of(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, "output-marker"))));
                    var release = new CountDownLatch(1);
                    streamFinish.set(release);
                    try {
                        var blocked = gateway.postStream(CHAT, first, streamRequest, Map.of());
                        try (var body = blocked.body()) {
                            assertThat(blocked.statusCode()).isEqualTo(200);
                            String request = lookup(blocked);
                            String detail = "/teams/" + team + "/llm/usage/explain" + request;
                            var pending = explanation(gateway, summary + request, first);
                            assertThat(pending.path("reason").asText()).isEqualTo("stream_guardrail_pending");
                            assertThat(pending.has("attempt_outcome")).isFalse();
                            assertThat(explanation(gateway, detail, operator)
                                            .path("reason")
                                            .asText())
                                    .isEqualTo("stream_guardrail_pending");
                            release.countDown();
                            assertThat(new String(body.readAllBytes(), StandardCharsets.UTF_8))
                                    .contains("guardrail_blocked")
                                    .doesNotContain("output-marker", "[DONE]");
                            var caller = explanation(gateway, summary + request, first);
                            assertThat(caller.path("reason").asText()).isEqualTo("guardrail_blocked");
                            assertThat(caller.has("attempts")).isFalse();
                            assertThat(caller.has("attempt_outcome")).isFalse();
                            var recorded = explanation(gateway, detail, operator);
                            long deadline = System.nanoTime() + TIMEOUT.toNanos();
                            while ("pending"
                                            .equals(recorded.path("attempts")
                                                    .path(0)
                                                    .path("outcome")
                                                    .asText())
                                    && System.nanoTime() < deadline) {
                                Thread.sleep(Duration.ofMillis(10));
                                recorded = explanation(gateway, detail, operator);
                            }
                            assertThat(recorded.path("reason").asText()).isEqualTo("guardrail_blocked");
                            assertThat(recorded.path("attempts").size()).isOne();
                            assertThat(recorded.path("attempts")
                                            .path(0)
                                            .path("outcome")
                                            .asText())
                                    .isEqualTo("success");
                        }
                    } finally {
                        release.countDown();
                    }
                    var path = "/teams/" + team + "/llm/models/" + model.id() + "/chat-policy";
                    var configJson = OpenAiChatJson.JSON.readTree(
                            """
                        {"version":3,"guardrails":{"mode":"enforce","rules":[
                           {"direction":"input","action":"redact","pii":"email"},
                           {"direction":"input","action":"block","pii":"bank_card"},
                           {"direction":"output","action":"redact","regex":"output-(marker)","capture_group":1}]},
                         "cache_ttl_seconds":60}
                        """);
                    var before = hits.get();
                    assertThat(gateway.put(path, first, configJson.toString()).statusCode())
                            .isIn(401, 403);
                    assertThat(gateway.put(path, operator, configJson.toString().replace("bank_card", "unknown"))
                                    .statusCode())
                            .isEqualTo(400);
                    assertThat(registry.chatPolicy(team, model.id()).version()).isEqualTo(3);
                    var stored = json(gateway.put(path, operator, configJson.toString()), 200);
                    assertThat(stored.at("/guardrails/rules")).isEqualTo(configJson.at("/guardrails/rules"));
                    assertThat(json(gateway.get(path, operator), 200).at("/guardrails/rules"))
                            .isEqualTo(configJson.at("/guardrails/rules"));
                    assertThat(gateway.put(path, operator, configJson.toString())
                                    .statusCode())
                            .isEqualTo(409);
                    var card = prompt("4111 1111 1111 1111");
                    assertThat(gateway.post(CHAT, null, card).statusCode()).isEqualTo(401);
                    assertThat(gateway.post(CHAT, first, card).statusCode()).isEqualTo(422);
                    assertThat(hits).hasValue(before);
                    for (int count = 1; count <= 2; count++) {
                        var allowed = gateway.post(CHAT, first, prompt("test@example.invalid"));
                        assertThat(message(allowed)).isEqualTo("answer");
                        assertThat(received.get().at("/messages/0/content").asText())
                                .isEqualTo("[REDACTED]");
                        assertThat(hits).hasValue(before + count);
                    }
                    assertThat(message(gateway.post(CHAT, first, prompt("needs-mask"))))
                            .isEqualTo("output-[REDACTED]");
                    var scoped = gateway.post(CHAT, first, streamRequest);
                    assertThat(scoped.statusCode()).isEqualTo(200);
                    assertThat(scoped.body())
                            .contains("output-", "[REDACTED]", "[DONE]")
                            .doesNotContain("marker");
                    assertThat(hits).hasValue(before + 4);
                    assertThat(message(gateway.post(CHAT, foreign, prompt("test@example.invalid"))))
                            .isEqualTo("answer");
                    assertThat(received.get().at("/messages/0/content").asText())
                            .isEqualTo("test@example.invalid");
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    @Timeout(30)
    void latestTurnIsAppliedBeforeCacheAndDispatchForJsonAndStreaming() throws Exception {
        var hits = new AtomicInteger();
        var received = new AtomicReference<JsonNode>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> complete(exchange, hits, received, new AtomicReference<>()));
        upstream.start();
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("window-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("window-team", "", owner.id(), List.of())
                    .id();
            var registry = new JdbcLlmRegistry(
                    db, SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            var model = model(
                    registry, team, "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
            String caller = token(registry, owner.id(), model);
            var policy = LlmChatGuardrails.Policy.parse(
                    OpenAiChatJson.JSON.readTree(
                            """
                    {"mode":"enforce","input_messages":"latest_turn","rules":[
                      {"direction":"input","action":"block","literal":"deny-this"},
                      {"direction":"input","action":"redact","literal":"secret"}]}
                    """));
            updatePolicy(registry, model, 0, policy);
            assertThat(registry.chatPolicy(team, model.id()).guardrails()).isEqualTo(policy);
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            try (var adapter = new OpenAiChatAdapter(
                    transport, TIMEOUT, 65536, 65536, PlatformRuntimeMetrics.disabled(), new JdbcLlmUsageStore(db))) {
                var router = new Router();
                new OpenAiApi(
                                new LlmCallerAccess(
                                        auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                                adapter,
                                65536)
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String history =
                            """
                            {"model":"chat","messages":[{"role":"user","content":"deny-this"},
                             {"role":"assistant","content":"answered"},{"role":"user","content":"clean"}]}
                            """;
                    assertThat(gateway.post(CHAT, caller, history).statusCode()).isEqualTo(200);
                    assertThat(gateway.post(CHAT, caller, history).headers().firstValue("x-clever-cache"))
                            .contains("hit");
                    assertThat(hits).hasValue(1);
                    String allowedStream = history.replace("{\"model\"", "{\"stream\":true,\"model\"");
                    var streamed = gateway.post(CHAT, caller, allowedStream);
                    assertThat(streamed.statusCode()).isEqualTo(200);
                    assertThat(streamed.body()).contains("[DONE]");
                    assertThat(hits).hasValue(2);
                    String blocked = history.replace("clean", "deny-this");
                    assertThat(gateway.post(CHAT, caller, blocked).statusCode()).isEqualTo(422);
                    assertThat(gateway.post(CHAT, caller, blocked.replace("{\"model\"", "{\"stream\":true,\"model\""))
                                    .statusCode())
                            .isEqualTo(422);
                    assertThat(hits).hasValue(2);
                    String redacted = history.replace("clean", "secret");
                    assertThat(gateway.post(CHAT, caller, redacted).statusCode())
                            .isEqualTo(200);
                    assertThat(received.get().at("/messages/0/content").asText())
                            .isEqualTo("deny-this");
                    assertThat(received.get().at("/messages/2/content").asText())
                            .isEqualTo("[REDACTED]");
                    updatePolicy(
                            registry,
                            model,
                            1,
                            new LlmChatGuardrails.Policy(
                                    ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, BLOCK, "deny-this"))));
                    assertThat(gateway.post(CHAT, caller, history).statusCode()).isEqualTo(422);
                    assertThat(hits).hasValue(3);
                    var mixed = LlmChatGuardrails.Policy.parse(
                            OpenAiChatJson.JSON.readTree(
                                    """
                            {"mode":"enforce","input_messages":"latest_turn","rules":[
                              {"direction":"input","action":"block","literal":"deny-this","input_messages":"all"},
                              {"direction":"input","action":"redact","literal":"secret","input_messages":"latest_turn"}]}
                            """));
                    updatePolicy(registry, model, 2, mixed);
                    assertThat(registry.chatPolicy(team, model.id()).guardrails())
                            .isEqualTo(mixed);
                    assertThat(gateway.post(CHAT, caller, history).statusCode()).isEqualTo(422);
                    assertThat(gateway.post(CHAT, caller, allowedStream).statusCode())
                            .isEqualTo(422);
                    assertThat(hits).hasValue(3);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    @Timeout(30)
    void boundGuardsRecheckCachedJsonAndHoldSseWhileEmbeddingUsesTheCallersGrant() throws Exception {
        var chatHits = new AtomicInteger();
        var embeddingHits = new AtomicInteger();
        var embeddingText = new AtomicReference<JsonNode>();
        var embeddingAuth = new AtomicReference<String>();
        var deny = new AtomicReference<>("deny example");
        var outage = new AtomicReference<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(
                CHAT, exchange -> complete(exchange, chatHits, new AtomicReference<>(), new AtomicReference<>()));
        upstream.createContext(
                "/v1/embeddings",
                exchange -> classify(exchange, embeddingHits, embeddingText, embeddingAuth, deny.get(), outage.get()));
        upstream.start();

        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setMaximumPoolSize(4);
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("bound-owner", null, null, "hash", false, List.of());
            var outside = identities.createUser("bound-outsider", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("bound-team", "", owner.id(), List.of())
                    .id();
            var foreignTeam = identities
                    .createTeam("foreign-team", "", outside.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            var chat = model(registry, team, base);
            var foreign = model(registry, foreignTeam, base);
            var embedding = new LlmRegistry.Model(
                    id(), team, "embed", chat.providerId(), "vectors", true, 0, LlmRegistry.Capability.EMBEDDINGS);
            registry.createModel(embedding);
            var caller = issue(registry, owner.id(), team, Set.of(chat.id(), embedding.id()));
            var noEmbedding = issue(registry, owner.id(), team, Set.of(chat.id()));
            String unrelated = token(registry, outside.id(), foreign);
            updatePolicy(registry, chat, 0, null);
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var callers = new LlmCallerAccess(auth, registry, target);
            var usage = new JdbcLlmUsageStore(db);
            String configText =
                    """
                    {"definitions":[
                        {"id":"keyword","local":{"mode":"enforce","rules":[
                          {"direction":"input","action":"redact","literal":"private","case_sensitive":false}]}},
                        {"id":"regex","local":{"mode":"enforce","rules":[
                          {"direction":"input","action":"block","regex":"(?i)ticket-[0-9]{2}"}]}},
                        {"id":"semantic","semantic":{
                          "embedding_model_id":"%s","mode":"enforce","direction":"both","timeout_ms":1000,
                          "deny_examples":["deny example"],"allow_examples":["allow example","ambiguous example"],
                          "deny_threshold":0.99,"allow_threshold":0.99}}],
                     "bindings":[
                        {"guardrail_id":"keyword","scope":"deployment"},
                        {"guardrail_id":"regex","scope":"model","scope_id":"%s"},
                        {"guardrail_id":"semantic","scope":"team","scope_id":"%s"},
                        {"guardrail_id":"semantic","scope":"caller","scope_id":"%s","priority":9}]}
                    """
                            .formatted(embedding.id(), chat.id(), team, caller.jti());
            try (var adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                String bearer = JWT.issueApiToken(caller);
                var events = new java.util.concurrent.CopyOnWriteArrayList<LlmChatGuardrails.Event>();
                var spans = new java.util.concurrent.CopyOnWriteArrayList<SpanData>();
                try (var tracer = new TelemetryTracer(true, 1, spans::add);
                        var gateway = boundGateway(callers, adapter, configText, events, tracer)) {
                    assertThat(json(gateway.post(CHAT, bearer, prompt("TICKET-42")), 422)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(embeddingHits).hasValue(0);
                    assertThat(chatHits).hasValue(0);
                    assertThat(json(gateway.post(CHAT, JWT.issueApiToken(noEmbedding), prompt("clean")), 503)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_unavailable");
                    assertThat(embeddingHits).hasValue(0);
                    assertThat(chatHits).hasValue(0);
                    assertThat(message(gateway.post(CHAT, unrelated, prompt("TICKET-42"))))
                            .isEqualTo("answer");
                    assertThat(embeddingHits).hasValue(0);

                    assertThat(message(gateway.post(CHAT, bearer, prompt("clean"))))
                            .isEqualTo("answer");
                    assertThat(embeddingHits).hasValue(2);
                    assertThat(embeddingAuth.get()).isEqualTo("Bearer test-provider-only-secret");
                    assertThat(gateway.post(CHAT, bearer, prompt("clean"))
                                    .headers()
                                    .firstValue("x-clever-cache"))
                            .contains("hit");
                    assertThat(embeddingHits).hasValue(4);
                    assertThat(chatHits).hasValue(2);

                    deny.set("clean");
                    assertThat(json(gateway.post(CHAT, bearer, prompt("clean")), 422)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(chatHits).hasValue(2);
                    deny.set("deny example");

                    var blockedToolHistory = gateway.post(
                            CHAT,
                            bearer,
                            """
                            {"model":"chat","messages":[{"role":"user","content":"clean"},
                             {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                              "function":{"name":"lookup","arguments":"deny example"}}]},
                             {"role":"tool","tool_call_id":"call_1","content":"done"}]}
                            """);
                    assertThat(json(blockedToolHistory, 422).at("/error/code").asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(embeddingText.get().toString()).contains("deny example");
                    assertThat(chatHits).hasValue(2);

                    assertThat(json(gateway.post(CHAT, bearer, prompt("ambiguous example")), 422)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(json(gateway.post(CHAT, bearer, prompt("unknown topic")), 422)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(chatHits).hasValue(2);

                    String stream = prompt("stream safe").replace("{\"model\"", "{\"stream\":true,\"model\"");
                    spans.clear();
                    var blocked = gateway.post(CHAT, bearer, stream);
                    assertThat(blocked.statusCode()).isEqualTo(200);
                    assertThat(blocked.body())
                            .contains("guardrail_blocked")
                            .doesNotContain("output-", "marker", "[DONE]");
                    assertThat(embeddingText.get().toString()).contains("output-marker");
                    // The output guard receives the frames before deciding whether the caller may see them.
                    assertThat(spans)
                            .filteredOn(span -> span.attributes().containsKey("clever.llm.sse.upstream.events"))
                            .singleElement()
                            .satisfies(span -> assertThat(span.attributes())
                                    .containsEntry("clever.llm.sse.upstream.events", 4L)
                                    .containsEntry("clever.llm.sse.downstream.writes", 4L));
                    assertThat(spans.toString())
                            .doesNotContain("stream safe", "output-", "marker", bearer, "test-provider-only-secret");
                    assertThat(blocked.body()).doesNotContain("clever.llm.sse.");

                    outage.set("output-marker");
                    var failed = gateway.post(CHAT, bearer, stream);
                    assertThat(failed.body()).contains("guardrail_unavailable").doesNotContain("marker", "[DONE]");
                    outage.set("needs-mask");
                    var unavailable = gateway.post(CHAT, bearer, prompt("needs-mask"));
                    assertThat(json(unavailable, 503).at("/error/code").asText())
                            .isEqualTo("guardrail_unavailable");
                    outage.set("answer");
                    assertThat(json(gateway.post(CHAT, bearer, prompt("disallowed output outage")), 502)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_unavailable");
                    assertThat(events)
                            .contains(
                                    new LlmChatGuardrails.Event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK),
                                    new LlmChatGuardrails.Event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.ERROR),
                                    new LlmChatGuardrails.Event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK),
                                    new LlmChatGuardrails.Event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.ERROR));
                }

                String failOpen =
                        configText.replace("\"timeout_ms\":1000", "\"timeout_ms\":1000,\"output_fail_open\":true");
                try (var gateway = boundGateway(callers, adapter, failOpen, events, TelemetryTracer.disabled())) {
                    outage.set("answer");
                    assertThat(message(gateway.post(CHAT, bearer, prompt("PrIvAtE"))))
                            .isEqualTo("answer");
                    assertThat(embeddingText.get().toString()).contains("answer");
                    outage.set("[REDACTED]");
                    assertThat(json(gateway.post(CHAT, bearer, prompt("PrIvAtE")), 503)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_unavailable");
                    assertThat(embeddingText.get().toString())
                            .contains("[REDACTED]")
                            .doesNotContain("PrIvAtE");
                }

                String monitor = configText.replace(
                        "\"mode\":\"enforce\",\"direction\":\"both\"", "\"mode\":\"monitor\",\"direction\":\"both\"");
                try (var gateway = boundGateway(callers, adapter, monitor, events, TelemetryTracer.disabled())) {
                    outage.set("answer");
                    assertThat(message(gateway.post(CHAT, bearer, prompt("ambiguous example"))))
                            .isEqualTo("answer");
                    assertThat(events)
                            .contains(new LlmChatGuardrails.Event(INPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
                }
                String overlaps =
                        """
                        {"definitions":[{"id":"global","local":{"mode":"enforce","rules":[
                          {"direction":"input","action":"block","literal":"scoped-text"}]},
                          "exclude":[{"scope":"caller","scope_id":"%s"}]}],
                         "bindings":[
                          {"guardrail_id":"global","scope":"deployment"},
                          {"guardrail_id":"global","scope":"model","scope_id":"%s","priority":10},
                          {"guardrail_id":"global","scope":"caller","scope_id":"%s","priority":20}]}
                        """
                                .formatted(caller.jti(), chat.id(), caller.jti());
                try (var gateway = boundGateway(callers, adapter, overlaps, events, TelemetryTracer.disabled())) {
                    int before = chatHits.get();
                    assertThat(message(gateway.post(CHAT, bearer, prompt("scoped-text"))))
                            .isEqualTo("answer");
                    assertThat(json(gateway.post(CHAT, JWT.issueApiToken(noEmbedding), prompt("scoped-text")), 422)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(chatHits).hasValue(before + 1);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static NettyHttp1TestServer boundGateway(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            String config,
            List<LlmChatGuardrails.Event> events,
            TelemetryTracer tracer)
            throws Exception {
        var router = new Router();
        var guardrails = new LlmChatGuardrails(null, events::add, LlmGuardrailBindings.parse(config));
        new OpenAiApi(callers, adapter, 65536, 65536, null, tracer, guardrails).register(router);
        return new NettyHttp1TestServer(router);
    }

    private static void classify(
            HttpExchange exchange,
            AtomicInteger hits,
            AtomicReference<JsonNode> text,
            AtomicReference<String> auth,
            String deny,
            String outage)
            throws IOException {
        try (exchange) {
            hits.incrementAndGet();
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            var request = OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes());
            var input = request.path("input");
            text.set(input);
            for (var value : input) {
                if (value.asText().equals(outage)) {
                    exchange.sendResponseHeaders(502, -1);
                    return;
                }
            }
            var response =
                    OpenAiChatJson.JSON.createObjectNode().put("object", "list").put("model", "vectors");
            var data = response.putArray("data");
            for (int i = input.size() - 1; i >= 0; i--) {
                String item = input.get(i).asText();
                var vector = data.addObject()
                        .put("object", "embedding")
                        .put("index", i)
                        .putArray("embedding");
                if (Set.of("deny example", "ambiguous example", "output-marker").contains(item) || item.equals(deny))
                    vector.add(1).add(0);
                else if (item.equals("unknown topic")) vector.add(-1).add(0);
                else vector.add(0).add(1);
            }
            response.putObject("usage").put("prompt_tokens", 2).put("total_tokens", 2);
            byte[] body = OpenAiChatJson.JSON.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static LlmRegistry.Model model(JdbcLlmRegistry registry, String team, String base) throws Exception {
        var provider = new LlmRegistry.Provider(id(), team, "test", base, "openai", true, true, 0);
        registry.createProvider(provider, "test-provider-only-secret");
        var model = new LlmRegistry.Model(id(), team, "chat", provider.id(), "native", true, 0);
        registry.createModel(model);
        return model;
    }

    private static String token(JdbcLlmRegistry registry, String user, LlmRegistry.Model model) throws Exception {
        return JWT.issueApiToken(issue(registry, user, model.teamId(), Set.of(model.id())));
    }

    private static ApiTokenRecord issue(JdbcLlmRegistry registry, String user, String team, Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var token = new ApiTokenRecord(
                id(), user, "caller-" + id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(token, models);
        return token;
    }

    private static void updatePolicy(
            JdbcLlmRegistry registry, LlmRegistry.Model model, long version, LlmChatGuardrails.Policy guardrails)
            throws Exception {
        registry.replaceChatPolicy(model.teamId(), model.id(), new LlmRegistry.ChatPolicy(version, guardrails, 60));
    }

    private static String prompt(String text) {
        return "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"" + text + "\"}]}";
    }

    private static JsonNode json(HttpResponse<String> reply, int status) {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(status);
        return OpenAiChatJson.JSON.readTree(reply.body());
    }

    private static String lookup(HttpResponse<?> response) {
        return "?request_id="
                + response.headers().firstValue("x-clever-request-id").orElseThrow();
    }

    private static JsonNode explanation(NettyHttp1TestServer gateway, String path, String bearer) throws Exception {
        var response = gateway.get(path, bearer);
        assertThat(response.headers().firstValue("cache-control")).contains("no-store");
        return json(response, 200).path("explanation");
    }

    private static String message(HttpResponse<String> reply) {
        return json(reply, 200)
                .path("choices")
                .get(0)
                .path("message")
                .path("content")
                .textValue();
    }

    private static void complete(
            HttpExchange exchange,
            AtomicInteger hits,
            AtomicReference<JsonNode> received,
            AtomicReference<CountDownLatch> streamFinish)
            throws IOException {
        try (exchange) {
            hits.incrementAndGet();
            var request = OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes());
            received.set(request);
            if (request.path("stream").asBoolean(false)) {
                exchange.getResponseHeaders().set("content-type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                for (String part : List.of(
                        sse("{\"role\":\"assistant\",\"content\":\"output-\"}", "null"),
                        sse("{\"content\":\"marker\"}", "null"),
                        sse("{}", "\"stop\""),
                        "data: [DONE]\n\n")) {
                    var finish = streamFinish.get();
                    if (finish != null && part.equals("data: [DONE]\n\n")) {
                        try {
                            if (!finish.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                                throw new IOException("Timed out waiting to finish the fixture stream");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                    }
                    exchange.getResponseBody().write(part.getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                }
                return;
            }
            String text = "needs-mask"
                            .equals(request.path("messages")
                                    .get(0)
                                    .path("content")
                                    .textValue())
                    ? "output-marker"
                    : "answer";
            byte[] body =
                    """
                    {"id":"provider-id","object":"chat.completion","created":1,"model":"native",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
                    """
                            .formatted(text)
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static String sse(String delta, String reason) {
        return "data: {\"id\":\"provider-stream\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"native\","
                + "\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + reason + "}]}\n\n";
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
