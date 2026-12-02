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
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class LlmAdvancedRoutingHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final int LIMIT = 65536;
    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("only-a-test-advanced-routing-signing-key"));

    @Test
    @Timeout(30)
    void routesAndJudgesUsingAuthorizedMeteredTargetsOnRealHttp() throws Exception {
        try (var fixture = new Upstream();
                var transport = new ApacheLlmTransport(4, TIMEOUT)) {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setMaximumPoolSize(8);
            try (var db = new HikariDataSource(config)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("routing-owner", null, null, "hash", false, List.of());
                var team = identities
                        .createTeam("routing-team", "", owner.id(), List.of())
                        .id();
                var registry = new JdbcLlmRegistry(
                        db,
                        SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
                var general = provider(registry, team, fixture, "general");
                var expert = provider(registry, team, fixture, "expert");
                var judge = provider(registry, team, fixture, "judge");
                var vectors = provider(registry, team, fixture, "vectors");
                var chat = new LlmRegistry.Model(id(), team, "chat", general, "general", true, 0);
                var embedding = new LlmRegistry.Model(
                        id(), team, "embedding", vectors, "vector-model", true, 0, LlmRegistry.Capability.EMBEDDINGS);
                registry.createModel(chat);
                registry.createModel(embedding);
                registry.replaceFallbacks(
                        team,
                        chat.id(),
                        new LlmRegistry.Fallbacks(
                                0,
                                List.of(
                                        new LlmRegistry.Target(expert, "expert"),
                                        new LlmRegistry.Target(judge, "judge"))));
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        JWT,
                        new JdbcApiTokenStore(db),
                        identities,
                        new SessionTokenService(new JdbcSessionTokenStore(db)));
                var usage = new JdbcLlmUsageStore(db);
                var quota = new JdbcLlmQuotaStore(db);
                var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                String authorized = token(registry, owner.id(), team, Set.of(chat.id(), embedding.id()));
                String chatOnly = token(registry, owner.id(), team, Set.of(chat.id()));
                String outsider = token(registry, owner.id(), team, Set.of(embedding.id()));
                try (var adapter = new OpenAiChatAdapter(
                        transport, TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage)) {
                    var router = new Router();
                    new OpenAiApi(new LlmCallerAccess(auth, registry, target), adapter, LIMIT).register(router);
                    try (var gateway = new NettyHttp1TestServer(router)) {
                        checkSemantic(
                                gateway,
                                fixture,
                                registry,
                                usage,
                                team,
                                chat,
                                embedding,
                                general,
                                expert,
                                vectors,
                                authorized,
                                chatOnly,
                                outsider);
                        checkEnsemble(
                                gateway,
                                fixture,
                                registry,
                                usage,
                                quota,
                                team,
                                chat,
                                general,
                                expert,
                                judge,
                                authorized);
                        checkClassifiers(
                                gateway, fixture, registry, usage, team, owner.id(), chat, general, expert, chatOnly);
                    }
                }
            }
        }
    }

    private static void checkClassifiers(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            String team,
            String owner,
            LlmRegistry.Model chat,
            String general,
            String expert,
            String chatOnly)
            throws Exception {
        var google = classifier(registry, fixture, team, "google", "gemini-decision-1", "/v1beta");
        var jev = classifier(registry, fixture, team, "typesafe", "jev-latest", "/v1");
        String grant = token(registry, owner, team, Set.of(chat.id(), google.id(), jev.id()));
        var routing = registry.fallbacks(team, chat.id());
        registry.replaceFallbacks(
                team,
                chat.id(),
                new LlmRegistry.Fallbacks(
                        routing.version(),
                        routing.targets(),
                        routing.strategy(),
                        routing.primaryWeight(),
                        routing.retryPolicy(),
                        null,
                        0,
                        new LlmRoutingTags(List.of(), Map.of(expert, List.of("expert-only")))));
        var config = JSON.createObjectNode().put("default_provider_id", general).put("failure_mode", "default");
        config.putObject("classifier").put("type", "gemini_decision").put("model_id", google.id());
        var routes = config.putArray("routes");
        routes.addObject().put("name", "general").put("provider_id", general).put("description", "General requests");
        routes.addObject().put("name", "expert").put("provider_id", expert).put("description", "Technical questions");
        storeClassifier(registry, chat, config);
        assertThat(answer(gateway.post(CHAT, chatOnly, prompt("route")))).contains("general");
        assertThat(fixture.classifierCalls).hasValue(0);
        var live = gateway.post(CHAT, grant, prompt("route"));
        assertThat(answer(live)).isEqualTo("expert answer");
        assertThat(fixture.classifierKey.get()).isEqualTo("fixture-google");
        assertThat(fixture.classifierPayload.get().at("/input").stringValue(null))
                .isEqualTo("route");
        assertThat(fixture.classifierPayload
                        .get()
                        .at("/questions/route/criteria/route_001")
                        .stringValue(null))
                .isEqualTo("expert: Technical questions");
        assertThat(attempts(usage, team, live))
                .extracting(LlmUsageStore.Attempt::operation)
                .containsExactly("DECISIONS", "CHAT");
        assertThat(attempts(usage, team, live).getFirst().totalTokens()).isEqualTo(6L);
        assertThat(answer(gateway.post(CHAT, grant, prompt("low")))).contains("general");

        var tagged =
                gateway.post(CHAT, grant, prompt("tagged"), Map.of("x-aisix-routing-tags", List.of("expert-only")));
        assertThat(answer(tagged)).isEqualTo("expert answer");
        var criteria = fixture.classifierPayload.get().at("/questions/route/criteria");
        assertThat(criteria.propertyNames()).containsExactlyInAnyOrder("route_000", "no_match");
        assertThat(criteria.toString()).doesNotContain("General requests");
        int before = fixture.classifierCalls.get();
        assertThat(answer(gateway.post(CHAT, grant, prompt("a".repeat(1025))))).contains("general");
        assertThat(fixture.classifierCalls).hasValue(before);

        config.put("failure_mode", "error");
        storeClassifier(registry, chat, config);
        int chatCalls = fixture.chatCalls.get("general").get()
                + fixture.chatCalls.get("expert").get();
        assertThat(gateway.post(CHAT, grant, prompt("invalid")).statusCode()).isEqualTo(503);
        assertThat(fixture.chatCalls.get("general").get()
                        + fixture.chatCalls.get("expert").get())
                .isEqualTo(chatCalls);

        ((tools.jackson.databind.node.ObjectNode) config.get("classifier"))
                .put("type", "jev")
                .put("model_id", jev.id());
        storeClassifier(registry, chat, config);
        var systemOne = gateway.post(CHAT, grant, prompt("route"));
        assertThat(answer(systemOne)).isEqualTo("expert answer");
        assertThat(fixture.classifierKey.get()).isEqualTo("Bearer fixture-typesafe");
        assertThat(fixture.classifierPayload.get().at("/state").stringValue(null))
                .isEqualTo("route");
        assertThat(fixture.classifierPayload
                        .get()
                        .at("/questions/route/criteria/expert")
                        .stringValue(null))
                .isEqualTo("Technical questions");
        assertThat(attempts(usage, team, systemOne).getFirst().totalTokens()).isEqualTo(5L);
    }

    private static void storeClassifier(JdbcLlmRegistry registry, LlmRegistry.Model chat, JsonNode config)
            throws Exception {
        var settings = LlmSemanticRouting.Settings.parse(config);
        assertThat(LlmSemanticRouting.Settings.parse(settings.toJson())).isEqualTo(settings);
        long version = registry.chatPolicy(chat.teamId(), chat.id()).version();
        registry.replaceChatPolicy(
                chat.teamId(),
                chat.id(),
                new LlmRegistry.ChatPolicy(version, null, 0, null, null, null, settings, null));
    }

    private static LlmRegistry.Model classifier(
            JdbcLlmRegistry registry, Upstream fixture, String team, String adapter, String model, String path)
            throws Exception {
        var provider = new LlmRegistry.Provider(id(), team, adapter, fixture.origin() + path, adapter, true, true, 0);
        registry.createProvider(provider, "fixture-" + adapter);
        var entry = new LlmRegistry.Model(
                id(),
                team,
                "classifier-" + adapter,
                provider.id(),
                model,
                true,
                0,
                LlmRegistry.Capability.SEMANTIC_CLASSIFIER);
        registry.createModel(entry);
        return entry;
    }

    private static void checkSemantic(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            String team,
            LlmRegistry.Model chat,
            LlmRegistry.Model embedding,
            String general,
            String expert,
            String vectors,
            String authorized,
            String chatOnly,
            String outsider)
            throws Exception {
        var settings = new LlmSemanticRouting.Settings(
                embedding.id(),
                0.90,
                general,
                LlmSemanticRouting.FailureMode.DEFAULT,
                List.of(new LlmSemanticRouting.Example("technical example", expert)));
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(0, null, 60, null, null, null, settings, null));
        assertThat(gateway.post(CHAT, outsider, prompt("technical question")).statusCode())
                .isEqualTo(403);
        assertThat(fixture.embeddingCalls).hasValue(0);
        var match = gateway.post(CHAT, authorized, prompt("technical question"));
        assertThat(answer(match)).isEqualTo("expert answer");
        assertThat(match.headers().firstValue("x-clever-cache")).isEmpty();
        assertThat(attempts(usage, team, match))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(vectors, expert);
        assertThat(attempts(usage, team, match))
                .extracting(LlmUsageStore.Attempt::operation)
                .containsExactly("EMBEDDINGS", "CHAT");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("unrelated question"))))
                .contains("general");
        int before = fixture.embeddingCalls.get();
        assertThat(answer(gateway.post(CHAT, chatOnly, prompt("technical question"))))
                .contains("general");
        assertThat(fixture.embeddingCalls).hasValue(before);
        fixture.embeddingOffline.set(true);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical question"))))
                .contains("general");
        var strict = new LlmSemanticRouting.Settings(
                embedding.id(), 0.90, general, LlmSemanticRouting.FailureMode.ERROR, settings.examples());
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(1, null, 60, null, null, null, strict, null));
        int chatBefore = fixture.chatCalls.get("general").get()
                + fixture.chatCalls.get("expert").get();
        assertThat(gateway.post(CHAT, authorized, prompt("technical question")).statusCode())
                .isEqualTo(503);
        assertThat(fixture.chatCalls.get("general").get()
                        + fixture.chatCalls.get("expert").get())
                .isEqualTo(chatBefore);
        fixture.embeddingOffline.set(false);
    }

    private static void checkEnsemble(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            JdbcLlmQuotaStore quota,
            String team,
            LlmRegistry.Model chat,
            String general,
            String expert,
            String judge,
            String authorized)
            throws Exception {
        var guarded = new LlmChatGuardrails.Policy(
                LlmChatGuardrails.Mode.ENFORCE,
                List.of(new LlmChatGuardrails.Rule(
                        LlmChatGuardrails.Direction.OUTPUT, LlmChatGuardrails.Action.REDACT, "private-marker")));
        var ensemble = new LlmChatEnsemble.Settings(List.of(general, expert), judge, 1);
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(2, guarded, 60, null, null, null, null, ensemble));
        int judgeBefore = fixture.chatCalls.get("judge").get();
        var unsupported = JSON.readTree(prompt("test")).deepCopy();
        ((tools.jackson.databind.node.ObjectNode) unsupported).put("stream", true);
        assertThat(gateway.post(CHAT, authorized, unsupported.toString()).statusCode())
                .isEqualTo(400);
        assertThat(fixture.chatCalls.get("judge")).hasValue(judgeBefore);
        var joint = gateway.post(CHAT, authorized, prompt("give a joint answer"));
        assertThat(answer(joint)).isEqualTo("judge answer");
        assertThat(attempts(usage, team, joint))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(general, expert, judge);
        assertThat(fixture.judgePayload.get())
                .contains("expert answer", "[REDACTED]")
                .doesNotContain("private-marker");
        fixture.expertOffline.set(true);
        var partial = gateway.post(CHAT, authorized, prompt("give a joint answer"));
        assertThat(answer(partial)).isEqualTo("judge answer");
        assertThat(fixture.judgePayload.get()).doesNotContain("expert answer");
        fixture.expertOffline.set(false);
        var holdExpert = new CountDownLatch(1);
        fixture.expertHold.set(holdExpert);
        try {
            var timed = gateway.post(CHAT, authorized, prompt("answer with a stalled panel"));
            assertThat(answer(timed)).isEqualTo("judge answer");
            assertThat(fixture.judgePayload.get()).doesNotContain("expert answer");
            String outcome = null;
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (outcome == null && System.nanoTime() < limit) {
                outcome = attempts(usage, team, timed).stream()
                        .filter(entry -> expert.equals(entry.providerId()))
                        .findFirst()
                        .map(LlmUsageStore.Attempt::outcome)
                        .orElse(null);
                if (outcome == null) Thread.sleep(10);
            }
            assertThat(outcome).isEqualTo("TIMEOUT");
        } finally {
            fixture.expertHold.set(null);
            holdExpert.countDown();
        }
        quota.replace(team, LlmQuotaStore.Scope.TARGET, general, 0, new LlmQuotaStore.Limits(null, null, null, 1L));
        assertThat(answer(gateway.post(CHAT, authorized, prompt("check quota"))))
                .isEqualTo("judge answer");
        int generalBefore = fixture.chatCalls.get("general").get();
        assertThat(answer(gateway.post(CHAT, authorized, prompt("quota fallback"))))
                .isEqualTo("judge answer");
        assertThat(fixture.chatCalls.get("general")).hasValue(generalBefore);
        var strict = new LlmChatEnsemble.Settings(List.of(general, expert), judge, 2);
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(3, guarded, 60, null, null, null, null, strict));
        judgeBefore = fixture.chatCalls.get("judge").get();
        assertThat(gateway.post(CHAT, authorized, prompt("need both answers")).statusCode())
                .isGreaterThanOrEqualTo(400);
        assertThat(fixture.chatCalls.get("judge")).hasValue(judgeBefore);
        quota.replace(team, LlmQuotaStore.Scope.TARGET, general, 1, new LlmQuotaStore.Limits(null, null, null, 10000L));
    }

    private static String provider(JdbcLlmRegistry registry, String team, Upstream upstream, String name)
            throws Exception {
        String id = id();
        registry.createProvider(
                new LlmRegistry.Provider(
                        id, team, name, upstream.origin() + "/" + name + "/v1", "openai", true, true, 0),
                "token-" + name);
        return id;
    }

    private static String token(JdbcLlmRegistry registry, String user, String team, Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var record = new ApiTokenRecord(
                id(), user, "fixture-" + id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(record, models);
        return JWT.issueApiToken(record);
    }

    private static List<LlmUsageStore.Attempt> attempts(
            JdbcLlmUsageStore store, String team, HttpResponse<String> response) throws Exception {
        return store.diagnostics(
                team, response.headers().firstValue("x-clever-request-id").orElseThrow());
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static String prompt(String text) {
        var body = JSON.createObjectNode().put("model", "chat");
        body.putArray("messages").addObject().put("role", "user").put("content", text);
        return body.toString();
    }

    private static String answer(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).at("/choices/0/message/content").textValue();
    }

    private static final class Upstream implements AutoCloseable {
        private final Map<String, AtomicInteger> chatCalls =
                Map.of("general", new AtomicInteger(), "expert", new AtomicInteger(), "judge", new AtomicInteger());
        private final AtomicInteger classifierCalls = new AtomicInteger();
        private final AtomicReference<String> classifierKey = new AtomicReference<>();
        private final AtomicReference<JsonNode> classifierPayload = new AtomicReference<>();
        private final AtomicInteger embeddingCalls = new AtomicInteger();
        private final AtomicReference<String> judgePayload = new AtomicReference<>();
        private final AtomicBoolean embeddingOffline = new AtomicBoolean();
        private final AtomicBoolean expertOffline = new AtomicBoolean();
        private final AtomicReference<CountDownLatch> expertHold = new AtomicReference<>();
        private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpServer http;

        private Upstream() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.setExecutor(workers);
            chatCalls
                    .keySet()
                    .forEach(name -> http.createContext("/" + name + "/v1/chat/completions", e -> chat(e, name)));
            http.createContext("/vectors/v1/embeddings", this::embed);
            http.createContext("/v1beta/decisions", exchange -> classify(exchange, true));
            http.createContext("/v1/systemone", exchange -> classify(exchange, false));
            http.start();
        }

        private String origin() {
            return "http://127.0.0.1:" + http.getAddress().getPort();
        }

        private void chat(HttpExchange exchange, String name) throws IOException {
            try (exchange) {
                var input = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (!("Bearer token-" + name)
                        .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                chatCalls.get(name).incrementAndGet();
                if ("expert".equals(name) && expertOffline.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                var hold = "expert".equals(name) ? expertHold.get() : null;
                if (hold != null) {
                    try {
                        hold.await(8, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }
                if ("judge".equals(name)) judgePayload.set(input.toString());
                var result = JSON.createObjectNode()
                        .put("id", name + "-reply")
                        .put("object", "chat.completion")
                        .put("created", 1)
                        .put("model", name);
                result.putArray("choices")
                        .addObject()
                        .put("index", 0)
                        .put("finish_reason", "stop")
                        .putObject("message")
                        .put("role", "assistant")
                        .put("content", "general".equals(name) ? "general private-marker" : name + " answer");
                result.putObject("usage")
                        .put("prompt_tokens", 3)
                        .put("completion_tokens", 2)
                        .put("total_tokens", 5);
                respond(exchange, result);
            }
        }

        private void classify(HttpExchange exchange, boolean gemini) throws IOException {
            try (exchange) {
                classifierCalls.incrementAndGet();
                var headers = exchange.getRequestHeaders();
                classifierKey.set(headers.getFirst(gemini ? "x-goog-api-key" : "Authorization"));
                if (headers.getFirst(gemini ? "Authorization" : "x-goog-api-key") != null) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                var payload = JSON.readTree(exchange.getRequestBody().readAllBytes());
                classifierPayload.set(payload);
                String prompt = payload.path(gemini ? "input" : "state").stringValue("");
                String choice =
                        switch (prompt) {
                            case "invalid" -> "unknown";
                            case "tagged" -> "route_000";
                            default -> gemini ? "route_001" : "expert";
                        };
                var result = JSON.createObjectNode();
                result.putObject("answers")
                        .putObject("route")
                        .put("choice", choice)
                        .put("confidence", "low".equals(prompt) ? 0.2 : 0.98);
                if (gemini)
                    result.putObject("usage")
                            .put("total_input_tokens", 4)
                            .put("total_output_tokens", 2)
                            .put("total_tokens", 6);
                else result.putObject("usage").put("input_tokens", 4).put("output_tokens", 1);
                respond(exchange, result);
            }
        }

        private void embed(HttpExchange exchange) throws IOException {
            try (exchange) {
                var input = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (!"Bearer token-vectors".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                embeddingCalls.incrementAndGet();
                if (embeddingOffline.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                var items = input.path("input");
                if (!items.isArray() || items.size() != 2) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                var result = JSON.createObjectNode().put("object", "list").put("model", "vector-model");
                var data = result.putArray("data");
                for (int i = 0; i < items.size(); i++) {
                    var vector = data.addObject()
                            .put("object", "embedding")
                            .put("index", i)
                            .putArray("embedding");
                    if (items.get(i).textValue().startsWith("technical"))
                        vector.add(1).add(0);
                    else vector.add(0).add(1);
                }
                result.putObject("usage").put("prompt_tokens", 4).put("total_tokens", 4);
                respond(exchange, result);
            }
        }

        private static void respond(HttpExchange exchange, JsonNode result) throws IOException {
            byte[] data = JSON.writeValueAsBytes(result);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        }

        @Override
        public void close() {
            http.stop(0);
            workers.close();
        }
    }
}
