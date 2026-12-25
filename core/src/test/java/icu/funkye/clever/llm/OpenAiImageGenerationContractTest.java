package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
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

import java.math.BigDecimal;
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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class OpenAiImageGenerationContractTest {
    private static final String PATH = "/v1/images/generations";
    private static final String REQUEST =
            """
            {"model":"illustrator","prompt":"青い自転車","quality":"low","n":1,"stream":false}
            """;
    private static final String PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j1ZkAAAAASUVORK5CYII=";
    private static final String RESPONSE =
            """
            {"created":17,"data":[{"b64_json":"%s","provider_internal":"private-diagnostic"}],
            "output_format":"png","size":"1024x1024","provider_internal":"private-diagnostic"}
            """
                    .formatted(PNG);
    private static final String USAGE =
            """
            ,"usage":{"input_tokens":7,"output_tokens":12,"total_tokens":19,
            "input_tokens_details":{"text_tokens":7,"image_tokens":0},
            "output_tokens_details":{"text_tokens":0,"image_tokens":12}}
            """;
    private static final int BODY_LIMIT = 64 * 1024;
    private static final int RESPONSE_LIMIT = 16 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void enforcesScopeBoundsProviderShapeAndBudgetOverRealHttp() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        var observed = new ConcurrentLinkedQueue<Wire>();
        var counted = RESPONSE.stripTrailing().replaceFirst("}$", USAGE + "}");
        var primaryReply = new AtomicReference<>(new Reply(200, counted));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                observed.add(new Wire(
                        path,
                        exchange.getRequestHeaders().get("Authorization"),
                        OpenAiChatJson.object(exchange.getRequestBody().readAllBytes())));
                var reply = path.startsWith("/backup/") ? new Reply(200, counted) : primaryReply.get();
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.getResponseHeaders().set("X-Provider-Private", "private-diagnostic");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        try (var database = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(database, cipher);
            var identities = new JdbcIdentityStore(database);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("images", "", owner.id(), List.of()).id();
            String other = identities.createTeam("outside", "", null, List.of()).id();
            var jwt = new LocalJwtService(Optional.of("test-only-image-signing-key-longer-than-thirty-two"));
            var tokens = new JdbcApiTokenStore(database);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(database));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(database), identities);
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var usage = new JdbcLlmUsageStore(database);
            var router = new Router();
            new LlmManagementApi(auth, registry, policy, audit).register(router, usage);
            new TokenApi(auth, tokens, jwt, audit, registry).register(router);
            try (var adapter = new OpenAiChatAdapter(
                    transport, TIMEOUT, BODY_LIMIT, RESPONSE_LIMIT, PlatformRuntimeMetrics.disabled(), usage)) {
                new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, BODY_LIMIT).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
                    var primary = provider(registry, team, "primary", base + "/v1");
                    var backup = provider(registry, team, "backup", base + "/backup/v1");
                    var foreign = provider(registry, other, "foreign", base + "/foreign/v1");
                    long now = Instant.now().getEpochSecond();
                    String session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                            .token();
                    var model = OpenAiChatJson.JSON
                            .createObjectNode()
                            .put("name", "illustrator")
                            .put("provider_id", primary.id())
                            .put("provider_model", "primary-native")
                            .put("capability", "image_generation");
                    var created = json(gateway.post("/teams/" + team + "/llm/models", session, model.toString()), 201);
                    assertThat(created.path("capability").asText()).isEqualTo("image_generation");
                    String modelId = created.path("id").asText();
                    registry.replaceFallbacks(
                            team,
                            modelId,
                            new LlmRegistry.Fallbacks(
                                    0,
                                    List.of(new LlmRegistry.Target(backup.id(), "backup-native")),
                                    LlmRegistry.RoutingStrategy.LEAST_COST,
                                    1));
                    var chat = new LlmRegistry.Model(id(), team, "chat", primary.id(), "chat-native", true, 0);
                    registry.createModel(chat);
                    registry.createModel(new LlmRegistry.Model(
                            id(),
                            team,
                            "hidden",
                            primary.id(),
                            "private-hidden",
                            true,
                            0,
                            LlmRegistry.Capability.IMAGE_GENERATION));
                    registry.createModel(new LlmRegistry.Model(
                            id(),
                            other,
                            "foreign",
                            foreign.id(),
                            "private-foreign",
                            true,
                            0,
                            LlmRegistry.Capability.IMAGE_GENERATION));
                    var tokenBody = OpenAiChatJson.JSON
                            .createObjectNode()
                            .put("name", "caller")
                            .put("team_id", team);
                    tokenBody.putArray("permissions").add("llm.invoke");
                    tokenBody.putArray("allowed_model_ids").add(modelId).add(chat.id());
                    var issued = json(gateway.post("/tokens", session, tokenBody.toString()), 201);
                    String token = issued.path("access_token").asText();
                    String tokenId = issued.path("token").path("id").asText();

                    assertIngress(gateway, token);
                    assertThat(observed).isEmpty();
                    assertThat(usage.aggregate(team, tokenId, modelId).attempts())
                            .isZero();

                    var reply = json(gateway.post(PATH, token, REQUEST), 200);
                    assertThat(reply.path("data").get(0).path("b64_json").asText())
                            .isEqualTo(PNG);
                    assertThat(reply.path("usage")
                                    .path("input_tokens_details")
                                    .path("text_tokens")
                                    .intValue())
                            .isEqualTo(7);
                    assertThat(reply.path("usage").path("total_tokens").intValue())
                            .isEqualTo(19);
                    assertWire(observed.remove(), PATH, "primary", "primary-native");

                    primaryReply.set(new Reply(200, RESPONSE));
                    assertThat(json(gateway.post(PATH, token, REQUEST), 200).has("usage"))
                            .isFalse();
                    assertWire(observed.remove(), PATH, "primary", "primary-native");

                    for (String invalid : List.of(
                            RESPONSE.replace(PNG, PNG.substring(0, 20) + "!!!!"),
                            RESPONSE.replace(
                                    PNG,
                                    Base64.getEncoder()
                                            .encodeToString("other file type".getBytes(StandardCharsets.UTF_8))),
                            RESPONSE.replace("\"b64_json\"", "\"url\""),
                            counted.replace("\"total_tokens\":19", "\"total_tokens\":20"),
                            RESPONSE + "{}",
                            RESPONSE.replace(PNG, "A".repeat(RESPONSE_LIMIT)),
                            counted.replaceFirst("\\{", "{\"error\":{\"message\":\"private-diagnostic\"},"))) {
                        primaryReply.set(new Reply(200, invalid));
                        json(gateway.post(PATH, token, REQUEST), 502);
                        assertWire(observed.remove(), PATH, "primary", "primary-native");
                        assertThat(observed).isEmpty();
                    }

                    primaryReply.set(new Reply(429, "{\"error\":\"private-diagnostic\"}"));
                    json(gateway.post(PATH, token, REQUEST), 200);
                    assertWire(observed.remove(), PATH, "primary", "primary-native");
                    assertWire(observed.remove(), "/backup" + PATH, "backup", "backup-native");
                    var totals = usage.aggregate(team, tokenId, modelId);
                    assertThat(totals.requests()).isEqualTo(10);
                    assertThat(totals.attempts()).isEqualTo(11);
                    assertThat(totals.reported()).isEqualTo(2);
                    assertThat(totals.unavailable()).isEqualTo(1);
                    assertThat(totals.firstContentEvents()).isEqualTo(3);
                    assertThat(totals.total()).isEqualByComparingTo("38");

                    var spend = usage.spend();
                    var usd = LlmSpendStore.Currency.USD;
                    spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.ONE));
                    assertThat(json(gateway.post(PATH, token, REQUEST), 503)
                                    .path("error")
                                    .path("code")
                                    .asText())
                            .isEqualTo("budget_price_unavailable");
                    assertThat(observed).isEmpty();
                    spend.replacePricing(
                            primary.id(),
                            "primary-native",
                            0,
                            new LlmSpendStore.Price(usd, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.ONE));
                    primaryReply.set(new Reply(200, counted));
                    json(gateway.post(PATH, token, REQUEST), 200);
                    assertWire(observed.remove(), PATH, "primary", "primary-native");
                    var budget = spend.budget(team).totals();
                    assertThat(budget.uncertain()).isEqualByComparingTo("1");
                    assertThat(budget.estimated()).isEqualByComparingTo("0");
                    assertThat(usage.aggregate(team, tokenId, modelId).total()).isEqualByComparingTo("57");
                    assertThat(json(gateway.post(PATH, token, REQUEST), 429)
                                    .path("error")
                                    .path("code")
                                    .asText())
                            .isEqualTo("budget_exceeded");
                    assertThat(observed).isEmpty();
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static void assertIngress(NettyHttp1TestServer gateway, String token) throws Exception {
        json(gateway.post(PATH, null, REQUEST), 401);
        for (String alias : List.of("chat", "hidden", "foreign", "missing"))
            json(gateway.post(PATH, token, REQUEST.replace("illustrator", alias)), 403);
        json(
                gateway.post(
                        "/v1/chat/completions",
                        token,
                        """
                {"model":"illustrator","messages":[{"role":"user","content":"hello"}]}
                """),
                403);
        for (String invalid : List.of(
                REQUEST.replace("青い自転車", " "),
                REQUEST.replace("青い自転車", "x".repeat(32001)),
                REQUEST.replace("\"n\":1", "\"n\":1.0"),
                REQUEST.replace("\"n\":1", "\"n\":2"),
                REQUEST.replace("\"stream\":false", "\"stream\":true"),
                REQUEST.replace("\"stream\":false", "\"partial_images\":1"),
                REQUEST.replace("\"stream\":false", "\"output_format\":\"gif\""),
                REQUEST.replace("\"stream\":false", "\"output_format\":\"jpeg\",\"background\":\"transparent\""),
                REQUEST.replace("\"stream\":false", "\"output_compression\":15"),
                REQUEST.replace("\"stream\":false", "\"response_format\":\"url\""),
                REQUEST.replace("\"n\":1", "\"n\":1,\"n\":1"),
                REQUEST.stripTrailing() + "{}")) json(gateway.post(PATH, token, invalid), 400);
        json(gateway.post(PATH, token, REQUEST, Map.of("Content-Type", List.of("application/json"))), 415);
        json(gateway.post(PATH, token, REQUEST + " ".repeat(BODY_LIMIT)), 413);
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("Response %s", response.body()).isEqualTo(status);
        assertThat(response.headers().allValues("x-provider-private")).isEmpty();
        assertThat(response.body()).doesNotContain("private-diagnostic");
        return OpenAiChatJson.JSON.readTree(response.body());
    }

    private static void assertWire(Wire wire, String path, String credential, String model) {
        assertThat(wire.path()).isEqualTo(path);
        assertThat(wire.authorization()).containsExactly("Bearer " + credential);
        assertThat(wire.body())
                .isEqualTo(OpenAiChatJson.requestObject(REQUEST.getBytes(StandardCharsets.UTF_8))
                        .put("model", model));
    }

    private static LlmRegistry.Provider provider(JdbcLlmRegistry registry, String team, String name, String url)
            throws Exception {
        var provider = new LlmRegistry.Provider(id(), team, name, url, "openai", true, true, 0);
        registry.createProvider(provider, name);
        return provider;
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private record Wire(String path, List<String> authorization, JsonNode body) {}

    private record Reply(int status, String body) {}
}
