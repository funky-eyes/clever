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
import tools.jackson.databind.node.ObjectNode;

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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Loopback HTTP proof of issue 458: an enforcing input rule refuses an assistant tool-call history whose
 * arguments hide the forbidden word behind a JSON unicode escape, with HTTP 422 and zero provider calls.
 */
class LlmChatGuardrailToolHistoryHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-tool-history-signing-key-123"));
    private static final String BACKSLASH = String.valueOf((char) 92);

    @Test
    @Timeout(30)
    void escapesHiddenInToolArgumentsBlockWithNoUpstreamCall() throws Exception {
        var hits = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> complete(exchange, hits));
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
            var owner = identities.createUser("tool-history-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("tool-history-team", "", owner.id(), List.of())
                    .id();
            var registry = new JdbcLlmRegistry(
                    db, SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            var model = model(
                    registry, team, "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
            String caller = token(registry, owner.id(), model);
            var policy = LlmChatGuardrails.Policy.parse(
                    OpenAiChatJson.JSON.readTree(
                            """
                    {"mode":"enforce","rules":[{"direction":"input","action":"block","literal":"FORBIDDENWORD"}]}
                    """));
            updatePolicy(registry, model, 0, policy);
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
                    // Baseline control: a plain word in the arguments is blocked.
                    String plain = history(plainWordArguments());
                    assertThat(json(gateway.post(CHAT, caller, plain), 422)
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(hits).hasValue(0);

                    // The real gap: the word is hidden behind unicode escapes inside the arguments string.
                    String escaped = history(escapedWordArguments());
                    var reply = gateway.post(CHAT, caller, escaped);
                    assertThat(reply.statusCode()).as(reply.body()).isEqualTo(422);
                    assertThat(OpenAiChatJson.JSON
                                    .readTree(reply.body())
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(reply.body()).doesNotContain("FORBIDDENWORD", "tool_calls");
                    // No upstream chat call was made for either blocked request.
                    assertThat(hits).hasValue(0);

                    // A harmless request of the same shape still succeeds and reaches the provider once.
                    String safe = history("{" + quote("q") + ":" + quote("SAFEWORD") + "}");
                    assertThat(json(gateway.post(CHAT, caller, safe), 200)
                                    .at("/choices/0/message/content")
                                    .asText())
                            .isEqualTo("answer");
                    assertThat(hits).hasValue(1);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    /** Arguments text where the whole word is written as uppercase-hex unicode escapes. */
    private static String escapedWordArguments() {
        return "{" + quote("q") + ":" + quote(escape("FORBIDDENWORD")) + "}";
    }

    private static String plainWordArguments() {
        return "{" + quote("q") + ":" + quote("FORBIDDENWORD") + "}";
    }

    /** Builds the request body bytes through Jackson so the wire escaping of the arguments is exact. */
    private static String history(String arguments) {
        ObjectNode body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        var assistant = messages.addObject().put("role", "assistant").putNull("content");
        assistant
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", arguments);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        return new String(OpenAiChatJson.JSON.writeValueAsBytes(body), StandardCharsets.UTF_8);
    }

    private static String quote(String inner) {
        return "\"" + inner + "\"";
    }

    private static String escape(String text) {
        var out = new StringBuilder();
        text.codePoints()
                .forEach(codePoint -> out.append(BACKSLASH).append('u').append(String.format("%04X", codePoint)));
        return out.toString();
    }

    private static void complete(HttpExchange exchange, AtomicInteger hits) throws IOException {
        try (exchange) {
            hits.incrementAndGet();
            byte[] body =
                    """
                    {"id":"provider-id","object":"chat.completion","created":1,"model":"native",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                    """
                            .getBytes(StandardCharsets.UTF_8);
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

    private static tools.jackson.databind.JsonNode json(HttpResponse<String> reply, int status) {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(status);
        return OpenAiChatJson.JSON.readTree(reply.body());
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
