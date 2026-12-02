package icu.funkye.clever.llm;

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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class GeminiGenerateHttpContractTest {
    private static final int LIMIT = 65536;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String PROMPT = "{\"contents\":[{\"parts\":[{\"text\":\"hello\"}]}]}";
    private static final String COMPLETION =
            """
            {"id":"fixture-chat","object":"chat.completion","created":1,"model":"native-chat",
              "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"你好, 日本"}}],
              "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
            """;
    private static final String STREAM =
            """
            data: {"id":"fixture-stream","object":"chat.completion.chunk","created":1,"model":"native-chat","choices":[{"index":0,"delta":{"role":"assistant","content":"你好"},"finish_reason":null}]}

            data: {"id":"fixture-stream","object":"chat.completion.chunk","created":1,"model":"native-chat","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"id":"fixture-stream","object":"chat.completion.chunk","created":1,"model":"native-chat","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}

            data: [DONE]

            """;

    @Test
    @Timeout(25)
    void exposesOnlyExplicitGeminiAliasesWithAccountedJsonAndSse() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var outbound = new AtomicInteger();
        var providerAuth = new AtomicReference<String>();
        var googleHeader = new AtomicReference<String>();
        var providerBody = new AtomicReference<ObjectNode>();
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                outbound.incrementAndGet();
                providerAuth.set(exchange.getRequestHeaders().getFirst("authorization"));
                googleHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
                var body = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                providerBody.set(body);
                boolean stream = body.path("stream").asBoolean(false);
                exchange.getResponseHeaders().set("content-type", stream ? "text/event-stream" : "application/json");
                byte[] bytes = (stream ? STREAM : COMPLETION).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("gemini-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("gemini-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    id(),
                    team,
                    "fixture",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                    "openai",
                    true,
                    true,
                    0);
            registry.createProvider(provider, "provider-secret");
            var gemini = new LlmRegistry.Model(
                    id(),
                    team,
                    "gemini-alias",
                    provider.id(),
                    "native-chat",
                    true,
                    0,
                    LlmRegistry.Capability.GEMINI_GENERATE);
            var chat = new LlmRegistry.Model(
                    id(), team, "chat-alias", provider.id(), "native-chat", true, 0, LlmRegistry.Capability.CHAT);
            registry.createModel(gemini);
            registry.createModel(chat);
            long now = Instant.now().getEpochSecond();
            var jwt = new LocalJwtService(Optional.of("only-a-gemini-test-signing-key-12345"));
            var caller = new ApiTokenRecord(
                    id(), owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(caller, Set.of(gemini.id(), chat.id()));
            String token = jwt.issueApiToken(caller);
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var usage = new JdbcLlmUsageStore(db);
            try (var adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage)) {
                var router = new Router();
                new OpenAiApi(
                                new LlmCallerAccess(
                                        auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                                adapter,
                                LIMIT)
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String generate = "/v1beta/models/gemini-alias:generateContent";
                    var anonymous = gateway.post(generate, null, PROMPT);
                    assertThat(anonymous.statusCode()).isEqualTo(401);
                    assertThat(anonymous.body()).contains("UNAUTHENTICATED");
                    var denied = gateway.post("/v1/models/chat-alias:generateContent", token, PROMPT);
                    assertThat(denied.statusCode()).isEqualTo(403);
                    assertThat(denied.body()).contains("PERMISSION_DENIED");
                    assertThat(gateway.post(
                                            "/v1/chat/completions",
                                            token,
                                            """
                            {"model":"gemini-alias","messages":[{"role":"user","content":"hello"}]}
                            """)
                                    .statusCode())
                            .isEqualTo(403);
                    assertThat(outbound).hasValue(0);

                    var generated = gateway.post(generate, null, PROMPT, Map.of("x-goog-api-key", List.of(token)));
                    assertThat(generated.statusCode()).isEqualTo(200);
                    var result = JSON.readTree(generated.body());
                    assertThat(result.at("/candidates/0/content/parts/0/text").stringValue(null))
                            .isEqualTo("你好, 日本");
                    assertThat(result.at("/usageMetadata/totalTokenCount").intValue())
                            .isEqualTo(5);
                    assertThat(providerAuth.get()).isEqualTo("Bearer provider-secret");
                    assertThat(googleHeader.get()).isNull();
                    assertThat(providerBody.get().path("model").stringValue(null))
                            .isEqualTo("native-chat");
                    var receipt = generated
                            .headers()
                            .firstValue("x-clever-request-id")
                            .orElseThrow();
                    assertThat(usage.diagnostics(team, receipt)).singleElement().satisfies(attempt -> {
                        assertThat(attempt.alias()).isEqualTo("gemini-alias");
                        assertThat(attempt.totalTokens()).isEqualTo(5);
                    });

                    var stream = gateway.post("/v1/models/gemini-alias:streamGenerateContent?alt=sse", token, PROMPT);
                    assertThat(stream.statusCode()).isEqualTo(200);
                    assertThat(stream.headers().firstValue("content-type").orElseThrow())
                            .startsWith("text/event-stream");
                    assertThat(stream.body())
                            .contains("你好", "STOP", "\"totalTokenCount\":5")
                            .doesNotContain("[DONE]");
                    assertThat(providerBody
                                    .get()
                                    .at("/stream_options/include_usage")
                                    .booleanValue())
                            .isTrue();
                    assertThat(outbound).hasValue(2);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
