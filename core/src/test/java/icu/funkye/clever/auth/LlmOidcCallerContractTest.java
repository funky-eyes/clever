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
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.llm.OpenAiApi;
import icu.funkye.clever.llm.OpenAiChatAdapter;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigInteger;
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
        String partnerIssuer = issuer + "/partner";
        byte[] partnerMetadata = JSON.writeValueAsBytes(
                JSON.createObjectNode().put("issuer", partnerIssuer).put("jwks_uri", issuer + "/jwks"));
        service.createContext("/partner/.well-known/openid-configuration", exchange -> send(exchange, partnerMetadata));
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
            var otherCaller = new ApiTokenRecord(
                    id(), owner.id(), "other-caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(otherCaller, Set.of(hidden.id()));
            var expiredCaller = new ApiTokenRecord(
                    id(),
                    owner.id(),
                    "expired-caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now - 3600,
                    now - 1,
                    null);
            registry.issue(expiredCaller, Set.of(model.id()));
            String apiKey = jwt.issueApiToken(caller);
            var oidcIdentity = new OidcAuthenticator.OidcIdentity(issuer, "subject", null, null, false, null);
            var verifiedIdentity = new OidcAuthenticator.VerifiedIdentity(oidcIdentity, now + 3600);
            var snapshot = new JdbcAuthenticationSnapshotLoader(db).load();
            var snapshotCaller = auth.oidcBoundLlmCaller(caller.jti(), team, verifiedIdentity, () -> snapshot);
            assertThat(snapshotCaller.current()).isEqualTo(caller);
            assertThat(snapshotCaller.localTokenOwner()).isNull();
            assertThat(snapshotCaller.cacheIdentity()).matches("oidc:[0-9a-f]{64}");
            assertThat(auth.oidcBoundLlmCaller(
                                    caller.jti(),
                                    team,
                                    new OidcAuthenticator.VerifiedIdentity(oidcIdentity, now + 3590))
                            .cacheIdentity())
                    .isEqualTo(snapshotCaller.cacheIdentity());
            for (var otherIdentity : List.of(
                    new OidcAuthenticator.OidcIdentity(issuer, "other-subject", null, null, false, null),
                    new OidcAuthenticator.OidcIdentity(issuer + "/other", "subject", null, null, false, null))) {
                assertThat(auth.oidcBoundLlmCaller(
                                        caller.jti(),
                                        team,
                                        new OidcAuthenticator.VerifiedIdentity(otherIdentity, now + 3600))
                                .cacheIdentity())
                        .isNotEqualTo(snapshotCaller.cacheIdentity());
            }
            assertThat(auth.oidcBoundLlmCaller(otherCaller.jti(), team, verifiedIdentity)
                            .cacheIdentity())
                    .isNotEqualTo(snapshotCaller.cacheIdentity());
            var malformedSubject =
                    new OidcAuthenticator.OidcIdentity(issuer, String.valueOf((char) 0xd800), null, null, false, null);
            assertThat(auth.oidcBoundLlmCaller(
                                    caller.jti(),
                                    team,
                                    new OidcAuthenticator.VerifiedIdentity(malformedSubject, now + 3600))
                            .cacheIdentity())
                    .isNull();
            var profiles = (ArrayNode) JSON.readTree(bindingProfiles(issuer, caller.jti(), team, outside));
            var mappings = ((ObjectNode) profiles.get(0)).putArray("claim_mappings");
            mapping(mappings.addObject(), "default", 50, otherCaller.jti(), team, "department", "exact", "reports");
            var tied = mapping(mappings.addObject(), "z-tied", 10, otherCaller.jti(), team);
            condition(tied.putArray("match").addObject(), "realm_access.roles", "contains", "analysts");
            var preferred = mapping(mappings.addObject(), "a-analysts", 10, caller.jti(), team)
                    .putArray("match");
            condition(preferred.addObject(), "department", "exact", "reports", "analysis");
            condition(preferred.addObject(), "realm_access.roles", "contains", "analysts");
            mapping(mappings.addObject(), "disabled-rule", 0, otherCaller.jti(), team, "department", "exact", "reports")
                    .put("enabled", false);
            mapping(mappings.addObject(), "wrong-team", 0, caller.jti(), outside, "blocked", "exact", "yes");
            mapping(mappings.addObject(), "missing-target", 0, id(), team, "target", "exact", "missing");
            mapping(mappings.addObject(), "expired-target", 0, expiredCaller.jti(), team, "target", "exact", "expired");
            String partnerAudience = "partner-inference";
            var partnerMappings = profiles.addObject()
                    .put("issuer", partnerIssuer)
                    .put("audience", partnerAudience)
                    .putArray("claim_mappings");
            mapping(
                    partnerMappings.addObject(),
                    "a-analysts",
                    0,
                    otherCaller.jti(),
                    team,
                    "department",
                    "exact",
                    "reports");
            // Keep the key set fresh throughout the contract. Only a new kid (after the refresh
            // floor) or a different issuer should trigger another fetch, regardless of test speed.
            var verifierConfig = withSignIn(issuer, "browser-sign-in");
            var oidc = LlmOidcCallers.parse(
                            profiles.toString(),
                            config,
                            (approved, audience) ->
                                    OidcAuthenticator.forInference(verifierConfig, null, approved, audience))
                    .withUsageAttributionKey(LlmUsageIdentityTest.KEY);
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
                    var signedClaims = JSON.createObjectNode()
                            .put("department", "reports")
                            .put("iat", now - 60)
                            .put("nbf", now - 60);
                    signedClaims
                            .putObject("realm_access")
                            .putArray("roles")
                            .add(9)
                            .add("analysts");
                    String mapped =
                            token(oldKey, "old-key", issuer, AUDIENCE, "MappedAnalyst", now + 3600, signedClaims);
                    var mappedModels = gateway.get("/v1/models", mapped);
                    assertThat(mappedModels.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(mappedModels.body())
                                    .path("data")
                                    .get(0)
                                    .path("id")
                                    .asText())
                            .isEqualTo("chat");
                    // Only the preferred rule accepts this department, and it still requires the exact role.
                    var alternateDepartment = signedClaims.deepCopy().put("department", "analysis");
                    String analyst = token(
                            oldKey, "old-key", issuer, AUDIENCE, "MappedAnalyst", now + 3600, alternateDepartment);
                    var analystModels = gateway.get("/v1/models", analyst);
                    assertThat(analystModels.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(analystModels.body())
                                    .at("/data/0/id")
                                    .asText())
                            .isEqualTo("chat");
                    var wrongRole = alternateDepartment.deepCopy();
                    wrongRole.putObject("realm_access").putArray("roles").add(9).add("Analysts");
                    // Literal dotted claims take precedence over traversal. A string never matches contains.
                    var fallbackClaims = signedClaims.deepCopy().put("realm_access.roles", "analysts");
                    String fallback =
                            token(oldKey, "old-key", issuer, AUDIENCE, "MappedAnalyst", now + 3600, fallbackClaims);
                    assertThat(gateway.post(CHAT, fallback, PROMPT).statusCode())
                            .isEqualTo(403);
                    String directlyBound =
                            token(oldKey, "old-key", issuer, AUDIENCE, SUBJECT, now + 3600, fallbackClaims);
                    assertThat(gateway.post(CHAT, directlyBound, PROMPT.replace("\"chat\"", "\"hidden\""))
                                    .statusCode())
                            .isEqualTo(403);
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
                            token(newKey, "old-key", issuer, AUDIENCE, "MappedAnalyst", now + 3600, signedClaims),
                            token(oldKey, "old-key", issuer, AUDIENCE, "reportbuilder", now + 3600),
                            token(oldKey, "old-key", issuer, AUDIENCE, "disabled", now + 3600),
                            token(oldKey, "old-key", issuer, AUDIENCE, "disabled", now + 3600, signedClaims),
                            token(oldKey, "old-key", issuer, AUDIENCE, "different-team", now + 3600, signedClaims),
                            token(oldKey, "old-key", issuer, AUDIENCE, "different-team", now + 3600),
                            token(
                                    oldKey,
                                    "old-key",
                                    issuer,
                                    AUDIENCE,
                                    "MappedAnalyst",
                                    now + 3600,
                                    signedClaims.deepCopy().put("blocked", "yes")),
                            token(oldKey, "old-key", issuer, AUDIENCE, SUBJECT, now - 1))) {
                        assertThat(gateway.post(CHAT, denied, PROMPT).statusCode())
                                .isEqualTo(401);
                    }
                    // These values would become valid timestamps if converted to long before range checks.
                    var wrap = BigInteger.ONE.shiftLeft(64);
                    for (var invalidTimes : List.of(
                            signedClaims.deepCopy().put("nbf", now + 3600),
                            signedClaims.deepCopy().put("iat", now + 3600),
                            signedClaims.deepCopy().put("nbf", wrap.add(BigInteger.valueOf(now - 60))),
                            signedClaims.deepCopy().put("iat", wrap.add(BigInteger.valueOf(now - 60))),
                            signedClaims.deepCopy().put("exp", wrap.add(BigInteger.valueOf(now + 3600))))) {
                        String denied =
                                token(oldKey, "old-key", issuer, AUDIENCE, "MappedAnalyst", now + 3600, invalidTimes);
                        assertThat(gateway.post(CHAT, denied, PROMPT).statusCode())
                                .as("matching claims with invalid token times %s", invalidTimes)
                                .isEqualTo(401);
                    }
                    for (var deniedClaims : List.<ObjectNode>of(
                            signedClaims.deepCopy().put("target", "missing"),
                            signedClaims.deepCopy().put("target", "expired"),
                            wrongRole,
                            JSON.createObjectNode().put("department", "unmatched"),
                            JSON.createObjectNode().put("department", 42),
                            JSON.createObjectNode().put("department", "REPORTS"),
                            JSON.createObjectNode()
                                    .set("department", JSON.createArrayNode().add("reports")))) {
                        String denied =
                                token(oldKey, "old-key", issuer, AUDIENCE, "MappedAnalyst", now + 3600, deniedClaims);
                        assertThat(gateway.post(CHAT, denied, PROMPT).statusCode())
                                .as(
                                        "claims %s must neither fall through an unusable selected target nor match the wrong type",
                                        deniedClaims)
                                .isEqualTo(401);
                    }
                    assertThat(upstream).hasValue(0);
                    assertThat(refreshed).hasValue(1);

                    var mappedRequest = gateway.post(CHAT, mapped, PROMPT);
                    assertThat(mappedRequest.statusCode()).isEqualTo(200);
                    String mappedRequestId = mappedRequest
                            .headers()
                            .firstValue("x-clever-request-id")
                            .orElseThrow();
                    String mappedIdentity = explanationIdentity(db, mappedRequestId, team, caller.jti());
                    assertThat(mappedIdentity).matches("[0-9a-f]{64}");
                    var mappedAttempts = usage.diagnostics(team, mappedRequestId);
                    assertThat(mappedAttempts).hasSize(1);
                    var attribution = identityUsage(usage, team, mappedRequestId, 1);
                    var expected = LlmUsageIdentity.parse(LlmUsageIdentityTest.KEY)
                            .oidc(
                                    team,
                                    new OidcAuthenticator.OidcIdentity(
                                            issuer, "MappedAnalyst", null, null, false, null),
                                    "a-analysts");
                    assertThat(attribution.userKey())
                            .isEqualTo(expected.userKey())
                            .isNotEqualTo(mappedIdentity);
                    assertThat(attribution.issuerKey()).isEqualTo(expected.issuerKey());
                    assertThat(attribution.mappingKey()).isEqualTo(expected.mappingKey());
                    assertThat(JSON.writeValueAsString(mappedAttempts))
                            .doesNotContain(
                                    mapped,
                                    "MappedAnalyst",
                                    issuer,
                                    "a-analysts",
                                    "ignored@example.test",
                                    attribution.userKey(),
                                    attribution.issuerKey(),
                                    attribution.mappingKey());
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
                    String rotated = token(newKey, "new-key", issuer, AUDIENCE, SUBJECT, now + 3600, signedClaims);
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
                    String ownerRequestId = ownerRequest
                            .headers()
                            .firstValue("x-clever-request-id")
                            .orElseThrow();
                    String ownerIdentity = explanationIdentity(db, ownerRequestId, team, caller.jti());
                    assertThat(ownerIdentity).matches("[0-9a-f]{64}").isNotEqualTo(mappedIdentity);
                    // A direct binding still wins when the signed claims match the same caller's rule.
                    var direct = identityUsage(usage, team, ownerRequestId, 1);
                    assertThat(direct.userKey()).isNotNull().isNotEqualTo(attribution.userKey());
                    assertThat(direct.issuerKey()).isEqualTo(attribution.issuerKey());
                    assertThat(direct.mappingKey()).isNull();
                    String explanationPath = "/v1/request-explanations?request_id="
                            + ownerRequest
                                    .headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow();
                    String refreshedSubject = token(newKey, "new-key", issuer, AUDIENCE, SUBJECT, now + 3590);
                    var explanation = gateway.get(explanationPath, refreshedSubject);
                    assertThat(explanation.statusCode()).isEqualTo(200);
                    assertThat(explanation.body()).doesNotContain(direct.userKey(), direct.issuerKey());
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
                    assertThat(usage.explanation(outside, ownerRequestId, ownerIdentity, null))
                            .isNull();
                    assertThat(usage.explanation(team, ownerRequestId, mappedIdentity, null))
                            .isNull();
                    assertThat(usage.explanation(team, ownerRequestId, ownerIdentity, null))
                            .isNotNull();
                    assertThat(JSON.writeValueAsString(usage.explanation(team, ownerRequestId, ownerIdentity, null)))
                            .doesNotContain(rotated, SUBJECT, issuer, "ignored@example.test");
                    registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(1, null, 0));
                    beforeRetry.set(() -> registry.update(caller, 0, Set.of(), null));
                    // The backup was selected before the first attempt and must recheck the removed grant.
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(403);
                    assertThat(upstream).hasValue(6);
                    assertThat(backupRequests).hasValue(0);
                    // Both trusted issuers share the JWKS. Each must still enforce its own audience.
                    for (String crossed : List.of(
                            token(
                                    newKey,
                                    "new-key",
                                    partnerIssuer,
                                    AUDIENCE,
                                    "MappedAnalyst",
                                    now + 3600,
                                    signedClaims),
                            token(
                                    newKey,
                                    "new-key",
                                    issuer,
                                    partnerAudience,
                                    "MappedAnalyst",
                                    now + 3600,
                                    signedClaims))) {
                        assertThat(gateway.get("/v1/models", crossed).statusCode())
                                .isEqualTo(401);
                    }
                    String partnerBearer = token(
                            newKey,
                            "new-key",
                            partnerIssuer,
                            partnerAudience,
                            "MappedAnalyst",
                            now + 3600,
                            signedClaims);
                    var partnerModels = gateway.get("/v1/models", partnerBearer);
                    assertThat(partnerModels.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(partnerModels.body()).path("data").size())
                            .isEqualTo(1);
                    assertThat(JSON.readTree(partnerModels.body())
                                    .path("data")
                                    .get(0)
                                    .path("id")
                                    .asText())
                            .isEqualTo("hidden");
                    assertThat(gateway.post(CHAT, partnerBearer, PROMPT).statusCode())
                            .isEqualTo(403);
                    assertThat(upstream).hasValue(6);
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(403);
                    registry.update(caller, 1, Set.of(model.id()), true);
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(401);
                    assertThatThrownBy(snapshotCaller::current).isInstanceOf(AuthenticationException.class);
                    String rotatedMapped =
                            token(newKey, "new-key", issuer, AUDIENCE, "MappedAnalyst", now + 3600, signedClaims);
                    assertThat(gateway.post(CHAT, rotatedMapped, PROMPT).statusCode())
                            .isEqualTo(401);
                    registry.update(caller, 2, null, false);
                    assertThat(tokens.revoke(caller.jti(), owner.id(), false, now + 1))
                            .isTrue();
                    assertThat(gateway.post(CHAT, rotated, PROMPT).statusCode()).isEqualTo(401);
                    assertThat(gateway.post(CHAT, rotatedMapped, PROMPT).statusCode())
                            .isEqualTo(401);
                    assertThatThrownBy(snapshotCaller::current).isInstanceOf(AuthenticationException.class);
                    assertThat(upstream).hasValue(6);
                    assertThat(backupRequests).hasValue(0);

                    // A new token and rule can select another caller without changing the subject's pseudonym.
                    String hiddenPrompt = PROMPT.replace("\"chat\"", "\"hidden\"");
                    String remapped =
                            token(newKey, "new-key", issuer, AUDIENCE, "MappedAnalyst", now + 3590, fallbackClaims);
                    var byDefault = gateway.post(CHAT, remapped, hiddenPrompt);
                    assertThat(byDefault.statusCode()).as(byDefault.body()).isEqualTo(200);
                    var sameUser = identityUsage(
                            usage,
                            team,
                            byDefault
                                    .headers()
                                    .firstValue("x-clever-request-id")
                                    .orElseThrow(),
                            1);
                    assertThat(sameUser.userKey()).isEqualTo(attribution.userKey());
                    assertThat(sameUser.issuerKey()).isEqualTo(attribution.issuerKey());
                    assertThat(sameUser.mappingKey()).isNotNull().isNotEqualTo(attribution.mappingKey());

                    // One request, including a 429 and the successful fallback, belongs to the partner identity.
                    registry.replaceFallbacks(
                            team,
                            hidden.id(),
                            new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup.id(), "backup-chat"))));
                    beforeRetry.set(() -> {});
                    var retried = gateway.post(CHAT, partnerBearer, hiddenPrompt);
                    assertThat(retried.statusCode()).as(retried.body()).isEqualTo(200);
                    assertThat(backupRequests).hasValue(1);
                    var partner = identityUsage(
                            usage,
                            team,
                            retried.headers().firstValue("x-clever-request-id").orElseThrow(),
                            2);
                    assertThat(partner.userKey()).isNotNull().isNotEqualTo(attribution.userKey());
                    assertThat(partner.issuerKey()).isNotNull().isNotEqualTo(attribution.issuerKey());
                    assertThat(partner.mappingKey()).isNotNull().isNotEqualTo(attribution.mappingKey());
                    assertThat(partner.reported()).isOne();
                    assertThat(partner.total()).isEqualByComparingTo("8");
                }
                var disabledRouter = new Router();
                new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, LIMIT).register(disabledRouter);
                try (var gateway = new NettyHttp1TestServer(disabledRouter)) {
                    String bearer = token(newKey, "new-key", issuer, AUDIENCE, SUBJECT, now + 3600);
                    assertThat(gateway.get("/v1/models", bearer).statusCode()).isEqualTo(401);
                    assertThat(refreshed).hasValue(3);
                    var ordinary = gateway.post(
                            CHAT, jwt.issueApiToken(otherCaller), PROMPT.replace("\"chat\"", "\"hidden\""));
                    assertThat(ordinary.statusCode()).as(ordinary.body()).isEqualTo(200);
                    var unclassified = identityUsage(
                            usage,
                            team,
                            ordinary.headers().firstValue("x-clever-request-id").orElseThrow(),
                            1);
                    assertThat(unclassified.userKey()).isNull();
                    assertThat(unclassified.issuerKey()).isNull();
                    assertThat(unclassified.mappingKey()).isNull();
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

    @Test
    void validatesClaimRulesBeforeOpeningDiscovery() {
        var config = CleverConfig.fromSystem();
        try (var runtime = new ApacheHttpRuntime()) {
            var profiles = JSON.createArrayNode();
            var profile = profiles.addObject()
                    .put("issuer", "https://id.example.test")
                    .put("audience", AUDIENCE);
            var mappings = profile.putArray("claim_mappings");
            var rule = mapping(mappings.addObject(), "reports", 0, "caller", "team", "department", "exact", "finance");
            String valid = profiles.toString();
            assertThat(LlmOidcCallers.parse(valid, config, runtime)).isNotNull();
            rule.put("enabled", false);
            assertThat(LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isNotNull();
            mappings.add(rule.deepCopy().put("enabled", true));
            for (String invalid : List.of(
                    profiles.toString(),
                    valid.replace("\"exact\"", "\"prefix\""),
                    valid.replace("\"priority\":0", "\"priority\":4294967296"),
                    valid.replace("\"priority\":0", "\"priority\":0.0"),
                    valid.replace("[\"finance\"]", "[true]"),
                    valid.replace("[\"finance\"]", "[]"),
                    valid.replace("\"team_id\":\"team\"", "\"team_id\":\"@platform\""))) {
                assertThatThrownBy(() -> LlmOidcCallers.parse(invalid, config, runtime))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("CLEVER_LLM_OIDC_ISSUERS");
            }
        }
    }

    @Test
    void inferenceCannotReuseTheSignInIssuerAndAudiencePair() throws ReflectiveOperationException {
        String issuer = "https://id.example.test";
        String signInAudience = "browser-sign-in";
        var config = withSignIn(issuer, signInAudience);
        var profiles = JSON.createArrayNode();
        var profile = profiles.addObject().put("issuer", issuer).put("audience", signInAudience);
        mapping(
                profile.putArray("claim_mappings").addObject(),
                "reports",
                0,
                "caller",
                "team",
                "department",
                "exact",
                "finance");
        try (var runtime = new ApacheHttpRuntime()) {
            assertThatThrownBy(() -> LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("separate from the sign-in audience");
            profile.put("audience", AUDIENCE);
            var partner = profile.deepCopy().put("issuer", "https://partner.example.test");
            profiles.add(partner);
            assertThat(LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isNotNull();
            partner.put("audience", signInAudience);
            assertThat(LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isNotNull();
        }
    }

    private static CleverConfig withSignIn(String issuer, String audience) throws ReflectiveOperationException {
        var defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "oidcIssuer" -> Optional.of(issuer);
                case "oidcAudience" -> Optional.of(audience);
                case "oidcAllowHttp" -> true;
                case "oidcJwksCacheTtl" -> Duration.ofMinutes(2);
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    @Test
    void rejectsRepeatedIssuersAndProfilesWithoutCallerTargets() {
        var config = CleverConfig.fromSystem();
        try (var runtime = new ApacheHttpRuntime()) {
            var profiles = JSON.createArrayNode();
            var first = profiles.addObject()
                    .put("issuer", "https://issuer.example.test")
                    .put("audience", AUDIENCE);
            assertThatThrownBy(() -> LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("requires bindings or claim_mappings");

            first.putArray("bindings").add(binding(SUBJECT, "caller", "team"));
            var partner = first.deepCopy().put("audience", "partner-inference");
            profiles.add(partner);
            assertThatThrownBy(() -> LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("duplicate issuer");
            partner.put("issuer", "https://partner.example.test");
            assertThat(LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isNotNull();
        }
    }

    @Test
    void rejectsOutOfRangePrioritiesAndOversizedClaimRulesWithoutTruncation() {
        var config = CleverConfig.fromSystem();
        try (var runtime = new ApacheHttpRuntime()) {
            var profiles = JSON.createArrayNode();
            var rules = profiles.addObject()
                    .put("issuer", "https://issuer.example.test")
                    .put("audience", AUDIENCE)
                    .putArray("claim_mappings");
            var rule = mapping(rules.addObject(), "reports", 0, "caller", "team");
            var conditions = rule.putArray("match");
            assertThatThrownBy(() -> LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("match must be a nonempty array");

            var values = conditions
                    .addObject()
                    .put("claim", "realm_access.roles")
                    .put("op", "contains")
                    .putArray("values");
            for (int i = 0; i < 64; i++) values.add("role-" + i);
            for (int i = 1; i < 16; i++) condition(conditions.addObject(), "claim-" + i, "exact", "required");
            rule.remove("priority");
            assertThat(LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isNotNull();
            rule.put("priority", -1);
            assertThatThrownBy(() -> LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("unsigned 32-bit integer");
            rule.put("priority", 0xffff_ffffL);
            assertThat(LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isNotNull();

            values.add("overflow");
            assertThatThrownBy(() -> LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("up to 64 strings");
            values.remove(64);
            condition(conditions.addObject(), "extra", "exact", "required");
            assertThatThrownBy(() -> LlmOidcCallers.parse(profiles.toString(), config, runtime))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("up to 16 conditions");
        }
    }

    private static ObjectNode mapping(
            ObjectNode mapping,
            String name,
            int priority,
            String caller,
            String team,
            String claim,
            String op,
            String expected) {
        mapping(mapping, name, priority, caller, team);
        condition(mapping.putArray("match").addObject(), claim, op, expected);
        return mapping;
    }

    private static LlmUsageStore.IdentityUsage identityUsage(
            JdbcLlmUsageStore usage, String team, String id, int attempts) throws SQLException {
        var rows = usage.identityUsage(team, 0, 0, id, LlmUsageStore.AttributionGroup.IDENTITY, 10);
        assertThat(rows).hasSize(1);
        var row = rows.getFirst();
        assertThat(row.requests()).isOne();
        assertThat(row.attempts()).isEqualTo(attempts);
        return row;
    }

    private static String explanationIdentity(HikariDataSource db, String requestId, String team, String caller)
            throws SQLException {
        try (var connection = db.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT team_id,caller_id,identity_key,local_token,decisions_json FROM clever_llm_route_explanation WHERE request_id=?")) {
            statement.setString(1, requestId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("team_id")).isEqualTo(team);
                assertThat(row.getString("caller_id")).isEqualTo(caller);
                assertThat(row.getBoolean("local_token")).isFalse();
                assertThat(row.getString("decisions_json"))
                        .doesNotContain("MappedAnalyst", SUBJECT, "a-analysts", "ignored@example.test", "eyJ");
                String identity = row.getString("identity_key");
                assertThat(row.next()).isFalse();
                return identity;
            }
        }
    }

    private static ObjectNode mapping(ObjectNode mapping, String name, int priority, String caller, String team) {
        mapping.put("name", name).put("priority", priority);
        mapping.putObject("resolve").put("caller_id", caller).put("team_id", team);
        return mapping;
    }

    private static void condition(ObjectNode condition, String claim, String op, String... expected) {
        var values = condition.put("claim", claim).put("op", op).putArray("values");
        for (String value : expected) values.add(value);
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
        return token(key, kid, issuer, audience, subject, expires, JSON.createObjectNode());
    }

    static String token(
            KeyPair key,
            String kid,
            String issuer,
            String audience,
            String subject,
            long expires,
            ObjectNode additionalClaims)
            throws Exception {
        var claims = JSON.createObjectNode()
                .put("iss", issuer)
                .put("aud", audience)
                .put("sub", subject)
                .put("exp", expires)
                .put("email", "ignored@example.test")
                .put("email_verified", true);
        claims.setAll(additionalClaims);
        var header = JSON.createObjectNode().put("alg", "RS256").put("kid", kid).put("typ", "JWT");
        String signingInput = B64.encodeToString(JSON.writeValueAsBytes(header)) + "."
                + B64.encodeToString(JSON.writeValueAsBytes(claims));
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key.getPrivate());
        signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + B64.encodeToString(signature.sign());
    }

    static byte[] jwks(KeyPair key, String kid) throws Exception {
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

    static void send(HttpExchange exchange, byte[] bytes) throws IOException {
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
