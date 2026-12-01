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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> complete(exchange, hits, received));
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
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            try (var adapter = new OpenAiChatAdapter(
                    transport, TIMEOUT, 65536, 65536, PlatformRuntimeMetrics.disabled(), new JdbcLlmUsageStore(db))) {
                var router = new Router();
                new OpenAiApi(new LlmCallerAccess(auth, registry, target), adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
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

                    var stream = gateway.post(
                            CHAT,
                            first,
                            "{\"stream\":true," + prompt("needs-mask").substring(1));
                    assertThat(stream.statusCode()).isEqualTo(200);
                    assertThat(stream.body()).contains("[REDACTED]", "[DONE]").doesNotContain("output-", "marker");
                    assertThat(stream.headers().firstValue("x-clever-cache")).isEmpty();
                    assertThat(hits).hasValue(12);
                }
            }
        } finally {
            upstream.stop(0);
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
        long now = Instant.now().getEpochSecond();
        var token = new ApiTokenRecord(
                id(),
                user,
                "caller-" + id(),
                Set.of("llm.invoke"),
                Set.of(model.teamId()),
                false,
                now,
                now + 3600,
                null);
        registry.issue(token, Set.of(model.id()));
        return JWT.issueApiToken(token);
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

    private static String message(HttpResponse<String> reply) {
        return json(reply, 200)
                .path("choices")
                .get(0)
                .path("message")
                .path("content")
                .textValue();
    }

    private static void complete(HttpExchange exchange, AtomicInteger hits, AtomicReference<JsonNode> received)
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
