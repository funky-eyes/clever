package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.MetricsApi;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;
import icu.funkye.clever.observability.OtlpHttpTraceExporter;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetrySettings;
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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LlmAttemptDiagnosticsTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String REQUEST =
            """
            {"model":"chat","messages":[{"role":"user","content":"private-prompt"}],"stream":true}
            """;
    private static final String CHUNK =
            """
            {"id":"private-upstream-reply","object":"chat.completion.chunk","created":1,"model":"wire-answer","choices":[{"index":0,"delta":%s,"finish_reason":%s}]}
            """
                    .strip();
    private static final String USAGE =
            """
            {"id":"private-upstream-reply","object":"chat.completion.chunk","created":1,"model":"wire-answer","choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3,"total_tokens":10}}
            """
                    .strip();
    private static final String CORRELATION_HEADER = "x-clever-request-id";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int LIMIT = 64 * 1024;

    @Test
    void streamingExplanationIncludesFinalInferenceAttemptAfterSemanticLookup() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            String scope = LlmRegistry.PLATFORM;
            String requestId = UUID.randomUUID().toString();
            String provider = UUID.randomUUID().toString();
            var embedding = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), scope, "embed", provider, "embedding-model", true, 0);
            var chat =
                    new LlmRegistry.Model(UUID.randomUUID().toString(), scope, "chat", provider, "chat-model", true, 0);
            String callerId = UUID.randomUUID().toString();
            String identityKey = "a".repeat(64);
            long start = System.currentTimeMillis();
            for (int ordinal = 1; ordinal <= 10; ordinal++) {
                var key = new LlmUsageStore.Key(requestId, ordinal);
                boolean semanticLookup = ordinal == 1;
                assertThat(usage.begin(key, callerId, semanticLookup ? embedding : chat, !semanticLookup, start))
                        .isTrue();
                var outcome = semanticLookup || ordinal == 10
                        ? PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS
                        : PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;
                assertThat(usage.finish(key, outcome, null, 1_000, null)).isTrue();
            }
            usage.saveExplanation(
                    requestId,
                    new LlmUsageStore.ExplanationOwner(scope, callerId, identityKey, false),
                    new LlmUsageStore.RouteExplanation("chat", "failover", 200, "stream_opened", List.of(), List.of()));

            var callerResponse = LlmManagementApi.explain(usage, scope, requestId, false, identityKey, null);
            var caller = OpenAiChatJson.JSON.readTree(callerResponse.body()).path("explanation");
            assertThat(caller.path("attempt_outcome").asText()).isEqualTo("success");
            assertThat(caller.has("attempts")).isFalse();
            var operatorResponse = LlmManagementApi.explain(usage, scope, requestId, true, null, null);
            var operator = OpenAiChatJson.JSON.readTree(operatorResponse.body()).path("explanation");
            assertThat(operator.path("attempts").size()).isEqualTo(10);
            var finalAttempt = operator.path("attempts").path(9);
            assertThat(finalAttempt.path("attempt").intValue()).isEqualTo(10);
            assertThat(finalAttempt.path("outcome").asText()).isEqualTo("success");
            assertThat(usage.diagnostics(scope, requestId)).hasSize(9);
            assertThat(usage.diagnostics(scope, requestId).getLast().ordinal()).isEqualTo(9);
        }
    }

    @Test
    void semanticLookupOnlyFailureHasNoSelectedInferenceTarget() throws Exception {
        var upstreamCalls = new LinkedBlockingQueue<UpstreamCall>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                var request = observe(exchange, upstreamCalls);
                if (request.path("input").isArray()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                if ("malformed-usage".equals(request.path("input").stringValue(null))) {
                    // A valid vector with usage that claims generated output for an input-only call.
                    byte[] malformed =
                            """
                            {"object":"list","model":"embed-wire","private_vendor":"private-usage-detail","data":[{"object":"embedding","index":0,"embedding":[1.0]}],"usage":{"prompt_tokens":6,"total_tokens":6,"output_tokens":1}}
                            """
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, malformed.length);
                    exchange.getResponseBody().write(malformed);
                    return;
                }
                if ("mixed-error".equals(request.path("input").stringValue(null))) {
                    // A valid vector and usage that also carry a top-level error object.
                    byte[] mixed =
                            """
                            {"error":{"message":"private-mixed-error-marker"},"object":"list","model":"embed-wire","data":[{"object":"embedding","index":0,"embedding":[1.0]}],"usage":{"prompt_tokens":6,"total_tokens":6}}
                            """
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, mixed.length);
                    exchange.getResponseBody().write(mixed);
                    return;
                }
                byte[] response =
                        """
                        {"object":"list","model":"embed-wire","data":[{"object":"embedding","index":0,"embedding":[1.0]}]}
                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        upstream.start();
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(4, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("team", "", owner.id(), List.of()).id();
            String endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            String chatProvider = provider(registry, team, "chat", endpoint);
            String embedProvider = provider(registry, team, "embed", endpoint);
            var chat = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "chat", chatProvider, "chat-wire", true, 0);
            var embed = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "embed",
                    embedProvider,
                    "embed-wire",
                    true,
                    0,
                    LlmRegistry.Capability.EMBEDDINGS);
            registry.createModel(chat);
            registry.createModel(embed);
            var semantic = new LlmSemanticRouting.Settings(
                    embed.id(),
                    0.5,
                    chatProvider,
                    LlmSemanticRouting.FailureMode.ERROR,
                    List.of(new LlmSemanticRouting.Example("example", chatProvider)));
            registry.replaceChatPolicy(chat, new LlmRegistry.ChatPolicy(0, null, 0, null, null, null, semantic, null));

            var targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var jwt = new LocalJwtService(Optional.of("test-only-diagnostics-signing-key-longer-than-thirty-two"));
            var tokenStore = new JdbcApiTokenStore(db);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokenStore, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var usage = new JdbcLlmUsageStore(db);
            var metrics = PlatformRuntimeMetrics.disabled();
            var router = new Router(metrics, TelemetryTracer.disabled());
            new LlmManagementApi(auth, registry, targetPolicy, audit).register(router, usage);
            new TokenApi(auth, tokenStore, jwt, audit, registry).register(router);
            long now = Instant.now().getEpochSecond();
            String session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            try (var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, metrics, usage)) {
                new OpenAiApi(
                                new LlmCallerAccess(auth, registry, targetPolicy),
                                adapter,
                                LIMIT,
                                null,
                                TelemetryTracer.disabled())
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    var tokenRequest = OpenAiChatJson.JSON
                            .createObjectNode()
                            .put("name", "caller")
                            .put("team_id", team);
                    tokenRequest.putArray("permissions").add("llm.invoke");
                    tokenRequest.putArray("allowed_model_ids").add(chat.id()).add(embed.id());
                    String token = json(gateway.post("/tokens", session, tokenRequest.toString()), 201)
                            .path("access_token")
                            .asText();
                    String explain = "/teams/" + team + "/llm/usage/explain?request_id=";
                    var direct = gateway.post("/v1/embeddings", token, "{\"model\":\"embed\",\"input\":\"text\"}");
                    assertThat(direct.statusCode()).as(direct.body()).isEqualTo(200);
                    var directRoute = diagnostics(gateway, explain + correlation(direct), session)
                            .path("explanation");
                    assertThat(directRoute.path("selected_provider_id").asText())
                            .isEqualTo(embedProvider);

                    var failure = gateway.post(CHAT, token, REQUEST);
                    assertThat(failure.statusCode()).as(failure.body()).isEqualTo(503);
                    var failedRoute = diagnostics(gateway, explain + correlation(failure), session)
                            .path("explanation");
                    assertThat(failedRoute.path("alias").asText()).isEqualTo("chat");
                    assertThat(failedRoute.path("reason").asText()).isEqualTo("semantic_routing_unavailable");
                    assertThat(failedRoute.path("attempts")).hasSize(1);
                    var probe = failedRoute.path("attempts").get(0);
                    assertThat(probe.path("provider_id").asText()).isEqualTo(embedProvider);
                    assertThat(probe.path("operation").asText()).isEqualTo("embeddings");
                    assertThat(probe.path("alias").asText()).isEqualTo("embed");
                    assertThat(failedRoute.path("selected_provider_id").isNull())
                            .isTrue();
                    assertThat(upstreamCalls)
                            .containsExactly(
                                    new UpstreamCall("Bearer embed-private-key", "embed-wire", null),
                                    new UpstreamCall("Bearer embed-private-key", "embed-wire", null));

                    try (var exports = new LlmCloudUsageCapture(transport, usage)) {
                        // Malformed usage from the provider must fail closed without exposing upstream data.
                        upstreamCalls.clear();
                        var malformed = gateway.post(
                                "/v1/embeddings", token, "{\"model\":\"embed\",\"input\":\"malformed-usage\"}");
                        assertThat(malformed.statusCode()).as(malformed.body()).isEqualTo(502);
                        assertThat(malformed.body())
                                .doesNotContain(
                                        "private-usage-detail", "private_vendor", "embed-wire", "embed-private-key");
                        assertThat(upstreamCalls).hasSize(1);
                        assertThat(usage.aggregate(team, null, embed.id()).reported())
                                .isZero();

                        // A top-level error mixed into a valid embedding reply must fail closed the same way.
                        var beforeMixed = usage.aggregate(team, null, embed.id());
                        upstreamCalls.clear();
                        var mixed = gateway.post(
                                "/v1/embeddings", token, "{\"model\":\"embed\",\"input\":\"mixed-error\"}");
                        assertThat(mixed.statusCode()).as(mixed.body()).isEqualTo(502);
                        assertThat(mixed.body())
                                .doesNotContain("private-mixed-error-marker", "embed-wire", "embed-private-key");
                        assertThat(upstreamCalls).hasSize(1);
                        var afterMixed = usage.aggregate(team, null, embed.id());
                        assertThat(afterMixed.attempts()).isEqualTo(beforeMixed.attempts() + 1);
                        assertThat(afterMixed.succeeded()).isEqualTo(beforeMixed.succeeded());
                        assertThat(afterMixed.reported()).isEqualTo(beforeMixed.reported());
                        var failures = exports.finish(2);
                        for (var event : failures) {
                            assertThat(event.path("outcome").asText()).isEqualTo("upstream_error");
                            assertThat(event.path("operation").asText()).isEqualTo("embeddings");
                            assertThat(event.has("total_tokens")).isFalse();
                            assertThat(event.has("prompt_tokens")).isFalse();
                            assertThat(event.has("completion_tokens")).isFalse();
                            assertThat(event.toString())
                                    .doesNotContain(
                                            "private-",
                                            "private_vendor",
                                            "malformed-usage",
                                            "mixed-error",
                                            team,
                                            token,
                                            correlation(malformed),
                                            correlation(mixed));
                        }
                    }
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void correlatesRealSseFallbackAndExportsOnlySafeAttemptDataEvenIfExporterHandoffFails() throws Exception {
        var collector = new LinkedBlockingQueue<String>();
        var upstreamCalls = new LinkedBlockingQueue<UpstreamCall>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/primary", exchange -> {
            try (exchange) {
                observe(exchange, upstreamCalls);
                exchange.sendResponseHeaders(429, -1);
            }
        });
        server.createContext("/backup", exchange -> sendStream(exchange, upstreamCalls));
        server.createContext("/v1/traces", exchange -> {
            try (exchange) {
                collector.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();

        var metrics = new PlatformRuntimeMetrics();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var exporterSettings = new TelemetrySettings(
                true,
                URI.create(endpoint + "/v1/traces"),
                "llm-contract",
                1.0,
                64,
                12,
                Duration.ofMillis(10),
                TIMEOUT,
                LIMIT,
                LIMIT,
                false,
                Map.of());
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(4, TIMEOUT);
                var exporter = new OtlpHttpTraceExporter(exporterSettings, metrics)) {
            AtomicInteger exporterExceptions = new AtomicInteger();
            var tracer = new TelemetryTracer(true, 1.0, span -> {
                exporter.export(span);
                if ("upstream_error".equals(span.attributes().get("clever.llm.outcome"))) {
                    exporterExceptions.incrementAndGet();
                    throw new IllegalStateException("test exporter handoff failure");
                }
            });
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var outsider = identities.createUser("other-owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("team", "", owner.id(), List.of()).id();
            String other =
                    identities.createTeam("other", "", outsider.id(), List.of()).id();
            identities.addTeamMembers(team, List.of(new MemberSeed(outsider.id(), "developer")));

            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var jwt = new LocalJwtService(Optional.of("test-only-diagnostics-signing-key-longer-than-thirty-two"));
            var tokenStore = new JdbcApiTokenStore(db);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokenStore, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var usage = new JdbcLlmUsageStore(db);
            var router = new Router(metrics, tracer);
            new MetricsApi(auth, metrics, new OAuthRuntimeMetrics()).register(router);
            new LlmManagementApi(auth, registry, policy, audit).register(router, usage);
            new TokenApi(auth, tokenStore, jwt, audit, registry).register(router);
            long now = Instant.now().getEpochSecond();
            String session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            String otherSession = sessions.issue(jwt, outsider.id(), null, outsider.version(), now, now + 3600)
                    .token();
            try (var adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, metrics, usage)) {
                new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, LIMIT, null, tracer)
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router);
                        var exports = new LlmCloudUsageCapture(transport, usage)) {
                    String primary = provider(registry, team, "primary", endpoint + "/primary/v1");
                    String backup = provider(registry, team, "backup", endpoint + "/backup/v1");
                    var model = new LlmRegistry.Model(
                            UUID.randomUUID().toString(), team, "chat", primary, "primary-model", true, 0);
                    registry.createModel(model);
                    registry.replaceFallbacks(
                            team,
                            model.id(),
                            new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup, "backup-model"))));
                    var tokenRequest = OpenAiChatJson.JSON
                            .createObjectNode()
                            .put("name", "caller")
                            .put("team_id", team);
                    tokenRequest.putArray("permissions").add("llm.invoke");
                    tokenRequest.putArray("allowed_model_ids").add(model.id());
                    var tokenReply = json(gateway.post("/tokens", session, tokenRequest.toString()), 201);
                    String token = tokenReply.path("access_token").asText();
                    String callerId = tokenReply.path("token").path("id").asText();
                    String otherCaller = json(gateway.post("/tokens", otherSession, tokenRequest.toString()), 201)
                            .path("access_token")
                            .asText();
                    var upstreamId = UUID.randomUUID().toString();
                    var response = gateway.post(CHAT, token, REQUEST, Map.of(CORRELATION_HEADER, List.of(upstreamId)));
                    assertThat(response.statusCode()).isEqualTo(200);
                    assertThat(response.body()).contains("private-output", "\"model\":\"chat\"", "[DONE]");
                    String requestId = correlation(response);
                    assertThat(response.headers().allValues("x-request-id")).containsExactly(requestId);
                    assertThat(requestId).isNotEqualTo(upstreamId);
                    assertThat(correlation(gateway.post(CHAT, token, "{}"))).isNotEqualTo(requestId);
                    assertThat(exporterExceptions.get()).isEqualTo(1);

                    var firstCall = upstreamCalls.remove();
                    var secondCall = upstreamCalls.remove();
                    assertThat(firstCall)
                            .isEqualTo(new UpstreamCall("Bearer primary-private-key", "primary-model", null));
                    assertThat(secondCall)
                            .isEqualTo(new UpstreamCall("Bearer backup-private-key", "backup-model", null));
                    assertThat(upstreamCalls).isEmpty();

                    String reportPath = "/teams/" + team + "/llm/usage/attempts";
                    String lookup = "?request_id=" + requestId;
                    var report = diagnostics(gateway, reportPath + lookup, session);
                    long deadline = System.nanoTime() + TIMEOUT.toNanos();
                    while (report.path("attempts")
                                    .path(1)
                                    .path("outcome")
                                    .asText()
                                    .equals("pending")
                            && System.nanoTime() < deadline) {
                        Thread.sleep(Duration.ofMillis(10));
                        report = diagnostics(gateway, reportPath + lookup, session);
                    }
                    assertThat(report.path("request_id").asText()).isEqualTo(requestId);
                    var attempts = report.path("attempts");
                    assertThat(attempts.size()).isEqualTo(2);
                    var first = attempts.get(0);
                    var second = attempts.get(1);
                    assertAttempt(first, 1, primary, "primary-model", false, "upstream_error");
                    assertThat(first.path("first_content_ns").isNull()).isTrue();
                    assertAttempt(second, 2, backup, "backup-model", true, "success");
                    assertThat(second.path("first_content_ns").longValue())
                            .isGreaterThanOrEqualTo(100_000_000)
                            .isLessThanOrEqualTo(second.path("duration_ns").longValue());
                    assertThat(second.path("tokens").path("input").intValue()).isEqualTo(7);
                    assertThat(second.path("tokens").path("output").intValue()).isEqualTo(3);
                    assertThat(second.path("usage_state").asText()).isEqualTo("provider_reported");
                    var exported = exports.finish(2);
                    assertThat(exported)
                            .extracting(event -> event.path("outcome").asText())
                            .containsExactlyInAnyOrder("upstream_error", "success");
                    var fallback = exported.stream()
                            .filter(event -> event.path("fallback").asBoolean())
                            .findFirst()
                            .orElseThrow();
                    assertThat(fallback.path("stream").booleanValue()).isTrue();
                    assertThat(fallback.path("first_content_ns").longValue())
                            .isEqualTo(second.path("first_content_ns").longValue());
                    assertThat(fallback.path("total_tokens").longValue()).isEqualTo(10);
                    assertThat(exported.toString()).doesNotContain(requestId, team, callerId);
                    assertNoSensitiveData(exported.toString(), endpoint, token);
                    assertNoSensitiveData(report.toString(), endpoint, token);
                    assertThat(diagnostics(gateway, reportPath + "?request_id=" + upstreamId, session)
                                    .path("attempts")
                                    .isEmpty())
                            .isTrue();
                    assertThat(diagnostics(gateway, reportPath.replace(team, other) + lookup, otherSession)
                                    .path("attempts")
                                    .isEmpty())
                            .isTrue();
                    assertNoStore(gateway.get(reportPath + lookup, otherSession), 403);
                    assertNoStore(gateway.get("/llm/usage/attempts" + lookup, session), 403);
                    assertNoStore(gateway.get(reportPath + lookup, null), 401);
                    assertNoStore(gateway.get(reportPath, session), 400);
                    assertNoStore(gateway.get(reportPath + lookup + "&request_id=" + requestId, session), 400);

                    assertTraces(collector, requestId, endpoint, token, response.body());

                    assertThat(gateway.post(CHAT, null, REQUEST).statusCode()).isEqualTo(401);
                    assertThat(upstreamCalls).isEmpty();
                    var admin = identities.createUser("scraper", null, null, "hash", true, List.of());
                    String adminSession = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                            .token();
                    var scrape = gateway.get("/metrics", adminSession);
                    assertThat(scrape.statusCode()).isEqualTo(200);
                    assertUsageScrape(scrape.body(), first, second, requestId, endpoint, token);

                    assertThat(report.toString()).doesNotContain("clever.llm.sse.");

                    String explainPath = "/teams/" + team + "/llm/usage/explain";
                    String callerPath = "/v1/request-explanations";
                    var explain =
                            diagnostics(gateway, explainPath + lookup, session).path("explanation");
                    assertThat(explain.path("strategy").asText()).isEqualTo("failover");
                    assertThat(explain.path("reason").asText()).isEqualTo("stream_opened");
                    assertThat(explain.path("selected_provider_id").asText()).isEqualTo(backup);
                    assertThat(explain.path("attempts").path(0).path("reason").asText())
                            .isEqualTo("upstream_rate_limited");
                    assertThat(explain.path("attempt_outcome").asText()).isEqualTo("success");
                    assertNoSensitiveData(explain.toString(), endpoint, token);
                    assertThat(explain.toString()).doesNotContain("clever.llm.sse.");
                    var summary =
                            diagnostics(gateway, callerPath + lookup, token).path("explanation");
                    assertThat(summary.path("attempt_outcome").asText()).isEqualTo("success");
                    assertThat(summary.has("attempts")).isFalse();
                    assertThat(summary.toString()).doesNotContain("clever.llm.sse.");
                    assertThat(summary.has("selected_provider_id")).isFalse();
                    assertThat(diagnostics(gateway, callerPath + lookup, otherCaller)
                                    .path("explanation")
                                    .isNull())
                            .isTrue();
                    assertThat(diagnostics(gateway, explainPath + lookup, otherSession)
                                    .path("explanation")
                                    .isNull())
                            .isTrue();
                    assertThat(diagnostics(gateway, explainPath.replace(team, other) + lookup, otherSession)
                                    .path("explanation")
                                    .isNull())
                            .isTrue();
                    assertNoStore(gateway.get(reportPath + lookup, otherSession), 403);
                    assertNoStore(gateway.get(callerPath + lookup, null), 401);
                    assertNoStore(gateway.get(callerPath + lookup + "&request_id=" + requestId, token), 400);

                    var memberResponse = gateway.post(CHAT, otherCaller, REQUEST);
                    assertThat(memberResponse.statusCode()).isEqualTo(200);
                    String memberLookup = "?request_id=" + correlation(memberResponse);
                    var ownSession = diagnostics(gateway, explainPath + memberLookup, otherSession)
                            .path("explanation");
                    assertThat(ownSession.path("alias").asText()).isEqualTo("chat");
                    assertThat(ownSession.has("attempts")).isFalse();
                    assertThat(ownSession.has("selected_provider_id")).isFalse();
                    upstreamCalls.clear();

                    var countResponse = gateway.post(
                            "/v1/messages/count_tokens/",
                            token,
                            "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"private-prompt\"}]}");
                    assertThat(countResponse.statusCode()).isEqualTo(403);
                    String countId = correlation(countResponse);
                    assertThat(countResponse.headers().allValues("request-id")).containsExactly(countId);
                    assertThat(countResponse.headers().allValues("x-request-id"))
                            .isEmpty();
                    var protocolLookup = "?request_id=" + countId;
                    var incompatible = diagnostics(gateway, explainPath + protocolLookup, session)
                            .path("explanation");
                    assertNoDispatch(incompatible, "protocol_incompatible");
                    assertThat(incompatible.path("skips").size()).isEqualTo(2);
                    assertThat(incompatible.path("reason").asText()).isEqualTo("model_access_denied");
                    var incompatibilitySummary = diagnostics(gateway, callerPath + protocolLookup, token)
                            .path("explanation");
                    assertThat(incompatibilitySummary.path("skips").size()).isEqualTo(1);
                    assertThat(incompatibilitySummary.path("skips").path(0).has("provider_id"))
                            .isFalse();
                    assertThat(upstreamCalls).isEmpty();

                    var quotas = new JdbcLlmQuotaStore(db);
                    quotas.replace(
                            team,
                            LlmQuotaStore.Scope.TARGET,
                            primary,
                            0,
                            new LlmQuotaStore.Limits(1L, null, null, null));
                    assertThat(gateway.post(CHAT, token, REQUEST).statusCode()).isEqualTo(200);
                    upstreamCalls.clear();
                    var limitedResponse = gateway.post(CHAT, token, REQUEST);
                    assertThat(limitedResponse.statusCode()).isEqualTo(200);
                    String limitedLookup = "?request_id=" + correlation(limitedResponse);
                    var limited = diagnostics(gateway, explainPath + limitedLookup, session)
                            .path("explanation");
                    assertThat(limited.path("skips").size()).isEqualTo(1);
                    assertThat(limited.path("skips").path(0).path("reason").asText())
                            .isEqualTo("target_quota_exceeded");
                    assertThat(limited.path("skips").path(0).path("provider_id").asText())
                            .isEqualTo(primary);
                    assertThat(limited.path("attempts").size()).isEqualTo(1);
                    assertThat(limited.path("attempts")
                                    .path(0)
                                    .path("provider_id")
                                    .asText())
                            .isEqualTo(backup);
                    assertThat(upstreamCalls).hasSize(1);
                    upstreamCalls.clear();

                    var health = new LlmHealthPolicy(1, 60_000);
                    registry.replaceFallbacks(
                            team,
                            model.id(),
                            new LlmRegistry.Fallbacks(
                                    1,
                                    List.of(new LlmRegistry.Target(backup, "backup-model")),
                                    LlmRegistry.RoutingStrategy.FAILOVER,
                                    1,
                                    LlmRetryPolicy.DEFAULT,
                                    health));
                    var primaryTarget = registry.candidates(callerId, team, "chat")
                            .getFirst()
                            .health()
                            .target();
                    var healthStore = registry.healthStore();
                    var permit = healthStore.acquire(primaryTarget, 3000);
                    healthStore.observe(permit, LlmHealthStore.Outcome.FAILURE);
                    var cooldownResponse = gateway.post(CHAT, token, REQUEST);
                    assertThat(cooldownResponse.statusCode()).isEqualTo(200);
                    var cooldown = diagnostics(
                                    gateway, explainPath + "?request_id=" + correlation(cooldownResponse), session)
                            .path("explanation");
                    assertThat(cooldown.path("skips").path(0).path("reason").asText())
                            .isEqualTo("target_cooldown");
                    assertThat(cooldown.path("skips")
                                    .path(0)
                                    .path("provider_id")
                                    .asText())
                            .isEqualTo(primary);
                    assertThat(cooldown.path("attempts").size()).isEqualTo(1);
                    assertThat(upstreamCalls).hasSize(1);
                    upstreamCalls.clear();
                    var backupTarget = registry.candidates(callerId, team, "chat")
                            .getLast()
                            .health()
                            .target();
                    healthStore.observe(healthStore.acquire(backupTarget, 3000), LlmHealthStore.Outcome.FAILURE);
                    var unavailableResponse = gateway.post(CHAT, token, REQUEST);
                    assertThat(unavailableResponse.statusCode()).isEqualTo(503);
                    var unavailable = diagnostics(
                                    gateway, explainPath + "?request_id=" + correlation(unavailableResponse), session)
                            .path("explanation");
                    assertThat(unavailable.path("strategy").asText()).isEqualTo("failover");
                    assertThat(unavailable.path("skips").size()).isEqualTo(2);
                    assertNoDispatch(unavailable, "target_cooldown");
                    assertThat(upstreamCalls).isEmpty();

                    try (var connection = db.getConnection();
                            var update = connection.prepareStatement(
                                    "UPDATE clever_llm_route_explanation SET recorded_ms=0 WHERE request_id=?")) {
                        update.setString(1, requestId);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    assertThat(diagnostics(gateway, callerPath + lookup, token)
                                    .path("explanation")
                                    .isNull())
                            .isTrue();
                    var historical =
                            diagnostics(gateway, explainPath + lookup, session).path("explanation");
                    assertThat(historical.path("reason").asText()).isEqualTo("historical_attempts_only");
                    assertThat(historical.path("status").isNull()).isTrue();
                    assertThat(historical.path("attempts").size()).isEqualTo(2);
                    assertThat(usage.purgeExpiredExplanations()).isEqualTo(1);
                    assertThat(usage.diagnostics(team, requestId)).hasSize(2);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private static void assertNoDispatch(JsonNode explanation, String reason) {
        assertThat(explanation.path("attempts").isEmpty()).isTrue();
        assertThat(explanation.path("selected_provider_id").isNull()).isTrue();
        for (var skip : explanation.path("skips"))
            assertThat(skip.path("reason").asText()).isEqualTo(reason);
    }

    private static void assertAttempt(
            JsonNode attempt, int ordinal, String provider, String model, boolean fallback, String outcome) {
        assertThat(attempt.path("attempt").intValue()).isEqualTo(ordinal);
        assertThat(attempt.path("alias").asText()).isEqualTo("chat");
        assertThat(attempt.path("operation").asText()).isEqualTo("chat");
        assertThat(attempt.path("provider_id").asText()).isEqualTo(provider);
        assertThat(attempt.path("provider_model").asText()).isEqualTo(model);
        assertThat(attempt.path("streaming").asBoolean()).isTrue();
        assertThat(attempt.path("fallback").isBoolean()).isTrue();
        assertThat(attempt.path("fallback").asBoolean()).isEqualTo(fallback);
        assertThat(attempt.path("outcome").asText()).isEqualTo(outcome);
    }

    private static void assertUsageScrape(
            String body, JsonNode first, JsonNode second, String requestId, String endpoint, String token) {
        var series = body.lines().filter(line -> line.startsWith("clever_llm_")).toList();
        assertNoSensitiveData(String.join("\n", series), endpoint, token);
        assertThat(series)
                .noneMatch(line -> line.contains("_seconds_bucket")
                        || line.contains(requestId)
                        || line.contains("primary-model")
                        || line.contains("backup-model"));
        assertThat(series)
                .contains(
                        "clever_llm_requests_total 1",
                        "clever_llm_attempts_total 2",
                        "clever_llm_terminal_attempts_total{outcome=\"upstream_error\"} 1",
                        "clever_llm_terminal_attempts_total{outcome=\"success\"} 1",
                        "clever_llm_attempt_duration_seconds_count 2",
                        "clever_llm_first_content_seconds_count 1",
                        "clever_llm_streams_total{outcome=\"success\"} 1",
                        "clever_llm_stream_reported_tokens_total 10",
                        "clever_llm_input_tokens_total 7",
                        "clever_llm_output_tokens_total 3",
                        "clever_llm_total_tokens_total 10");
        double duration = first.path("duration_ns").longValue() / 1e9
                + second.path("duration_ns").longValue() / 1e9;
        double firstContent = second.path("first_content_ns").longValue() / 1e9;
        assertThat(series)
                .contains(
                        "clever_llm_attempt_duration_seconds_sum " + duration,
                        "clever_llm_first_content_seconds_sum " + firstContent);
    }

    private static void assertTraces(
            LinkedBlockingQueue<String> collector, String requestId, String endpoint, String token, String body)
            throws InterruptedException {
        var attempts = new ArrayList<JsonNode>();
        String parent = null;
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (attempts.size() < 2 || parent == null) {
            String payload = collector.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            assertThat(payload).as("OTLP span batch").isNotNull();
            assertNoSensitiveData(payload, endpoint, token);
            var trace = OpenAiChatJson.object(payload.getBytes(StandardCharsets.UTF_8));
            for (var resources : trace.path("resourceSpans"))
                for (var scope : resources.path("scopeSpans"))
                    for (var span : scope.path("spans")) {
                        if (requestId.equals(attribute(span, "clever.llm.request.id")
                                .path("stringValue")
                                .asText())) attempts.add(span);
                        if (("HTTP POST " + CHAT).equals(span.path("name").asText())
                                && "200"
                                        .equals(attribute(span, "http.response.status_code")
                                                .path("intValue")
                                                .asText()))
                            parent = span.path("spanId").asText();
                    }
        }
        assertThat(attempts).hasSize(2);
        assertSpan(attempts.get(0), parent, "1", "primary-model", false, "upstream_error");
        assertThat(attempts.getFirst().toString()).doesNotContain("clever.llm.sse.");
        var second = attempts.get(1);
        String prefix = "clever.llm.sse.";
        assertThat(attribute(second, prefix + "upstream.events")
                        .path("intValue")
                        .asText())
                .isEqualTo("5");
        assertThat(attribute(second, prefix + "upstream.no_output_events")
                        .path("intValue")
                        .asText())
                .isEqualTo("1");
        assertThat(attribute(second, prefix + "downstream.writes")
                        .path("intValue")
                        .asText())
                .isEqualTo("4");
        assertThat(attribute(second, prefix + "downstream.bytes")
                        .path("intValue")
                        .asText())
                .isEqualTo(Integer.toString(body.getBytes(StandardCharsets.UTF_8).length));
        assertThat(attribute(second, prefix + "downstream.unconfirmed_writes")
                        .path("intValue")
                        .asText())
                .isEqualTo("0");
        assertSpan(second, parent, "2", "backup-model", true, "success");
        assertThat(attribute(second, "gen_ai.usage.input_tokens")
                        .path("intValue")
                        .asText())
                .isEqualTo("7");
        assertThat(attribute(second, "gen_ai.usage.output_tokens")
                        .path("intValue")
                        .asText())
                .isEqualTo("3");
        assertThat(Long.parseLong(attribute(second, "clever.llm.first_content_ns")
                        .path("intValue")
                        .asText()))
                .isGreaterThanOrEqualTo(100_000_000);
    }

    private static void assertSpan(
            JsonNode span, String parent, String ordinal, String model, boolean fallback, String outcome) {
        assertThat(span.path("kind").intValue()).isEqualTo(TelemetryTracer.SPAN_KIND_CLIENT);
        assertThat(span.path("parentSpanId").asText()).isEqualTo(parent);
        assertThat(attribute(span, "gen_ai.operation.name").path("stringValue").asText())
                .isEqualTo("chat");
        assertThat(attribute(span, "gen_ai.provider.name").path("stringValue").asText())
                .isEqualTo("openai");
        assertThat(attribute(span, "gen_ai.request.stream").path("boolValue").asBoolean())
                .isTrue();
        assertThat(attribute(span, "clever.llm.attempt").path("intValue").asText())
                .isEqualTo(ordinal);
        assertThat(attribute(span, "clever.llm.model.alias").path("stringValue").asText())
                .isEqualTo("chat");
        assertThat(attribute(span, "gen_ai.request.model").path("stringValue").asText())
                .isEqualTo(model);
        assertThat(attribute(span, "clever.llm.fallback").path("boolValue").asBoolean())
                .isEqualTo(fallback);
        assertThat(attribute(span, "clever.llm.outcome").path("stringValue").asText())
                .isEqualTo(outcome);
    }

    private static JsonNode attribute(JsonNode span, String key) {
        for (var attribute : span.path("attributes"))
            if (key.equals(attribute.path("key").asText())) return attribute.path("value");
        return tools.jackson.databind.node.MissingNode.getInstance();
    }

    private static void assertNoSensitiveData(String body, String endpoint, String token) {
        assertThat(body)
                .doesNotContain(
                        endpoint,
                        token,
                        "private-prompt",
                        "private-output",
                        "private-key",
                        "private-upstream-reply",
                        "authorization",
                        "gen_ai.input.messages",
                        "gen_ai.output.messages");
    }

    private static void assertNoStore(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("cache-control")).contains("no-store");
    }

    private static JsonNode diagnostics(NettyHttp1TestServer gateway, String path, String session) throws Exception {
        var response = gateway.get(path, session);
        assertNoStore(response, 200);
        return json(response, 200);
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return OpenAiChatJson.object(response.body().getBytes(StandardCharsets.UTF_8));
    }

    private static String correlation(HttpResponse<String> response) {
        assertThat(response.headers().allValues(CORRELATION_HEADER)).hasSize(1);
        String id = response.headers().firstValue(CORRELATION_HEADER).orElseThrow();
        assertThat(UUID.fromString(id).toString()).isEqualTo(id);
        return id;
    }

    private static String provider(JdbcLlmRegistry registry, String team, String name, String url) throws Exception {
        var provider = new LlmRegistry.Provider(UUID.randomUUID().toString(), team, name, url, "openai", true, true, 0);
        registry.createProvider(provider, name + "-private-key");
        return provider.id();
    }

    private static void sendStream(HttpExchange exchange, LinkedBlockingQueue<UpstreamCall> observed)
            throws IOException {
        try (exchange) {
            observe(exchange, observed);
            exchange.getResponseHeaders().set("content-type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var stream = exchange.getResponseBody();
            stream.write((":heartbeat\n\ndata: " + CHUNK.formatted("{\"role\":\"assistant\"}", "null") + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            stream.flush();
            try {
                Thread.sleep(Duration.ofMillis(120));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            var chunks = List.of(
                    CHUNK.formatted("{\"content\":\"private-output\"}", "null"),
                    CHUNK.formatted("{}", "\"stop\""),
                    USAGE,
                    "[DONE]");
            for (String chunk : chunks) stream.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static JsonNode observe(HttpExchange exchange, LinkedBlockingQueue<UpstreamCall> observed)
            throws IOException {
        var request = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
        var headers = exchange.getRequestHeaders();
        observed.add(new UpstreamCall(
                headers.getFirst("Authorization"),
                request.path("model").asText(),
                headers.getFirst(CORRELATION_HEADER)));
        return request;
    }

    private record UpstreamCall(String authorization, String model, String correlation) {}
}
