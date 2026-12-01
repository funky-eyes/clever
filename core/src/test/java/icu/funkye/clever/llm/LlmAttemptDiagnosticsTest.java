package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.OtlpHttpTraceExporter;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetrySettings;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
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

            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var jwt = new LocalJwtService(Optional.of("test-only-diagnostics-signing-key-longer-than-thirty-two"));
            var tokenStore = new JdbcApiTokenStore(db);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokenStore, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var usage = new JdbcLlmUsageStore(db);
            var router = new Router(metrics, tracer);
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
                try (var gateway = new NettyHttp1TestServer(router)) {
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
                    var upstreamId = UUID.randomUUID().toString();
                    var response = gateway.post(CHAT, token, REQUEST, Map.of(CORRELATION_HEADER, List.of(upstreamId)));
                    assertThat(response.statusCode()).isEqualTo(200);
                    assertThat(response.body()).contains("private-output", "\"model\":\"chat\"", "[DONE]");
                    String requestId = correlation(response);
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

                    assertTraces(collector, requestId, endpoint, token);
                }
            }
        } finally {
            server.stop(0);
        }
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

    private static void assertTraces(
            LinkedBlockingQueue<String> collector, String requestId, String endpoint, String token)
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
        var second = attempts.get(1);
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

    private static void observe(HttpExchange exchange, LinkedBlockingQueue<UpstreamCall> observed) throws IOException {
        var request = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
        var headers = exchange.getRequestHeaders();
        observed.add(new UpstreamCall(
                headers.getFirst("Authorization"),
                request.path("model").asText(),
                headers.getFirst(CORRELATION_HEADER)));
    }

    private record UpstreamCall(String authorization, String model, String correlation) {}
}
