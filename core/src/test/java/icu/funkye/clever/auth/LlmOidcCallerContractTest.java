package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.llm.LlmCallerAccess;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.OpenAiApi;
import icu.funkye.clever.llm.OpenAiChatAdapter;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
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
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmOidcCallerContractTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int LIMIT = 64 * 1024;
    private static final String AUDIENCE = "clever-inference";
    private static final String SUBJECT = "ReportBuilder";
    private static final String CHAT = "/v1/chat/completions";
    private static final String PROMPT =
            """
            {"model":"chat","messages":[{"role":"user","content":"hello"}]}
            """;
    private static final byte[] COMPLETION =
            """
            {"id":"upstream-id","object":"chat.completion","created":1,"model":"internal-chat",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
            """
                    .getBytes(StandardCharsets.UTF_8);

    @Test
    @Timeout(30)
    void bindsSignedDiscoveredIdentityToLiveCallerGrantsQuotasAndUsage() throws Exception {
        var keys = KeyPairGenerator.getInstance("RSA");
        keys.initialize(2048);
        var oldKey = keys.generateKeyPair();
        var newKey = keys.generateKeyPair();
        var jwks = new AtomicReference<>(jwks(oldKey, "old-key"));
        var discovered = new AtomicInteger();
        var refreshed = new AtomicInteger();
        var upstream = new AtomicInteger();
        var backupRequests = new AtomicInteger();
        var beforeRetry = new AtomicReference<GrantMutation>();
        var receivedAuthorization = new AtomicReference<List<String>>();
        var service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String issuer = "http://127.0.0.1:" + service.getAddress().getPort();
        byte[] metadata = JSON.writeValueAsBytes(
                JSON.createObjectNode().put("issuer", issuer).put("jwks_uri", issuer + "/jwks"));
        service.createContext("/.well-known/openid-configuration", exchange -> {
            discovered.incrementAndGet();
            send(exchange, metadata);
        });
        service.createContext("/jwks", exchange -> {
            refreshed.incrementAndGet();
            send(exchange, jwks.get());
        });
        service.createContext(CHAT, exchange -> {
            upstream.incrementAndGet();
            receivedAuthorization.set(exchange.getRequestHeaders().get("Authorization"));
            exchange.getRequestBody().readAllBytes();
            var mutation = beforeRetry.getAndSet(null);
            if (mutation == null) {
                send(exchange, COMPLETION);
            } else {
                try (exchange) {
                    mutation.apply();
                    exchange.sendResponseHeaders(429, -1);
                } catch (SQLException failure) {
                    throw new IOException("Could not mutate caller grants during the attempt", failure);
                }
            }
        });
        service.createContext("/backup" + CHAT, exchange -> {
            backupRequests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            send(exchange, COMPLETION);
        });
        service.start();
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        pool.setUsername("sa");
        pool.setMaximumPoolSize(4);
        try (var db = new HikariDataSource(pool);
                var http = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var registry = new JdbcLlmRegistry(
                    db, SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("reports-owner", null, null, "hash", false, List.of());
            var team =
                    identities.createTeam("reports", "", owner.id(), List.of()).id();
            var outside = identities.createTeam("outside", "", null, List.of()).id();
            var provider = new LlmRegistry.Provider(id(), team, "chat", issuer + "/v1", "openai", true, true, 0);
            registry.createProvider(provider, "configured-provider-test-secret");
            var backup = new LlmRegistry.Provider(id(), team, "backup", issuer + "/backup/v1", "openai", true, true, 0);
            registry.createProvider(backup, "configured-backup-test-secret");
            var model = new LlmRegistry.Model(id(), team, "chat", provider.id(), "internal-chat", true, 0);
            registry.createModel(model);
            registry.replaceFallbacks(
                    team,
                    model.id(),
                    new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup.id(), "backup-chat"))));
            var hidden = new LlmRegistry.Model(id(), team, "hidden", provider.id(), "hidden-chat", true, 0);
            registry.createModel(hidden);

            var config = CleverConfig.fromSystem();
            var jwt = new LocalJwtService(Optional.of("test-only-oidc-llm-local-signing-key"));
            var tokens = new JdbcApiTokenStore(db);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(config, jwt, tokens, identities, sessions);
            long now = Instant.now().getEpochSecond();
            var caller = new ApiTokenRecord(
                    id(),
                    owner.id(),
                    "reports-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            registry.issue(caller, Set.of(model.id()));
            String apiKey = jwt.issueApiToken(caller);
            var malformedSubject =
                    new OidcAuthenticator.OidcIdentity(issuer, String.valueOf((char) 0xd800), null, null, false, null);
            assertThat(auth.oidcBoundLlmCaller(
                                    caller.jti(),
                                    team,
                                    new OidcAuthenticator.VerifiedIdentity(malformedSubject, now + 3600))
                            .cacheIdentity())
                    .isNull();
            String profiles = bindingProfiles(issuer, caller.jti(), team, outside);
            var oidc = LlmOidcCallers.parse(
                    profiles,
                    config,
                    (approved, audience) ->
                            new OidcAuthenticator(approved, audience, null, TIMEOUT, ApacheHttpTestClients.bounded()));
            var router = new Router();
            new TokenApi(auth, tokens, jwt, new AuditTrailService(new JdbcAuditTrailStore(db), identities), registry)
                    .register(router);
            var limits = new JdbcLlmQuotaStore(db);
            limits.replace(
                    team, LlmQuotaStore.Scope.CALLER, caller.jti(), 0, new LlmQuotaStore.Limits(2L, null, null, null));
            var usage = new JdbcLlmUsageStore(db);
            try (var adapter =
                    new OpenAiChatAdapter(http, TIMEOUT, LIMIT, LIMIT, new PlatformRuntimeMetrics(), usage)) {
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                new OpenAiApi(new LlmCallerAccess(auth, registry, targets, oidc), adapter, LIMIT).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String bearer = token(oldKey, "old-key", issuer, AUDIENCE, SUBJECT, now + 3600);
                    var models = gateway.get("/v1/models", bearer);
                    assertThat(models.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(models.body())
                                    .path("data")
                                    .get(0)
                                    .path("id")
                                    .asText())
                            .isEqualTo("chat");
                    assertThat(JSON.readTree(models.body()).path("data").size()).isEqualTo(1);
                    assertThat(discovered).hasValue(1);
                    assertThat(refreshed).hasValue(1);
                    assertThat(gateway.get("/tokens/" + caller.jti(), bearer).statusCode())
                            .isEqualTo(401);
                    assertThat(gateway.post(CHAT, bearer, PROMPT.replace("\"chat\"", "\"hidden\""))
                                    .statusCode())
                            .isEqualTo(403);
                    for (String denied : List.of(
                            token(oldKey, "old-key", issuer + "/other", AUDIENCE, SUBJECT, now + 3600),
                            token(oldKey, "old-key", issuer, "browser-sign-in", SUBJECT, now + 3600),
                            token(newKey, "old-key", issuer, AUDIENCE, SUBJECT, now + 3600),
                            token(oldKey, "old-key", issuer, AUDIENCE, "reportbuilder", now + 3600),
                            token(oldKey, "old-key", issuer, AUDIENCE, "disabled", now + 3600),
                            token(oldKey, "old-key", issuer, AUDIENCE, "different-team", now + 3600),
                            token(oldKey, "old-key", issuer, AUDIENCE, SUBJECT, now - 1))) {
                        assertThat(gateway.post(CHAT, denied, PROMPT).statusCode())
                                .isEqualTo(401);
                    }
                    assertThat(upstream).hasValue(0);
                    assertThat(refreshed).hasValue(1);

                    assertThat(gateway.post(CHAT, bearer, PROMPT).statusCode()).isEqualTo(200);
                    assertThat(receivedAuthorization.get()).containsExactly("Bearer configured-provider-test-secret");
                    // The second request spends the same quota even when the original Clever API key is used.
                    assertThat(gateway.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                    assertThat(gateway.post(CHAT, bearer, PROMPT).statusCode()).isEqualTo(429);
                    assertThat(upstream).hasValue(2);
                    var aggregate = usage.aggregate(team, caller.jti(), model.id());
                    assertThat(aggregate.attempts()).isEqualTo(2);
                    assertThat(aggregate.total()).isEqualByComparingTo("16");

                    jwks.set(jwks(newKey, "new-key"));
                    Thread.sleep(1_100);
                    String rotated = token(newKey, "new-key", issuer, AUDIENCE, SUBJECT, now + 3600);
                    assertThat(gateway.get("/v1/models", rotated).statusCode()).isEqualTo(200);
                    assertThat(refreshed).hasValue(2);
                    assertThat(gateway.get("/v1/models", bearer).statusCode()).isEqualTo(401);

                    limits.replace(
                            team,
                            LlmQuotaStore.Scope.CALLER,
                            caller.jti(),
                            1,
                            new LlmQuotaStore.Limits(null, null, null, null));
                    registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(0, null, 60));
                    String alternate = token(newKey, "new-key", issuer, AUDIENCE, "SecondSubject", now + 3600);
                    var ownerRequest = gateway.post(CHAT, rotated, PROMPT);
                    assertThat(ownerRequest.statusCode()).isEqualTo(200);
                    String explanationPath = "/v1/request-explanations?request_id="
                            + ownerRequest
                                    .headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow();
                    String refreshedSubject = token(newKey, "new-key", issuer, AUDIENCE, SUBJECT, now + 3590);
                    var explanation = gateway.get(explanationPath, refreshedSubject);
                    assertThat(explanation.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(explanation.body())
                                    .path("explanation")
                                    .path("alias")
                                    .asText())
                            .isEqualTo("chat");
                    for (String differentIdentity : List.of(alternate, apiKey)) {
                        var hiddenExplanation = gateway.get(explanationPath, differentIdentity);
                        assertThat(hiddenExplanation.statusCode()).isEqualTo(200);
                        assertThat(JSON.readTree(hiddenExplanation.body())
                                        .path("explanation")
                                        .isNull())
                                .isTrue();
                    }
                    assertThat(gateway.post(CHAT, refreshedSubject, PROMPT)
                                    .headers()
                                    .firstValue("x-clever-cache"))
                            .contains("hit");
                    assertThat(gateway.post(CHAT, alternate, PROMPT).headers().firstValue("x-clever-cache"))
                            .isEmpty();
                    assertThat(gateway.post(CHAT, apiKey, PROMPT).headers().firstValue("x-clever-cache"))
                            .isEmpty();
                    assertThat(upstream).hasValue(5);
                    registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(1, null, 0));
                    beforeRetry.set(() -> registry.update(caller, 0, Set.of(), null));
                    // The backup was selected before the first attempt and must recheck the removed grant.
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(403);
                    assertThat(upstream).hasValue(6);
                    assertThat(backupRequests).hasValue(0);
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(403);
                    registry.update(caller, 1, Set.of(model.id()), true);
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(401);
                    registry.update(caller, 2, null, false);
                    assertThat(tokens.revoke(caller.jti(), owner.id(), false, now + 1))
                            .isTrue();
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(401);
                    assertThat(upstream).hasValue(6);
                    assertThat(backupRequests).hasValue(0);
                }
                var disabledRouter = new Router();
                new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, LIMIT).register(disabledRouter);
                try (var gateway = new NettyHttp1TestServer(disabledRouter)) {
                    String bearer = token(newKey, "new-key", issuer, AUDIENCE, SUBJECT, now + 3600);
                    assertThat(gateway.get("/v1/models", bearer).statusCode()).isEqualTo(401);
                    assertThat(refreshed).hasValue(2);
                }
            }
        } finally {
            service.stop(0);
        }
    }

    @Test
    void rejectsAmbiguousConfigurationBeforeOpeningDiscovery() {
        var config = CleverConfig.fromSystem();
        try (var runtime = new ApacheHttpRuntime()) {
            String valid = bindingProfiles("https://id.example.test", "caller", "team", "outside");
            assertThat(LlmOidcCallers.parse(valid, config, runtime)).isNotNull();
            for (var invalid : List.of(
                    valid + "[]",
                    valid.replace("\"caller_id\"", "\"subject\":\"duplicate\",\"caller_id\""),
                    valid.replace("different-team", SUBJECT),
                    valid.replace("https://id.example.test", "https://id.example.test?query=1"),
                    valid.replace("https://id.example.test", "file:///etc/passwd"),
                    valid.replace("\"enabled\":false", "\"enabled\":\"false\""),
                    valid.replace("\"enabled\":false", "\"unknown\":false"),
                    valid.replace("\"team_id\":\"team\"", "\"team_id\":\"@platform\""))) {
                assertThatThrownBy(() -> LlmOidcCallers.parse(invalid, config, runtime))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("CLEVER_LLM_OIDC_ISSUERS");
            }
        }
    }

    private static String bindingProfiles(String issuer, String caller, String team, String outside) {
        var profiles = JSON.createArrayNode();
        var bindings = profiles.addObject()
                .put("issuer", issuer)
                .put("audience", AUDIENCE)
                .putArray("bindings");
        bindings.add(binding(SUBJECT, caller, team));
        bindings.add(binding("SecondSubject", caller, team));
        bindings.add(binding("disabled", caller, team).put("enabled", false));
        bindings.add(binding("different-team", caller, outside));
        return profiles.toString();
    }

    private static ObjectNode binding(String subject, String caller, String team) {
        return JSON.createObjectNode()
                .put("subject", subject)
                .put("caller_id", caller)
                .put("team_id", team);
    }

    private static String token(KeyPair key, String kid, String issuer, String audience, String subject, long expires)
            throws Exception {
        var claims = JSON.createObjectNode()
                .put("iss", issuer)
                .put("aud", audience)
                .put("sub", subject)
                .put("exp", expires)
                .put("email", "ignored@example.test")
                .put("email_verified", true);
        var header = JSON.createObjectNode().put("alg", "RS256").put("kid", kid).put("typ", "JWT");
        String signingInput = B64.encodeToString(JSON.writeValueAsBytes(header)) + "."
                + B64.encodeToString(JSON.writeValueAsBytes(claims));
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key.getPrivate());
        signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + B64.encodeToString(signature.sign());
    }

    private static byte[] jwks(KeyPair key, String kid) throws Exception {
        var rsa = (RSAPublicKey) key.getPublic();
        var document = JSON.createObjectNode();
        document.putArray("keys")
                .addObject()
                .put("kid", kid)
                .put("kty", "RSA")
                .put("alg", "RS256")
                .put("n", B64.encodeToString(unsigned(rsa.getModulus().toByteArray())))
                .put("e", B64.encodeToString(unsigned(rsa.getPublicExponent().toByteArray())));
        return JSON.writeValueAsBytes(document);
    }

    private static byte[] unsigned(byte[] number) {
        return number[0] == 0 ? Arrays.copyOfRange(number, 1, number.length) : number;
    }

    private static void send(HttpExchange exchange, byte[] bytes) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @FunctionalInterface
    private interface GrantMutation {
        void apply() throws SQLException;
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
