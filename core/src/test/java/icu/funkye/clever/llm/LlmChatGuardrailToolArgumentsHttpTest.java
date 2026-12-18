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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #456 end-to-end: a provider response whose tool-call arguments hide a forbidden word behind JSON string
 * escapes is refused at the real gateway, the caller never receives any tool-call content, and the provider is
 * called exactly once (no retry). Escape text is built from character codes so no literal backslash-u sequence
 * appears in this source file.
 */
class LlmChatGuardrailToolArgumentsHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-tool-argument-http-signing-key"));
    private static final String BS = String.valueOf((char) 92);
    private static final String WORD = "FORBIDDENWORD";

    private static String escaped(String word) {
        var sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++)
            sb.append(BS).append('u').append(String.format("%04X", (int) word.charAt(i)));
        return sb.toString();
    }

    private static String argumentsWith(String body) {
        return "{\"q\":\"" + body + "\"}";
    }

    @Test
    @Timeout(30)
    void bufferedProviderToolArgumentsHiddenBehindEscapesAreBlockedWithOneProviderCall() throws Exception {
        try (var fixture = new Fixture()) {
            var reply = fixture.gateway.post(CHAT, fixture.caller, fixture.request(false));
            assertThat(reply.statusCode()).as(reply.body()).isEqualTo(422);
            assertThat(OpenAiChatJson.JSON
                            .readTree(reply.body())
                            .at("/error/code")
                            .asText())
                    .isEqualTo("guardrail_blocked");
            assertThat(reply.body()).doesNotContain("tool_calls", "arguments", WORD);
            assertThat(fixture.providerCalls).hasValue(1);
        }
    }

    @Test
    @Timeout(30)
    void streamedProviderToolArgumentsHiddenBehindEscapesEndBlockedWithNoArgumentsAndOneProviderCall()
            throws Exception {
        try (var fixture = new Fixture()) {
            var reply = fixture.gateway.post(CHAT, fixture.caller, fixture.request(true));
            assertThat(reply.statusCode()).isEqualTo(200);
            assertThat(reply.body())
                    .contains("guardrail_blocked")
                    .doesNotContain("tool_calls", escaped(WORD), "[DONE]");
            assertThat(fixture.providerCalls).hasValue(1);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer upstream;
        private final AtomicInteger providerCalls = new AtomicInteger();
        private final HikariDataSource db;
        private final ApacheLlmTransport transport;
        private final NettyHttp1TestServer gateway;
        private final String caller;

        private Fixture() throws Exception {
            upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext(CHAT, this::complete);
            upstream.start();

            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setMaximumPoolSize(4);
            db = new HikariDataSource(config);
            transport = new ApacheLlmTransport(2, TIMEOUT);
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("tool-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("tool-team", "", owner.id(), List.of())
                    .id();
            var registry = new JdbcLlmRegistry(
                    db, SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "test", origin(), "openai", true, true, 0);
            registry.createProvider(provider, "test-provider-only-secret");
            var model =
                    new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", provider.id(), "native", true, 0);
            registry.createModel(model);
            var policy =
                    new LlmChatGuardrails.Policy(ENFORCE, List.of(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)));
            registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(0, policy, 60));
            caller = token(registry, owner.id(), team, Set.of(model.id()));

            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var usage = new JdbcLlmUsageStore(db);
            var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage);
            var router = new Router();
            new OpenAiApi(new LlmCallerAccess(auth, registry, target), adapter, 65536).register(router);
            gateway = new NettyHttp1TestServer(router);
        }

        private String request(boolean stream) {
            return "{\"model\":\"chat\","
                    + (stream ? "\"stream\":true," : "")
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"look it up\"}],"
                    + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"lookup\"}}]}";
        }

        private String origin() {
            return "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
        }

        private void complete(HttpExchange exchange) throws IOException {
            try (exchange) {
                providerCalls.incrementAndGet();
                var request =
                        OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (request.path("stream").asBoolean(false)) {
                    stream(exchange);
                    return;
                }
                var body = OpenAiChatJson.JSON
                        .createObjectNode()
                        .put("id", "provider-id")
                        .put("object", "chat.completion")
                        .put("created", 1)
                        .put("model", "native");
                var message = body.putArray("choices")
                        .addObject()
                        .put("index", 0)
                        .put("finish_reason", "tool_calls")
                        .putObject("message")
                        .put("role", "assistant")
                        .putNull("content");
                message.putArray("tool_calls")
                        .addObject()
                        .put("id", "call_1")
                        .put("type", "function")
                        .putObject("function")
                        .put("name", "lookup")
                        .put("arguments", argumentsWith(escaped(WORD)));
                body.putObject("usage")
                        .put("prompt_tokens", 5)
                        .put("completion_tokens", 3)
                        .put("total_tokens", 8);
                sendJson(exchange, 200, body);
            }
        }

        private void stream(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().set("content-type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String arguments = argumentsWith(escaped(WORD));
            int cut1 = arguments.length() / 2;
            for (String frame : List.of(
                    sseTool(arguments.substring(0, cut1), true, false),
                    sseTool(arguments.substring(cut1), false, true),
                    "data: [DONE]\n\n")) {
                exchange.getResponseBody().write(frame.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
            }
        }

        /** Build one OpenAI stream chunk carrying a tool-argument fragment (first frame adds the identity). */
        private static String sseTool(String arguments, boolean first, boolean terminal) {
            var root = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("id", "provider-stream")
                    .put("object", "chat.completion.chunk")
                    .put("created", 1)
                    .put("model", "native");
            var choice = root.putArray("choices").addObject().put("index", 0);
            if (terminal) choice.put("finish_reason", "tool_calls");
            else choice.putNull("finish_reason");
            var delta = choice.putObject("delta");
            if (first) {
                delta.put("role", "assistant");
                var call = delta.putArray("tool_calls")
                        .addObject()
                        .put("index", 0)
                        .put("id", "call_1")
                        .put("type", "function");
                call.putObject("function").put("name", "lookup").put("arguments", arguments);
            } else {
                delta.putArray("tool_calls")
                        .addObject()
                        .put("index", 0)
                        .putObject("function")
                        .put("arguments", arguments);
            }
            return "data: " + OpenAiChatJson.JSON.writeValueAsString(root) + "\n\n";
        }

        private static void sendJson(HttpExchange exchange, int status, ObjectNode body) throws IOException {
            byte[] bytes = OpenAiChatJson.JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        @Override
        public void close() {
            upstream.stop(0);
            gateway.close();
            transport.close();
            db.close();
        }
    }

    private static String token(JdbcLlmRegistry registry, String user, String team, Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var record = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                user,
                "caller-" + UUID.randomUUID(),
                Set.of("llm.invoke"),
                Set.of(team),
                false,
                now,
                now + 3600,
                null);
        registry.issue(record, models);
        return JWT.issueApiToken(record);
    }
}
