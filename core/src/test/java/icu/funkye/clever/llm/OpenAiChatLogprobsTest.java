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
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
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

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiChatLogprobsTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String TOKEN =
            """
            {"token":"你","logprob":-0.01,"bytes":[228,189,160],"top_logprobs":[
              {"token":"好","logprob":-3,"bytes":null}],"vendor":"private-token-field"}
            """;
    private static final String REQUEST =
            """
            {"model":"%s","messages":[{"role":"user","content":"question"}]%s}
            """;
    private static final String REQUEST_LOGPROBS = ",\"logprobs\":true,\"top_logprobs\":1";

    @Test
    void preservesChoiceProbabilitiesAcrossBufferedAndStreamedChatAndFencesUnsupportedRequests() throws Exception {
        var calls = new AtomicInteger();
        var received = new AtomicReference<JsonNode>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> complete(exchange, calls, received));
        upstream.createContext("/v1/messages", exchange -> complete(exchange, calls, received));
        upstream.start();
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(1, timeout);
                var adapter = new OpenAiChatAdapter(transport, timeout, 64 * 1024, 64 * 1024)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("chat-logprobs-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("chat-logprobs", "", owner.id(), List.of())
                    .id();
            var jwt = new LocalJwtService(Optional.of("test-only-chat-logprobs-signing-key-123"));
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            var compatible = model(registry, team, base, "openai");
            var nativeModel = model(registry, team, base, "anthropic");
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "chat-logprobs-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3_600,
                    null);
            registry.issue(token, Set.of(compatible.id(), nativeModel.id()));
            String bearer = jwt.issueApiToken(token);
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var router = new Router();
            new OpenAiApi(
                            new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                            adapter,
                            64 * 1024)
                    .register(router);

            try (var gateway = new NettyHttp1TestServer(router)) {
                for (String invalid : List.of(
                        ",\"logprobs\":\"true\"",
                        ",\"top_logprobs\":0",
                        ",\"logprobs\":false,\"top_logprobs\":1",
                        ",\"logprobs\":true,\"top_logprobs\":21",
                        ",\"logprobs\":true,\"top_logprobs\":-1",
                        ",\"logprobs\":true,\"top_logprobs\":1.5")) {
                    var error = json(gateway.post(CHAT, bearer, REQUEST.formatted("openai", invalid)), 400);
                    assertThat(error.at("/error/param").asText())
                            .isEqualTo(invalid.contains("top_logprobs") ? "top_logprobs" : "logprobs");
                }
                var unsupported =
                        json(gateway.post(CHAT, bearer, REQUEST.formatted("anthropic", REQUEST_LOGPROBS)), 400);
                assertThat(unsupported.at("/error/param").asText()).isEqualTo("logprobs");
                assertThat(calls).hasValue(0);

                var result = json(gateway.post(CHAT, bearer, REQUEST.formatted("openai", REQUEST_LOGPROBS)), 200);
                assertThat(received.get().path("logprobs").asBoolean()).isTrue();
                assertThat(received.get().path("top_logprobs").intValue()).isEqualTo(1);
                assertThat(result.path("model").asText()).isEqualTo("openai");
                var prob = result.at("/choices/0/logprobs/content/0");
                assertThat(prob.path("token").asText()).isEqualTo("你");
                assertThat(prob.path("logprob").doubleValue()).isEqualTo(-0.01);
                assertThat(prob.path("bytes").toString()).isEqualTo("[228,189,160]");
                assertThat(prob.at("/top_logprobs/0/token").asText()).isEqualTo("好");
                assertThat(prob.at("/top_logprobs/0/bytes").isNull()).isTrue();
                assertThat(prob.has("vendor")).isFalse();
                assertThat(result.at("/choices/0/logprobs/refusal").isNull()).isTrue();

                var stream =
                        gateway.post(CHAT, bearer, REQUEST.formatted("openai", REQUEST_LOGPROBS + ",\"stream\":true"));
                assertThat(stream.statusCode()).isEqualTo(200);
                assertThat(stream.body()).contains("data: [DONE]").doesNotContain("private-token-field");
                var chunk = stream.body()
                        .lines()
                        .filter(line -> line.contains("\"logprobs\":{"))
                        .findFirst()
                        .orElseThrow();
                assertThat(JSON.readTree(chunk.substring("data: ".length())).at("/choices/0/logprobs/content/0"))
                        .isEqualTo(prob);
                assertThat(stream.body()).contains("\"logprobs\":null");

                var unrequested = json(
                        gateway.post(
                                CHAT, bearer, REQUEST.formatted("openai", ",\"logprobs\":null,\"top_logprobs\":null")),
                        200);
                assertThat(received.get().has("logprobs")).isFalse();
                assertThat(received.get().has("top_logprobs")).isFalse();
                assertThat(unrequested.at("/choices/0/logprobs").isMissingNode())
                        .isTrue();
                var guard = new LlmChatGuardrails.Policy(
                        LlmChatGuardrails.Mode.ENFORCE,
                        List.of(new LlmChatGuardrails.Rule(
                                LlmChatGuardrails.Direction.OUTPUT, LlmChatGuardrails.Action.REDACT, "你")));
                registry.replaceChatPolicy(team, compatible.id(), new LlmRegistry.ChatPolicy(0, guard, 0));
                var denied = json(gateway.post(CHAT, bearer, REQUEST.formatted("openai", REQUEST_LOGPROBS)), 400);
                assertThat(denied.at("/error/param").asText()).isEqualTo("logprobs");
                assertThat(calls).hasValue(3);
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void preservesRefusalTokensAndRejectsMalformedProviderFields() {
        var source = JSON.createObjectNode();
        source.putObject("logprobs").putNull("content").putArray("refusal").add(JSON.readTree(TOKEN));
        var choice = JSON.createObjectNode();
        OpenAiChatLogprobs.copy(source, choice);
        assertThat(choice.at("/logprobs/content").isNull()).isTrue();
        assertThat(choice.at("/logprobs/refusal/0/token").asText()).isEqualTo("你");
        for (String invalid : List.of(
                TOKEN.replace("-0.01", "\"bad\""),
                TOKEN.replace("228", "256"),
                TOKEN.replace("\"top_logprobs\":[", "\"invalid\":["))) {
            source.withObjectProperty("logprobs").putArray("refusal").add(JSON.readTree(invalid));
            assertThatThrownBy(() -> OpenAiChatLogprobs.copy(source, JSON.createObjectNode()))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    private static LlmRegistry.Model model(JdbcLlmRegistry registry, String team, String base, String adapter)
            throws Exception {
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(provider, team, adapter, base, adapter, true, true, 0), "fixture");
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, adapter, provider, "private", true, 0);
        registry.createModel(model);
        return model;
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static void complete(HttpExchange exchange, AtomicInteger calls, AtomicReference<JsonNode> received)
            throws IOException {
        try (exchange) {
            calls.incrementAndGet();
            var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            received.set(request);
            String logprobs = "{\"content\":[" + JSON.writeValueAsString(JSON.readTree(TOKEN)) + "],\"refusal\":null}";
            if (request.path("stream").asBoolean(false)) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                var stream = sse("{\"role\":\"assistant\",\"content\":\"你\"}", "null", logprobs)
                        + sse("{}", "\"stop\"", "null") + "data: [DONE]\n\n";
                exchange.getResponseBody().write(bytes(stream));
                return;
            }
            byte[] response = bytes(
                    """
                    {"id":"completion","object":"chat.completion","model":"private","created":1,
                     "choices":[{"index":0,"message":{"role":"assistant","content":"你"},"finish_reason":"stop","logprobs":%s}]}
                    """
                            .formatted(logprobs));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private static String sse(String delta, String finish, String logprobs) {
        return "data: "
                + """
                  {"id":"stream","object":"chat.completion.chunk","model":"private","created":1,                   "choices":[{"index":0,"delta":%s,"finish_reason":%s,"logprobs":%s}]}
                  """
                        .formatted(delta, finish, logprobs)
                        .strip()
                + "\n\n";
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
