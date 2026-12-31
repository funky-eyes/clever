package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.RoleCatalog;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.JdbcStoreContext;
import icu.funkye.clever.persistence.JdbcStoreModule;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class LlmRegistryContractTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final UpstreamTargetPolicy POLICY = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
    private static final int CHAT_LIMIT = 1024;

    @Test
    void h2() throws Exception {
        exercise(
                StandardDatabaseDialect.H2,
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
    }

    @Test
    void optionalManagementReadAuditPreservesTeamIsolation() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = registry(db, StandardDatabaseDialect.H2, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("audit-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("audit-own", "", owner.id(), List.of())
                    .id();
            String other =
                    identities.createTeam("audit-other", "", null, List.of()).id();
            var jwt = new LocalJwtService(Optional.of("llm-read-audit-session-key-used-only-for-tests"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
            long now = Instant.now().getEpochSecond();
            String token = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var store = new JdbcAuditTrailStore(db);
            Router enabled = new Router();
            new LlmManagementApi(
                            auth,
                            registry,
                            POLICY,
                            new AuditTrailService(store, identities, PlatformRuntimeMetrics.disabled(), true))
                    .register(enabled);
            call(enabled, "GET", "/teams/" + team + "/llm/providers", token, "", 200);
            call(enabled, "GET", "/teams/" + other + "/llm/providers", token, "", 403);
            var events = store.search(AuditQuery.latest(20));
            assertThat(events).hasSize(2);
            assertThat(events).allSatisfy(event -> {
                assertThat(event.action()).isEqualTo(icu.funkye.clever.audit.AuditAction.READ);
                assertThat(event.userId()).isEqualTo(owner.id());
                assertThat(event.resourceType()).isEqualTo("llm_provider");
                assertThat(event.contextJson()).doesNotContain(token);
            });
            assertThat(events).extracting(event -> event.success()).containsExactlyInAnyOrder(true, false);
            Router disabled = new Router();
            new LlmManagementApi(
                            auth,
                            registry,
                            POLICY,
                            new AuditTrailService(store, identities, PlatformRuntimeMetrics.disabled(), false))
                    .register(disabled);
            call(disabled, "GET", "/teams/" + team + "/llm/providers", token, "", 200);
            assertThat(store.search(AuditQuery.latest(20))).hasSize(2);
        }
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank(), name + " test database not configured");
        exercise(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private void exercise(StandardDatabaseDialect dialect, String url, String user, String password) throws Exception {
        HikariConfig config = new HikariConfig();
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        try (var db = new HikariDataSource(config);
                var replicaDb = new HikariDataSource(config);
                var client = HttpClient.newHttpClient();
                var llmTransport = new ApacheLlmTransport(1, Duration.ofSeconds(5))) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            LlmRegistry writer = registry(db, dialect, cipher);
            LlmRegistry replica = registry(replicaDb, dialect, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            String suffix = UUID.randomUUID().toString();
            var owner = identities.createUser("owner-" + suffix, null, null, "hash", false, List.of());
            var viewer = identities.createUser("viewer-" + suffix, null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("a-" + suffix, "", owner.id(), List.of(new MemberSeed(viewer.id(), "viewer")))
                    .id();
            var other =
                    identities.createTeam("b-" + suffix, "", null, List.of()).id();
            var jwt = new LocalJwtService(Optional.of("llm-contract-session-key-used-only-for-tests"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var tokens = new JdbcApiTokenStore(db);
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
            var auditStore = new JdbcAuditTrailStore(db);
            var audit = new AuditTrailService(auditStore, identities);
            long now = Instant.now().getEpochSecond();
            String token = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            String viewerToken = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                    .token();
            Router router = new Router();
            new LlmManagementApi(auth, writer, POLICY, audit)
                    .register(router, new JdbcLlmUsageStore(db), new JdbcLlmQuotaStore(db));
            new TokenApi(auth, tokens, jwt, audit, (LlmCallerStore) writer).register(router);
            var usage = new JdbcLlmUsageStore(replicaDb);
            new OpenAiApi(
                            new LlmCallerAccess(auth, (LlmCallerStore) replica, POLICY),
                            new OpenAiChatAdapter(
                                    llmTransport,
                                    Duration.ofSeconds(5),
                                    CHAT_LIMIT,
                                    4096,
                                    new PlatformRuntimeMetrics(),
                                    usage),
                            CHAT_LIMIT)
                    .register(router);
            String providers = "/teams/" + team + "/llm/providers";
            String models = "/teams/" + team + "/llm/models";
            var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var received = new AtomicReference<String>();
            var sent = new AtomicInteger();
            upstream.createContext("/v1", exchange -> {
                try (exchange) {
                    received.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    sent.incrementAndGet();
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            upstream.start();
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            String first = "initial-key-" + suffix;
            String next = "replacement-key-" + suffix;
            try (var netty = new NettyHttp1TestServer(router)) {
                call(router, "GET", providers, null, "", 401);
                call(router, "GET", "/teams/" + other + "/llm/providers", token, "", 403);
                String payload = JSON.createObjectNode()
                        .put("name", "hosted")
                        .put("base_url", base)
                        .put("secret", first)
                        .toString();
                call(router, "POST", providers.replace(team, other), token, payload, 403);
                call(router, "POST", providers, token, payload.replace("127.0.0.1", "127.0.0.2"), 400);
                call(router, "POST", providers, viewerToken, payload, 403);
                call(router, "POST", providers, token, payload + "{}", 400);
                call(
                        router,
                        "POST",
                        providers,
                        token,
                        payload.replace(first, first + "\",\"secret\":\"duplicate"),
                        400);
                var created = netty.post(providers, token, payload);
                assertThat(created.statusCode()).isEqualTo(201);
                assertThat(created.body()).doesNotContain(first);
                String providerId = JSON.readTree(created.body()).path("id").asText();
                String provider = providers + "/" + providerId;
                assertThat(call(router, "GET", provider, viewerToken, "", 200)
                                .path("has_secret")
                                .asBoolean())
                        .isTrue();
                assertThat(ciphertext(db, providerId))
                        .startsWith(cipher.currentEnvelopePrefix())
                        .doesNotContain(first);
                assertThat(call(router, "GET", providers, token, "", 200)
                                .path("items")
                                .size())
                        .isOne();
                assertThat(call(router, "GET", provider, token, "", 200).toString())
                        .doesNotContain(first);
                String modelBody = JSON.createObjectNode()
                        .put("name", "chat")
                        .put("provider_model", "vendor-native")
                        .put("provider_id", providerId)
                        .toString();
                var m = call(router, "POST", models, token, modelBody, 201);
                assertThat(m.path("capability").asText()).isEqualTo("chat");
                String modelId = m.path("id").asText();
                String model = models + "/" + modelId;
                exerciseScopedBudgets(
                        router,
                        netty,
                        team,
                        other,
                        token,
                        viewerToken,
                        providerId,
                        modelId,
                        m.path("name").asText());
                exerciseChatPolicy(router, netty, writer, replica, team, other, token, viewerToken, modelId);
                call(router, "POST", models, token, modelBody, 409);
                // A store client also cannot bind a model to a different team's credential.
                assertThatThrownBy(() -> writer.createModel(new LlmRegistry.Model(
                                UUID.randomUUID().toString(), other, "illegal", providerId, "native", true, 0)))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                call(router, "DELETE", provider + "?version=0", token, "", 409);

                LlmRegistry.Dispatch<Integer> send = (entry, adapter, endpoint, secret) -> {
                    assertThat(entry.providerModel()).isEqualTo("vendor-native");
                    assertThat(adapter).isEqualTo("openai");
                    assertThat(replicaDb.getHikariPoolMXBean().getActiveConnections())
                            .isZero();
                    return client.send(
                                    HttpRequest.newBuilder(endpoint)
                                            .header("Authorization", "Bearer " + secret)
                                            .GET()
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode();
                };
                assertThat(replica.dispatchCurrent(replica.resolve(team, "chat"), POLICY, send))
                        .isEqualTo(204);
                assertThat(received.get()).isEqualTo("Bearer " + first);
                call(router, "PUT", provider, token, "{\"version\":0,\"base_url\":\"" + base + "/other\"}", 400);
                var secondAlias =
                        call(router, "POST", models, token, modelBody.replace("\"chat\"", "\"secondary\""), 201);
                String secondary = models + "/" + secondAlias.path("id").asText();
                var beforeCapabilityUpdate = replica.resolve(team, "secondary");
                call(router, "PUT", secondary, token, "{\"version\":0,\"capability\":\"tools\"}", 400);
                var updated =
                        call(router, "PUT", secondary, token, "{\"version\":0,\"capability\":\"embeddings\"}", 200);
                assertThat(updated.path("capability").asText()).isEqualTo("embeddings");
                assertThat(replica.model(team, secondAlias.path("id").asText())
                                .orElseThrow()
                                .capability())
                        .isEqualTo(LlmRegistry.Capability.EMBEDDINGS);
                assertThat(call(router, "PUT", secondary, token, "{\"version\":1}", 200)
                                .path("capability")
                                .asText())
                        .isEqualTo("embeddings");
                assertThatThrownBy(() -> replica.dispatchCurrent(beforeCapabilityUpdate, POLICY, send))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                exerciseExtendedChatPolicy(
                        router,
                        replica,
                        db,
                        team,
                        other,
                        token,
                        modelId,
                        secondAlias.path("id").asText(),
                        providerId,
                        base);
                var beforeRotation = replica.resolve(team, "chat");
                assertThatThrownBy(() -> replica.resolve(team, "CHAT")).isInstanceOf(LlmRegistry.Conflict.class);
                String before = ciphertext(db, providerId);
                call(router, "PUT", provider, token, "{\"version\":0,\"name\":\"renamed\"}", 200);
                assertThat(ciphertext(db, providerId)).isEqualTo(before);
                call(router, "PUT", provider, token, "{\"version\":1,\"secret\":\"" + next + "\"}", 200);
                assertThat(replica.dispatchCurrent(replica.resolve(team, "chat"), POLICY, send))
                        .isEqualTo(204);
                assertThatThrownBy(() -> replica.dispatchCurrent(beforeRotation, POLICY, send))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThat(replica.dispatchCurrent(replica.resolve(team, "secondary"), POLICY, send))
                        .isEqualTo(204);
                assertThat(received.get()).isEqualTo("Bearer " + next);
                call(router, "PUT", provider, token, "{\"version\":2,\"enabled\":false}", 200);
                assertThatThrownBy(() -> replica.dispatchCurrent(replica.resolve(team, "chat"), POLICY, send))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                call(router, "PUT", provider, token, "{\"version\":3,\"enabled\":true}", 200);
                call(router, "PUT", model, token, "{\"version\":0,\"enabled\":false}", 200);
                assertThatThrownBy(() -> replica.dispatchCurrent(replica.resolve(team, "chat"), POLICY, send))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                call(router, "PUT", model, token, "{\"version\":0,\"enabled\":true}", 409);
                call(router, "PUT", model, token, "{\"version\":1,\"enabled\":true}", 200);
                call(router, "PUT", provider, token, "{\"version\":4,\"secret\":null}", 200);
                assertThat(ciphertext(db, providerId)).isNull();
                call(router, "PUT", provider, token, "{\"version\":3,\"secret\":\"" + first + "\"}", 409);
                assertThatThrownBy(() -> replica.dispatchCurrent(replica.resolve(team, "chat"), POLICY, send))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThat(sent.get()).isEqualTo(3);
                call(router, "DELETE", secondary + "?version=2", token, "", 204);
                call(router, "DELETE", model + "?version=2", token, "", 204);
                call(router, "GET", model + "/chat-policy", token, "", 404);
                assertThatThrownBy(() -> replica.chatPolicy(team, modelId)).isInstanceOf(LlmRegistry.Conflict.class);
                call(router, "DELETE", provider + "?version=5", token, "", 204);
                call(router, "GET", provider, token, "", 404);
                var records = auditStore.search(AuditQuery.latest(100));
                assertThat(records).anyMatch(r -> modelId.equals(r.resourceId()));
                assertThat(records)
                        .anyMatch(r -> modelId.equals(r.resourceId()) && "llm_chat_policy".equals(r.resourceType()));
                assertThat(records.toString())
                        .doesNotContain(first, next, token, "私密内容", "external-inspector-key", "rotated-inspector-key");
                var platformAdmin = identities.createUser("platform-" + suffix, null, null, "hash", true, List.of());
                String platformSession = sessions.issue(
                                jwt, platformAdmin.id(), null, platformAdmin.version(), now, now + 3600)
                        .token();
                var roleAdmin = identities.createUser("role-admin-" + suffix, null, null, "hash", false, List.of());
                identities.assignRole(roleAdmin.id(), "platform_admin", RoleCatalog.Scope.GLOBAL, null);
                String roleSession = sessions.issue(jwt, roleAdmin.id(), null, roleAdmin.version(), now, now + 3600)
                        .token();
                call(router, "GET", "/llm/providers", roleSession, "", 200);
                String narrowedSession = sessions.issue(
                                jwt, platformAdmin.id(), Set.of(team), platformAdmin.version(), now, now + 3600)
                        .token();
                call(router, "GET", "/llm/providers", narrowedSession, "", 403);
                exerciseCatalog(
                        router,
                        replica,
                        auth,
                        db,
                        client,
                        received,
                        sent,
                        team,
                        other,
                        token,
                        platformSession,
                        base,
                        suffix,
                        first,
                        next);
                exercisePromptCache(router, replica, team, token, providers, models, base, suffix);
                exerciseChatAudio(router, netty, replica, usage, upstream, sent, base, team, token);
                exerciseNativeCloud(router, db, replica, base, team, token);
                exerciseTaggedFallback(router, netty, usage, upstream, base, team, token, viewerToken);
                exerciseRoundRobinFallback(router, netty, db, replica, upstream, base, team, token, viewerToken);
                exerciseWildcardAliases(router, netty, replica, usage, upstream, base, team, token);
                exerciseRetryTiming(router, netty, replica, usage, upstream, base, team, token, viewerToken);
            } finally {
                upstream.stop(0);
            }
            assertThat(db.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(replicaDb.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    private static void exerciseRetryTiming(
            Router router,
            NettyHttp1TestServer gateway,
            LlmRegistry registry,
            JdbcLlmUsageStore usage,
            HttpServer upstream,
            String base,
            String team,
            String owner,
            String viewer)
            throws Exception {
        var primaryCalls = new AtomicInteger();
        var backupCalls = new AtomicInteger();
        var status = new AtomicInteger(429);
        var header = new AtomicReference<>("180");
        var key = new AtomicReference<>("before-rotation");
        var rotate = new AtomicReference<Runnable>();
        var timings = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        upstream.createContext("/retry-primary/v1/chat/completions", exchange -> {
            try (exchange) {
                primaryCalls.incrementAndGet();
                timings.add(System.nanoTime());
                if (!List.of("Bearer " + key.get())
                        .equals(exchange.getRequestHeaders().get("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                var beforeReply = rotate.getAndSet(null);
                if (beforeReply != null) beforeReply.run();
                if (status.get() == 200) {
                    taggedReply(exchange, "primary");
                    return;
                }
                var hint = header.get();
                if (hint != null) exchange.getResponseHeaders().set("Retry-After", hint);
                exchange.sendResponseHeaders(status.get(), -1);
            }
        });
        upstream.createContext("/retry-backup/v1/chat/completions", exchange -> {
            try (exchange) {
                backupCalls.incrementAndGet();
                if (!List.of("Bearer backup-key")
                        .equals(exchange.getRequestHeaders().get("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                taggedReply(exchange, "backup");
            }
        });
        String root = "/teams/" + team + "/llm/";
        String primary = retryProvider(router, root, owner, base, "retry-primary", key.get());
        String backup = retryProvider(router, root, owner, base, "retry-backup", "backup-key");
        String alias = "retry-timing";
        String model = call(
                        router,
                        "POST",
                        root + "models",
                        owner,
                        JSON.createObjectNode()
                                .put("name", alias)
                                .put("provider_id", primary)
                                .put("provider_model", "a")
                                .toString(),
                        201)
                .path("id")
                .textValue();
        String path = root + "models/" + model + "/fallbacks";
        String invoke = "/v1/chat/completions";
        String chat =
                """
                {"model":"retry-timing","messages":[{"role":"user","content":"hello"}]}
                """;
        String token = wildcardToken(router, owner, team, alias, model);
        var policy = JSON.createObjectNode().put("version", 0).put("strategy", "failover");
        policy.putArray("targets").addObject().put("provider_id", backup).put("provider_model", "b");
        var retry = policy.putObject("retry_policy").put("max_fallbacks", 1).put("max_retry_after_ms", 5000);
        retry.put("backoff", "linear");
        call(router, "PUT", path, owner, policy.toString(), 400);
        retry.remove("backoff");
        call(router, "PUT", path, owner, policy.toString(), 200);
        // The legacy policy honors its provider limit before any retry or fallback.
        assertThat(gateway.post(invoke, token, chat).statusCode()).isEqualTo(429);
        assertThat(primaryCalls).hasValue(1);
        assertThat(backupCalls).hasValue(0);
        policy.put("version", 1);
        retry.put("backoff", "exponential");
        call(router, "PUT", path, viewer, policy.toString(), 403);
        call(router, "PUT", path, owner, policy.toString(), 200);
        call(router, "PUT", path, owner, policy.toString(), 409);
        assertThat(call(router, "GET", path, viewer, "", 200)
                        .at("/retry_policy/backoff")
                        .asText())
                .isEqualTo("exponential");
        assertThat(registry.fallbacks(team, model)
                        .retryPolicy()
                        .toJson()
                        .path("backoff")
                        .asText())
                .isEqualTo("exponential");
        var switched = gateway.post(invoke, token, chat);
        assertThat(switched.statusCode()).isEqualTo(200);
        assertThat(switched.body()).contains("backup");
        assertThat(primaryCalls).hasValue(2);
        assertThat(backupCalls).hasValue(1);
        // The status whitelist and both provider and request deadlines still apply.
        policy.put("version", 2);
        retry.put("same_target_retries", 2).remove("backoff");
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(registry.fallbacks(team, model)
                        .retryPolicy()
                        .toJson()
                        .path("backoff")
                        .asText())
                .isEqualTo("exponential");
        status.set(422);
        assertThat(gateway.post(invoke, token, chat).statusCode()).isEqualTo(502);
        status.set(429);
        assertThat(gateway.post(invoke, token, chat).statusCode()).isEqualTo(429);
        header.set("5");
        assertThat(gateway.post(invoke, token, chat).statusCode()).isEqualTo(429);
        assertThat(primaryCalls).hasValue(5);
        assertThat(backupCalls).hasValue(1);
        timings.clear();
        header.set(null);
        var repeated = gateway.post(invoke, token, chat);
        assertThat(repeated.body()).contains("backup");
        assertThat(timings).hasSize(3);
        assertThat(timings.get(1) - timings.get(0)).isGreaterThanOrEqualTo(250_000_000L);
        assertThat(timings.get(2) - timings.get(1)).isGreaterThanOrEqualTo(500_000_000L);
        assertThat(primaryCalls).hasValue(8);
        assertThat(backupCalls).hasValue(2);
        String id = repeated.headers().firstValue("x-clever-request-id").orElseThrow();
        assertThat(usage.diagnostics(team, id))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(primary, primary, primary, backup);
        policy.put("version", 3).put("primary_retries", 1);
        call(router, "PUT", path, owner, policy.toString(), 200);
        timings.clear();
        header.set("1");
        assertThat(gateway.post(invoke, token, chat).body()).contains("backup");
        assertThat(timings).hasSize(2);
        assertThat(timings.getLast() - timings.getFirst()).isGreaterThanOrEqualTo(1_000_000_000L);
        assertThat(primaryCalls).hasValue(10);
        assertThat(backupCalls).hasValue(3);
        header.set(null);
        var old = registry.provider(team, primary).orElseThrow();
        rotate.set(() -> {
            try {
                registry.updateProvider(old, true, "after-rotation");
                key.set("after-rotation");
            } catch (java.sql.SQLException failure) {
                throw new AssertionError(failure);
            }
        });
        var stale = gateway.post(invoke, token, chat);
        assertThat(key.get()).isEqualTo("after-rotation");
        assertThat(stale.statusCode()).isEqualTo(403);
        assertThat(stale.body()).doesNotContain("before-rotation", "after-rotation");
        assertThat(primaryCalls).hasValue(11);
        assertThat(backupCalls).hasValue(3);
        status.set(200);
        assertThat(gateway.post(invoke, token, chat).body()).contains("primary");
        assertThat(primaryCalls).hasValue(12);
        assertThat(backupCalls).hasValue(3);
        policy.put("version", 4);
        retry.put("backoff", "fixed");
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(call(router, "GET", path, owner, "", 200)
                        .path("retry_policy")
                        .has("backoff"))
                .isFalse();
        policy.put("version", 5).putNull("primary_retries").putArray("targets");
        retry.put("backoff", "exponential");
        call(router, "PUT", path, owner, policy.toString(), 200);
        var files = JSON.createObjectNode().put("version", 6).put("capability", "files");
        call(router, "PUT", root + "models/" + model, owner, files.toString(), 400);
        policy.put("version", 6);
        retry.put("backoff", "fixed");
        call(router, "PUT", path, owner, policy.toString(), 200);
        call(
                router,
                "PUT",
                root + "models/" + model,
                owner,
                files.put("version", 7).toString(),
                200);
        policy.put("version", 8);
        retry.put("backoff", "exponential");
        call(router, "PUT", path, owner, policy.toString(), 400);
        assertThat(registry.fallbacks(team, model).version()).isEqualTo(8);
    }

    private static String retryProvider(Router router, String root, String owner, String base, String name, String key)
            throws Exception {
        var value = JSON.createObjectNode()
                .put("name", name)
                .put("base_url", base.substring(0, base.length() - 3) + "/" + name + "/v1")
                .put("secret", key);
        return call(router, "POST", root + "providers", owner, value.toString(), 201)
                .path("id")
                .textValue();
    }

    private static void exerciseRoundRobinFallback(
            Router router,
            NettyHttp1TestServer netty,
            HikariDataSource db,
            LlmRegistry replica,
            HttpServer upstream,
            String base,
            String team,
            String owner,
            String viewer)
            throws Exception {
        String root = "/teams/" + team + "/llm/";
        var ids = new java.util.HashMap<String, String>();
        var visits = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var unavailable = new AtomicReference<>(Set.of("b"));
        var rejection = new AtomicInteger();
        for (String name : List.of("a", "b", "c")) {
            String prefix = "/weighted-" + name + "/v1";
            upstream.createContext(prefix + "/chat/completions", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    if (!List.of("Bearer key-" + name).equals(headers.get("Authorization"))
                            || headers.containsKey("X-AISIX-Routing-Key")
                            || headers.containsKey("Cookie")) {
                        exchange.sendResponseHeaders(401, -1);
                        return;
                    }
                    visits.add(name);
                    if (rejection.get() != 0) {
                        exchange.getResponseHeaders().set("Retry-After", "180");
                        exchange.sendResponseHeaders(rejection.get(), -1);
                        return;
                    }
                    if (unavailable.get().contains(name)) exchange.sendResponseHeaders(429, -1);
                    else taggedReply(exchange, "from-" + name);
                }
            });
            var provider = JSON.createObjectNode()
                    .put("name", "weighted-" + name)
                    .put("base_url", base.substring(0, base.length() - 3) + prefix)
                    .put("secret", "key-" + name);
            ids.put(
                    name,
                    call(router, "POST", root + "providers", owner, provider.toString(), 201)
                            .path("id")
                            .asText());
        }
        var alias = JSON.createObjectNode()
                .put("name", "weighted-order")
                .put("provider_id", ids.get("a"))
                .put("provider_model", "a");
        String modelId = call(router, "POST", root + "models", owner, alias.toString(), 201)
                .path("id")
                .asText();
        String path = root + "models/" + modelId + "/fallbacks";
        var policy = JSON.createObjectNode().put("version", 0).put("strategy", "round_robin");
        var targets = policy.putArray("targets");
        var b = targets.addObject()
                .put("provider_id", ids.get("b"))
                .put("provider_model", "b")
                .put("weight", 3);
        var c = targets.addObject().put("provider_id", ids.get("c")).put("provider_model", "c");
        call(router, "PUT", path, owner, policy.toString(), 200);
        String token = wildcardToken(router, owner, team, "weighted-order", modelId);
        String chat =
                """
                {"model":"weighted-order","messages":[{"role":"user","content":"hello"}]}
                """;
        String invoke = "/v1/chat/completions";
        assertThat(netty.post(invoke, token, chat).body()).contains("from-a");
        assertThat(visits).containsExactly("b", "a");
        visits.clear();
        policy.put("version", 1).put("fallback_order", "cyclic");
        call(router, "PUT", path, viewer, policy.toString(), 403);
        call(
                router,
                "PUT",
                path,
                owner,
                policy.deepCopy().put("strategy", "least_busy").toString(),
                400);
        call(
                router,
                "PUT",
                path,
                owner,
                policy.deepCopy().put("fallback_order", true).toString(),
                400);
        call(router, "PUT", path, owner, policy.toString(), 200);
        call(router, "PUT", path, owner, policy.toString(), 409);
        assertThat(call(router, "GET", path, owner, "", 200)
                        .path("fallback_order")
                        .asText())
                .isEqualTo("cyclic");
        assertThat(netty.post(invoke, token, chat).body()).contains("from-c");
        assertThat(visits).containsExactly("b", "c");
        visits.clear();
        unavailable.set(Set.of("b", "c"));
        policy.put("version", 2).remove("fallback_order");
        b.put("retries", 1);
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(netty.post(invoke, token, chat).body()).contains("from-a");
        assertThat(visits).containsExactly("b", "b", "c", "a");
        visits.clear();
        policy.put("version", 3);
        c.put("priority", -1);
        b.put("retries", 0);
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(netty.post(invoke, token, chat).body()).contains("from-a");
        assertThat(visits).containsExactly("b", "a");
        visits.clear();
        c.put("priority", 0);
        policy.put("version", 4).putObject("retry_policy").put("max_fallbacks", 1);
        call(router, "PUT", path, owner, policy.toString(), 200);
        var limited = netty.post(invoke, token, chat);
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(JSON.readTree(limited.body()).at("/error/code").asText()).isEqualTo("upstream_rate_limit");
        assertThat(visits).containsExactly("b", "c");
        visits.clear();
        policy.put("version", 5).put("strategy", "consistent_hash");
        var sources = policy.putArray("hash_on");
        var key = sources.addObject().put("type", "header");
        sources.addObject().put("type", "api_key");
        for (String reserved :
                List.of("Authorization", "CoOKie", "X-Vault-Tokens", "Proxy-Authorization", "X-Forwarded-For")) {
            key.put("name", reserved);
            call(router, "PUT", path, owner, policy.toString(), 400);
        }
        key.put("name", "X-AISIX-Routing-Key");
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(call(router, "GET", path, owner, "", 200).has("fallback_order"))
                .isFalse();
        var duplicate = netty.post(
                invoke,
                token,
                chat,
                Map.of("X-Aisix-Routing-Key", List.of("private-value"), "x-aisix-routing-key", List.of("other-value")));
        assertThat(duplicate.statusCode()).isEqualTo(400);
        assertThat(duplicate.body()).doesNotContain("private-value", "other-value");
        assertThat(visits).isEmpty();
        unavailable.set(Set.of());
        var headers = Map.of("X-AISIX-Routing-Key", List.of("private-value"), "Cookie", List.of("sid=private-cookie"));
        var first = netty.post(invoke, token, chat, headers);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).doesNotContain("private-value", "private-cookie");
        var explained = new JdbcLlmUsageStore(db)
                .explanation(
                        team, first.headers().firstValue("x-clever-request-id").orElseThrow(), null, null);
        assertThat(explained.strategy()).isEqualTo("consistent_hash");
        assertThat(explained.toString()).doesNotContain("private-value", "private-cookie", token);
        assertThat(netty.post(invoke, token, chat, headers).body()).isEqualTo(first.body());
        assertThat(visits).hasSize(2).containsOnly(visits.getFirst());
        assertThat(replica.fallbacks(team, modelId).routingOptions().hashOn())
                .containsExactly(
                        new LlmRoutingOptions.Source("header", "x-aisix-routing-key"),
                        new LlmRoutingOptions.Source("api_key", null));
        exerciseProbeOptions(router, db, replica, team, modelId, path, policy, owner, viewer);
        exercisePassiveOptions(router, netty, db, replica, team, owner, viewer, ids.get("a"), visits, rejection);
    }

    private static void exercisePassiveOptions(
            Router router,
            NettyHttp1TestServer gateway,
            HikariDataSource db,
            LlmRegistry replica,
            String team,
            String owner,
            String viewer,
            String primary,
            List<String> visits,
            AtomicInteger rejection)
            throws Exception {
        String root = "/teams/" + team + "/llm/";
        String alias = "passive-order";
        String model = call(
                        router,
                        "POST",
                        root + "models",
                        owner,
                        JSON.createObjectNode()
                                .put("name", alias)
                                .put("provider_id", primary)
                                .put("provider_model", "a")
                                .toString(),
                        201)
                .path("id")
                .textValue();
        String path = root + "models/" + model + "/fallbacks";
        String invoke = "/v1/chat/completions";
        String chat =
                """
                {"model":"passive-order","messages":[{"role":"user","content":"hello"}]}
                """;
        String token = wildcardToken(router, owner, team, alias, model);
        var policy = JSON.createObjectNode().put("version", 0).put("strategy", "failover");
        policy.putArray("targets");
        policy.putObject("retry_policy").putArray("retryable_statuses");
        var health = policy.putObject("health_policy")
                .put("failure_threshold", 1)
                .put("cooldown_ms", 750)
                .put("trigger_on_transport", false)
                .put("trigger_on_timeout", false)
                .put("max_retry_after_ms", 120000);
        var triggers = health.putArray("trigger_statuses").add(401).add(401);
        call(router, "PUT", path, owner, policy.toString(), 400);
        assertThat(storedPolicy(db, team, model)).isEqualTo(new StoredPolicy(null, null));
        triggers.remove(1);
        call(router, "PUT", path, viewer, policy.toString(), 403);
        call(router, "PUT", path, owner, policy.toString(), 200);
        call(router, "PUT", path, owner, policy.toString(), 409);
        assertThat(call(router, "GET", path, viewer, "", 200).path("health_policy"))
                .isEqualTo(health);
        assertThat(replica.fallbacks(team, model).healthPolicy().toJson()).isEqualTo(health);
        assertThat(storedPolicy(db, team, model).health()).doesNotContain("trigger_statuses", "max_retry_after_ms");
        assertThat(storedPolicy(db, team, model).routing()).contains("cooldown_options");
        var store = ((LlmCallerStore) replica).healthStore();
        var target = replica.resolve(team, alias).health().target();
        var old = store.acquire(target, 1000);
        visits.clear();
        rejection.set(429);
        assertThat(gateway.post(invoke, token, chat).statusCode()).isEqualTo(429);
        assertThat(replica.resolve(team, alias).health().phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        rejection.set(401);
        assertThat(gateway.post(invoke, token, chat).statusCode()).isEqualTo(502);
        assertThat(visits).containsExactly("a", "a");
        assertCooldown(db, model, 120000);
        store.observe(old, LlmHealthStore.Outcome.SUCCESS);
        assertThat(store.acquire(target, 1000)).isNull();
        var blocked = gateway.post(invoke, token, chat);
        assertThat(blocked.statusCode()).isEqualTo(503);
        assertThat(blocked.headers().firstValueAsLong("retry-after").orElseThrow())
                .isBetween(110L, 120L);
        assertThat(blocked.headers().firstValue("cache-control")).contains("no-store");
        assertThat(blocked.body()).contains("upstream_unavailable");
        var unauthorizedCooldown = gateway.post(invoke, "malformed", chat);
        assertThat(unauthorizedCooldown.statusCode()).isEqualTo(401);
        assertThat(unauthorizedCooldown.headers().firstValue("retry-after")).isEmpty();
        assertThat(unauthorizedCooldown.body()).doesNotContain("upstream_unavailable");
        assertThat(visits).hasSize(2);
        assertThat(call(router, "GET", path, viewer, "", 200)
                        .at("/target_health/0/status")
                        .textValue())
                .isEqualTo("cooldown");
        // A new model revision has its own state. A late result must not reapply the previous rule.
        policy.put("version", 1);
        triggers.add(429);
        health.put("max_retry_after_ms", 600000);
        call(router, "PUT", path, owner, policy.toString(), 200);
        store.observe(old, LlmHealthStore.Outcome.FAILURE);
        assertThat(replica.resolve(team, alias).health().phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        rejection.set(429);
        assertThat(gateway.post(invoke, token, chat).statusCode()).isEqualTo(429);
        assertCooldown(db, model, 180000);
        var blockedAgain = gateway.post(invoke, token, chat);
        assertThat(blockedAgain.statusCode()).isEqualTo(503);
        assertThat(blockedAgain.headers().firstValueAsLong("retry-after").orElseThrow())
                .isBetween(170L, 180L);
        assertThat(visits).hasSize(3);
        rejection.set(0);
        policy.put("version", 2);
        policy.putObject("health_policy")
                .putNull("trigger_statuses")
                .put("trigger_on_timeout", true)
                .put("trigger_on_transport", true)
                .put("max_retry_after_ms", 0);
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(storedPolicy(db, team, model).routing()).isNull();
        assertThat(replica.fallbacks(team, model).healthPolicy()).isEqualTo(new LlmHealthPolicy(1, 750));
        assertThat(gateway.post(invoke, token, chat).body()).contains("from-a");
        assertThat(visits).hasSize(4);
        String modelPath = root + "models/" + model;
        var files = JSON.createObjectNode().put("version", 4).put("capability", "files");
        policy.put("version", 3).putObject("health_policy").put("trigger_on_timeout", false);
        call(router, "PUT", path, owner, policy.toString(), 200);

        call(router, "PUT", modelPath, owner, files.toString(), 400);
        assertThat(replica.resolve(team, alias).capability()).isEqualTo(LlmRegistry.Capability.CHAT);
        policy.put("version", 4).putObject("health_policy").put("trigger_on_timeout", true);
        call(router, "PUT", path, owner, policy.toString(), 200);
        call(router, "PUT", modelPath, owner, files.put("version", 5).toString(), 200);
        assertThat(replica.resolve(team, alias).capability()).isEqualTo(LlmRegistry.Capability.FILES);
        policy.put("version", 6).putObject("health_policy").put("max_retry_after_ms", 1000);
        call(router, "PUT", path, owner, policy.toString(), 400);
        assertThat(replica.fallbacks(team, model).version()).isEqualTo(6);
        policy.putNull("health_policy");
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(replica.fallbacks(team, model).healthPolicy()).isNull();
    }

    private static void assertCooldown(HikariDataSource db, String model, long expected) throws Exception {
        try (var connection = db.getConnection();
                var query = connection.prepareStatement(
                        "SELECT cooldown_until, CURRENT_TIMESTAMP(3) FROM clever_llm_target_health WHERE model_id=?")) {
            query.setString(1, model);
            try (var result = query.executeQuery()) {
                assertThat(result.next()).isTrue();
                long remaining = result.getLong(1) - result.getTimestamp(2).getTime();
                assertThat(remaining).isBetween(expected - 10000, expected);
                assertThat(result.next()).isFalse();
            }
        }
    }

    private record StoredPolicy(String health, String routing) {}

    private static StoredPolicy storedPolicy(HikariDataSource db, String team, String modelId) throws Exception {
        try (var connection = db.getConnection();
                var query = connection.prepareStatement(
                        "SELECT health_policy, routing_options FROM clever_llm_model WHERE team_id=? AND id=?")) {
            query.setString(1, team);
            query.setString(2, modelId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return new StoredPolicy(row.getString(1), row.getString(2));
            }
        }
    }

    private static void exerciseProbeOptions(
            Router router,
            HikariDataSource db,
            LlmRegistry replica,
            String team,
            String modelId,
            String path,
            tools.jackson.databind.node.ObjectNode policy,
            String owner,
            String viewer)
            throws Exception {
        var health = policy.put("version", 6)
                .putObject("health_policy")
                .put("failure_threshold", 10)
                .put("cooldown_ms", 300000);
        var check = health.putObject("background_check")
                .put("interval_seconds", 3600)
                .put("timeout_seconds", 10)
                .put("max_tokens", 32)
                .put("stale_after_seconds", 10800)
                .put("prompt", "private-value");
        check.putArray("ignore_statuses").add(408).add(503);
        var invalid = call(router, "PUT", path, owner, policy.toString(), 400);
        assertThat(invalid.toString()).doesNotContain("private-value");
        assertThat(replica.fallbacks(team, modelId).healthPolicy()).isNull();
        check.put("prompt", "ping");
        health.putArray("trigger_statuses").add(401).add(503);
        health.put("max_retry_after_ms", 300000);
        call(router, "PUT", path, viewer, policy.toString(), 403);
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(call(router, "GET", path, owner, "", 200).path("health_policy"))
                .isEqualTo(health);
        assertThat(replica.fallbacks(team, modelId).healthPolicy().toJson()).isEqualTo(health);
        assertThat(replica.fallbacks(team, modelId).routingOptions().hashOn()).hasSize(2);
        assertThat(replica.fallbacks(team, modelId).routingOptions().targetRetries())
                .hasSize(1);
        String modelPath = path.substring(0, path.lastIndexOf('/'));
        call(
                router,
                "PUT",
                modelPath,
                owner,
                """
                {"version":7,"capability":"embeddings"}
                """,
                400);
        call(
                router,
                "PUT",
                modelPath,
                owner,
                """
                {"version":7,"provider_model":"probe-*"}
                """,
                400);
        var primaryProvider = replica.resolve(team, "weighted-order");
        var alternative = JSON.createObjectNode()
                .put("adapter", "anthropic")
                .put("name", "unprobeable")
                .put("base_url", primaryProvider.baseUrl())
                .put("secret", "fixture");
        var providerId = call(router, "POST", "/teams/" + team + "/llm/providers", owner, alternative.toString(), 201)
                .path("id")
                .asText();
        call(
                router,
                "PUT",
                modelPath,
                owner,
                JSON.createObjectNode()
                        .put("version", 7)
                        .put("provider_id", providerId)
                        .put("provider_model", "claude-sonnet-4")
                        .toString(),
                400);
        assertThat(replica.fallbacks(team, modelId).version()).isEqualTo(7);
        var primary = replica.resolve(team, "weighted-order").health().target();
        assertThat(primary.policy().toJson()).isEqualTo(health);
        var store = ((LlmCallerStore) replica).healthStore();
        var permit = store.claimBackground(primary);
        assertThat(permit).isNotNull();
        assertThat(store.backgroundLeaseCurrent(permit)).isTrue();
        store.observeBackground(permit, LlmHealthStore.BackgroundOutcome.FAILURE, 500);
        assertThat(replica.resolve(team, "weighted-order").health().phase()).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
        var observed = call(router, "GET", path, viewer, "", 200);
        assertThat(observed.at("/health_policy/background_check/prompt").asText())
                .isEqualTo("ping");
        assertThat(observed.at("/target_health/0/last_check_status").intValue()).isEqualTo(500);
        assertThat(observed.at("/target_health/0/last_check_at_ms").longValue()).isPositive();
        assertThat(observed.toString()).doesNotContain("private-value", "key-a", "key-b", "key-c");
        try (var connection = db.getConnection();
                var query = connection.prepareStatement(
                        "SELECT unhealthy_until - checked_at FROM clever_llm_background_health WHERE model_id=?")) {
            query.setString(1, modelId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getLong(1)).isEqualTo(10_800_000L);
            }
        }
        var saved = storedPolicy(db, team, modelId);
        assertThat(saved.health()).hasSizeLessThanOrEqualTo(128).doesNotContain("max_tokens");
        assertThat(JSON.readTree(saved.health())
                        .at("/background_check/interval_seconds")
                        .intValue())
                .isEqualTo(3600);
        assertThat(saved.routing()).contains("max_tokens").doesNotContain("private-value");
        policy.put("version", 7)
                .put("strategy", "round_robin")
                .put("fallback_order", "cyclic")
                .remove("hash_on");
        policy.remove("health_policy");
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(replica.fallbacks(team, modelId).healthPolicy().toJson()).isEqualTo(health);
        assertThat(replica.fallbacks(team, modelId).routingOptions().hashOn()).isEmpty();
        assertThat(replica.resolve(team, "weighted-order").health().phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        policy.put("version", 8).putObject("health_policy").putNull("background_check");
        call(router, "PUT", path, owner, policy.toString(), 200);
        assertThat(replica.fallbacks(team, modelId).healthPolicy().background()).isNull();
        var passive = storedPolicy(db, team, modelId);
        assertThat(passive.health()).doesNotContain("background_check");
        assertThat(passive.routing()).contains("cooldown_options", "trigger_statuses", "max_retry_after_ms");
        assertThat(passive.routing())
                .contains("cyclic")
                .doesNotContain("max_tokens", "ping", "ignore_statuses", "stale_after_seconds");
        call(
                router,
                "PUT",
                path,
                owner,
                """
                    {"version":9,"strategy":"failover","targets":[],"health_policy":null}
                    """,
                200);
        assertThat(storedPolicy(db, team, modelId)).isEqualTo(new StoredPolicy(null, null));
        call(
                router,
                "PUT",
                modelPath,
                owner,
                """
                {"version":10,"capability":"embeddings"}
                """,
                200);
        assertThat(replica.resolve(team, "weighted-order").capability()).isEqualTo(LlmRegistry.Capability.EMBEDDINGS);
    }

    private static void exerciseWildcardAliases(
            Router router,
            NettyHttp1TestServer netty,
            LlmRegistry replica,
            LlmUsageStore usage,
            HttpServer upstream,
            String base,
            String team,
            String owner)
            throws Exception {
        var received = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        upstream.createContext("/wildcards/v1/chat/completions", exchange -> {
            try (exchange) {
                received.add(JSON.readTree(exchange.getRequestBody().readAllBytes())
                        .path("model")
                        .asText());
                byte[] result =
                        """
                    {"id":"wild","object":"chat.completion","created":1,"model":"internal",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
                    """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, result.length);
                exchange.getResponseBody().write(result);
            }
        });
        String root = "/teams/" + team + "/llm/";
        String provider = call(
                        router,
                        "POST",
                        root + "providers",
                        owner,
                        JSON.createObjectNode()
                                .put("name", "wildcard")
                                .put("base_url", base.replace("/v1", "/wildcards/v1"))
                                .put("secret", "fixture")
                                .toString(),
                        201)
                .path("id")
                .asText();
        var alias = JSON.createObjectNode()
                .put("name", "vendor/*")
                .put("provider_id", provider)
                .put("provider_model", "up-*");
        call(
                router,
                "POST",
                root + "models",
                owner,
                alias.deepCopy().put("name", "vendor/*/*").toString(),
                400);
        String wildcard = call(router, "POST", root + "models", owner, alias.toString(), 201)
                .path("id")
                .asText();
        call(
                router,
                "PUT",
                root + "models/" + wildcard + "/fallbacks",
                owner,
                """
                {"version":0,"targets":[],"health_policy":{"background_check":{}}}
                """,
                400);
        String specific = call(
                        router,
                        "POST",
                        root + "models",
                        owner,
                        alias.deepCopy()
                                .put("name", "vendor/alpha-*")
                                .put("provider_model", "pinned")
                                .toString(),
                        201)
                .path("id")
                .asText();
        call(
                router,
                "PUT",
                root + "models/" + wildcard + "/chat-policy",
                owner,
                "{\"version\":0,\"guardrails\":null,\"cache_ttl_seconds\":60}",
                200);
        String caller = wildcardToken(router, owner, team, "wildcard-only", wildcard);
        String all = wildcardToken(router, owner, team, "wildcard-specific", wildcard, specific);

        assertThat(call(router, "GET", "/v1/models", all, "", 200).path("data").size())
                .isZero();
        var request = JSON.createObjectNode().put("model", "vendor/beta");
        request.putArray("messages").addObject().put("role", "user").put("content", "hello");
        var beta = netty.post("/v1/chat/completions", caller, request.toString());
        assertThat(beta.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(beta.body()).path("model").asText()).isEqualTo("vendor/beta");
        var gamma = netty.post(
                "/v1/chat/completions",
                caller,
                request.deepCopy().put("model", "vendor/gamma").toString());
        assertThat(gamma.statusCode()).isEqualTo(200);
        assertThat(netty.post("/v1/chat/completions", caller, request.toString())
                        .headers()
                        .firstValue("x-clever-cache"))
                .contains("hit");
        assertThat(received).containsExactly("up-beta", "up-gamma");
        assertThat(usage.aggregate(team, null, wildcard).attempts()).isEqualTo(2);

        String preferred = request.deepCopy().put("model", "vendor/alpha-4").toString();
        assertThat(netty.post("/v1/chat/completions", caller, preferred).statusCode())
                .isEqualTo(403);
        assertThat(netty.post("/v1/chat/completions", all, preferred).statusCode())
                .isEqualTo(200);
        assertThat(received).containsExactly("up-beta", "up-gamma", "pinned");
        assertThat(netty.post(
                                "/v1/chat/completions",
                                all,
                                request.deepCopy()
                                        .put("model", "wrong/vendor/beta")
                                        .toString())
                        .statusCode())
                .isEqualTo(403);

        var before = replica.resolve(team, "vendor/beta");
        assertThat(before.modelId()).isEqualTo(wildcard);
        String exact = call(
                        router,
                        "POST",
                        root + "models",
                        owner,
                        alias.deepCopy()
                                .put("name", "vendor/beta")
                                .put("provider_model", "exact")
                                .toString(),
                        201)
                .path("id")
                .asText();
        assertThatThrownBy(() -> replica.dispatchCurrent(before, POLICY, (model, adapter, target, secret) -> {
                    throw new AssertionError("shadowed wildcard dispatched");
                }))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThat(netty.post("/v1/chat/completions", caller, request.toString())
                        .statusCode())
                .isEqualTo(403);
        String exactCaller = wildcardToken(router, owner, team, "wildcard-and-exact", wildcard, exact);
        assertThat(call(router, "GET", "/v1/models", exactCaller, "", 200)
                        .path("data")
                        .get(0)
                        .path("id")
                        .asText())
                .isEqualTo("vendor/beta");
        assertThat(netty.post("/v1/chat/completions", exactCaller, request.toString())
                        .statusCode())
                .isEqualTo(200);
        call(router, "PUT", root + "models/" + exact, owner, "{\"version\":0,\"enabled\":false}", 200);
        assertThat(netty.post("/v1/chat/completions", exactCaller, request.toString())
                        .statusCode())
                .isEqualTo(403);
        assertThat(received).containsExactly("up-beta", "up-gamma", "pinned", "exact");
    }

    private static String wildcardToken(Router router, String owner, String team, String name, String... ids)
            throws Exception {
        var body = JSON.createObjectNode().put("name", name).put("team_id", team);
        body.putArray("permissions").add("llm.invoke");
        var grants = body.putArray("allowed_model_ids");
        for (String id : ids) grants.add(id);
        return call(router, "POST", "/tokens", owner, body.toString(), 201)
                .path("access_token")
                .asText();
    }

    private static void exerciseScopedBudgets(
            Router router,
            NettyHttp1TestServer netty,
            String team,
            String other,
            String owner,
            String viewer,
            String provider,
            String modelId,
            String modelAlias)
            throws Exception {
        String base = "/teams/" + team + "/llm/";
        var issue = JSON.createObjectNode().put("name", "budget-caller").put("team_id", team);
        issue.putArray("permissions").add("llm.invoke");
        issue.putArray("allowed_model_ids").add(modelId);
        var issued = call(router, "POST", "/tokens", owner, issue.toString(), 201);
        String callerId = issued.path("token").path("id").asText();
        String caller = base + "budgets/caller/" + callerId;
        String target = base + "budgets/provider/" + provider;
        String alertList = base + "budget-alerts";
        var change =
                """
                {"version":0,"currency":"USD","daily_limit":"25.125","enforcement":"warn","thresholds_pct":[100,80]}
                """;
        call(router, "GET", caller, null, "", 401);
        assertThat(call(router, "GET", caller, viewer, "", 200)
                        .path("daily_limit")
                        .isNull())
                .isTrue();
        call(router, "PUT", caller, viewer, change, 403);
        call(router, "GET", caller.replace(team, other), owner, "", 403);
        call(router, "GET", target.replace(team, other), owner, "", 403);
        call(router, "PUT", base + "budgets/caller/" + UUID.randomUUID(), owner, change, 404);
        call(router, "PUT", base + "budgets/provider/" + UUID.randomUUID(), owner, change, 404);
        call(router, "PUT", caller, owner, change.replace("[100,80]", "[80,80]"), 400);
        call(router, "PUT", caller, owner, change.replace("[100,80]", "[80.5]"), 400);
        var saved = call(router, "PUT", caller, owner, change, 200);
        assertThat(saved.path("version").asLong()).isOne();
        assertThat(saved.path("thresholds_pct").toString()).isEqualTo("[80,100]");
        assertThat(saved.path("enforcement").asText()).isEqualTo("warn");
        var http = netty.get(caller, viewer);
        assertThat(http.statusCode()).isEqualTo(200);
        assertThat(http.headers().firstValue("cache-control")).contains("no-store");
        assertThat(JSON.readTree(http.body())).isEqualTo(saved);
        call(router, "PUT", caller, owner, change, 409);
        var cleared = call(
                router,
                "PUT",
                caller,
                owner,
                "{\"version\":1,\"currency\":\"USD\",\"daily_limit\":null,\"enforcement\":\"warn\",\"thresholds_pct\":[]}",
                200);
        assertThat(cleared.path("daily_limit").isNull()).isTrue();
        assertThat(cleared.path("version").asLong()).isEqualTo(2);
        assertThat(call(router, "GET", target, owner, "", 200).path("scope").asText())
                .isEqualTo("provider");
        assertThat(call(router, "GET", base + "budget", owner, "", 200)
                        .path("version")
                        .asLong())
                .isZero();
        assertThat(call(router, "GET", alertList + "?limit=1", viewer, "", 200)
                        .path("items")
                        .size())
                .isZero();
        call(router, "GET", alertList + "?limit=101", owner, "", 400);
        call(router, "GET", alertList + "?limit=1&limit=2", owner, "", 400);
        call(router, "GET", alertList.replace(team, other), viewer, "", 403);

        String teamBudget = base + "budget";
        String quarter =
                """
                {"version":0,"currency":"USD","period":"quarter","timezone":"America/New_York","limit":"0"}
                """;
        call(router, "PUT", teamBudget, owner, quarter.replace("America/New_York", "+08:00"), 400);
        call(
                router,
                "PUT",
                teamBudget,
                owner,
                quarter.replace("\"quarter\"", "\"day\"").replace("America/New_York", "UTC"),
                400);
        call(router, "PUT", teamBudget, owner, quarter.replace("\"limit\"", "\"daily_limit\""), 400);
        var quarterly = call(router, "PUT", teamBudget, owner, quarter, 200);
        assertThat(quarterly.path("period").asText()).isEqualTo("quarter");
        assertThat(quarterly.path("timezone").asText()).isEqualTo("America/New_York");
        assertThat(quarterly.path("limit").asText()).isEqualTo("0");
        assertThat(quarterly.path("daily_limit").isNull()).isTrue();
        assertThat(quarterly.path("resets_at_ms").asLong()
                        - quarterly.path("period_start_ms").asLong())
                .isGreaterThan(89L * 86_400_000);
        call(router, "PUT", teamBudget, owner, "{\"version\":1,\"currency\":\"USD\",\"daily_limit\":null}", 409);

        var body = JSON.createObjectNode().put("model", modelAlias);
        body.putArray("messages").addObject().put("role", "user").put("content", "budget must stop admission");
        var refusal =
                netty.post("/v1/chat/completions", issued.path("access_token").asText(), body.toString());
        assertThat(refusal.statusCode()).isEqualTo(429);
        assertThat(JSON.readTree(refusal.body()).path("error").path("code").asText())
                .isEqualTo("budget_exceeded");
        assertThat(refusal.headers().firstValue("x-clever-budget-period")).contains("quarter");
        assertThat(refusal.headers().firstValue("x-clever-budget-resets-at-ms"))
                .contains(quarterly.path("resets_at_ms").asText());
        assertThat(refusal.headers().firstValueAsLong("retry-after").orElseThrow())
                .isPositive();
        long version = quarterly.path("version").longValue();
        for (String period : List.of("day", "week", "month")) {
            var cap = JSON.createObjectNode()
                    .put("version", version)
                    .put("currency", "USD")
                    .put("period", period)
                    .put("timezone", "Asia/Tokyo")
                    .put("limit", "0");
            var updatedBudget = call(router, "PUT", teamBudget, owner, cap.toString(), 200);
            assertThat(updatedBudget.path("period").asText()).isEqualTo(period);
            assertThat(updatedBudget.path("timezone").asText()).isEqualTo("Asia/Tokyo");
            assertThat(updatedBudget.path("daily_limit").isNull()).isTrue();
            assertThat(call(router, "GET", teamBudget, owner, "", 200).path("resets_at_ms"))
                    .isEqualTo(updatedBudget.path("resets_at_ms"));
            if ("day".equals(period)) {
                var localReset = java.time.Instant.ofEpochMilli(
                                updatedBudget.path("resets_at_ms").longValue())
                        .atZone(java.time.ZoneId.of("Asia/Tokyo"));
                assertThat(localReset.toLocalTime()).isEqualTo(java.time.LocalTime.MIDNIGHT);
                call(
                        router,
                        "PUT",
                        teamBudget,
                        owner,
                        "{\"version\":%d,\"currency\":\"USD\",\"daily_limit\":null}"
                                .formatted(updatedBudget.path("version").longValue()),
                        409);
            }
            var denied = netty.post(
                    "/v1/chat/completions", issued.path("access_token").asText(), body.toString());
            assertThat(denied.statusCode()).isEqualTo(429);
            assertThat(denied.headers().firstValue("x-clever-budget-period")).contains(period);
            assertThat(denied.headers().firstValue("x-clever-budget-resets-at-ms"))
                    .contains(updatedBudget.path("resets_at_ms").asText());
            assertThat(denied.headers().firstValueAsLong("retry-after").orElseThrow())
                    .isPositive();
            version = updatedBudget.path("version").longValue();
        }
        var restored = call(
                router,
                "PUT",
                teamBudget,
                owner,
                "{\"version\":%d,\"currency\":\"USD\",\"period\":\"day\",\"limit\":null}".formatted(version),
                200);
        assertThat(restored.path("period").asText()).isEqualTo("day");

        String quarterScoped = quarter.strip()
                .replace("\"version\":0", "\"version\":2")
                .replace("}", ",\"enforcement\":\"block\",\"thresholds_pct\":[]}");
        var zero = call(router, "PUT", caller, owner, quarterScoped, 200);
        assertThat(zero.path("limit").asText()).isEqualTo("0");
        call(
                router,
                "PUT",
                caller,
                owner,
                quarterScoped.replace("\"version\":2", "\"version\":3").replace("\"block\"", "\"warn\""),
                400);
        call(
                router,
                "PUT",
                caller,
                owner,
                "{\"version\":3,\"currency\":\"USD\",\"daily_limit\":null,\"enforcement\":\"block\",\"thresholds_pct\":[]}",
                409);

        call(
                router,
                "PUT",
                caller,
                owner,
                "{\"version\":3,\"currency\":\"USD\",\"period\":\"quarter\",\"limit\":null,"
                        + "\"enforcement\":\"block\",\"thresholds_pct\":[]}",
                200);
        String conditional = base + "conditional-budgets";
        var selector = JSON.createObjectNode()
                .put("caller_id", callerId)
                .put("model_id", modelId)
                .put("provider_id", provider);
        var conditionalBody = JSON.createObjectNode()
                .put("currency", "USD")
                .put("limit", "0")
                .put("period", "day")
                .set("match", selector);
        call(router, "GET", conditional, null, "", 401);
        call(router, "GET", conditional.replace(team, other), viewer, "", 403);
        call(router, "POST", conditional, viewer, conditionalBody.toString(), 403);
        call(
                router,
                "POST",
                conditional,
                owner,
                conditionalBody.toString().replace(modelId, UUID.randomUUID().toString()),
                404);
        call(router, "POST", conditional, owner, conditionalBody.toString().replace("caller_id", "caller_tag"), 400);
        var created = call(router, "POST", conditional, owner, conditionalBody.toString(), 201);
        String item = conditional + "/" + created.path("id").asText();
        assertThat(created.path("match")).isEqualTo(selector);
        assertThat(created.path("version").asLong()).isOne();
        assertThat(created.has("daily_limit")).isFalse();
        assertThat(call(router, "GET", conditional, owner, "", 200)
                        .path("items")
                        .path(0))
                .isEqualTo(created);
        assertThat(call(router, "GET", item, owner, "", 200)).isEqualTo(created);
        var blocked =
                netty.post("/v1/chat/completions", issued.path("access_token").asText(), body.toString());
        assertThat(blocked.statusCode()).isEqualTo(429);
        assertThat(JSON.readTree(blocked.body()).path("error").path("message").asText())
                .contains("conditional");
        assertThat(blocked.headers().firstValue("x-clever-budget-resets-at-ms"))
                .contains(created.path("resets_at_ms").asText());
        call(router, "PUT", item, owner, conditionalBody.put("version", 1).toString(), 400);
        conditionalBody.remove("match");
        var disabled = call(
                router, "PUT", item, owner, conditionalBody.putNull("limit").toString(), 200);
        assertThat(disabled.path("match")).isEqualTo(selector);
        assertThat(disabled.path("limit").isNull()).isTrue();
        call(router, "DELETE", item + "?version=1", owner, "", 409);
        call(router, "DELETE", item + "?version=2", owner, "", 204);
        call(router, "GET", item, owner, "", 404);
    }

    private static void exerciseChatPolicy(
            Router router,
            NettyHttp1TestServer netty,
            LlmRegistry writer,
            LlmRegistry reader,
            String team,
            String other,
            String session,
            String viewerSession,
            String modelId)
            throws Exception {
        String item = "/teams/" + team + "/llm/models/" + modelId + "/chat-policy";
        String change =
                """
                {"version":0,"cache_ttl_seconds":30,"guardrails":{"mode":"enforce","input_messages":"latest_turn","rules":[
                  {"direction":"both","action":"redact","literal":"私密内容","input_messages":"all","case_sensitive":false},
                  {"direction":"output","action":"block","regex":"ref-[0-9]{2}"},
                  {"direction":"both","action":"redact","pii":"china_id_card"},
                  {"direction":"input","action":"redact","regex":"customer=([A-Za-z]+)","capture_group":1}]}}
                """;
        var defaults = call(router, "GET", item, session, "", 200);
        assertThat(defaults.path("version").asLong()).isZero();
        assertThat(defaults.path("cache_ttl_seconds").asInt()).isZero();
        assertThat(defaults.path("cache_backend").asText()).isEqualTo("auto");
        assertThat(defaults.get("guardrails").isNull()).isTrue();
        call(router, "GET", item, null, "", 401);
        call(router, "GET", item, viewerSession, "", 403);
        call(router, "PUT", item, viewerSession, change, 403);
        var issue = JSON.createObjectNode().put("name", "chat-policy-manager").put("team_id", team);
        issue.putArray("permissions").add("llm.manage");
        String policyManager = call(router, "POST", "/tokens", session, issue.toString(), 201)
                .path("access_token")
                .asText();
        assertThat(call(router, "GET", item, policyManager, "", 200)).isEqualTo(defaults);
        call(router, "GET", item.replace(team, other), session, "", 403);
        call(router, "PUT", item.replace(team, other), session, change, 403);
        assertThatThrownBy(() -> reader.chatPolicy(other, modelId)).isInstanceOf(LlmRegistry.Conflict.class);
        String malformed = change.replace("enforce", "invalid-private-literal");
        assertThat(call(router, "PUT", item, session, malformed, 400).toString())
                .doesNotContain("invalid-private-literal", "私密内容");
        call(router, "PUT", item, session, change.replace("latest_turn", "unexpected"), 400);
        call(router, "PUT", item, session, change.replace("china_id_card", "unknown_detector"), 400);
        call(router, "PUT", item, session, change.replace("customer=([A-Za-z]+)", "customer=[A-Za-z]+"), 400);
        assertThat(call(router, "PUT", item, session, change.replace("ref-[0-9]{2}", "(?=private-pattern)"), 400)
                        .toString())
                .doesNotContain("private-pattern");
        call(router, "PUT", item, session, change.replace("30", "604801"), 400);
        call(router, "PUT", item, session, change.replace("30", "0.5"), 400);
        call(
                router,
                "PUT",
                item,
                session,
                change.replace("\"literal\":", "\"literal\":\"duplicate\",\"literal\":"),
                400);
        assertThat(reader.chatPolicy(team, modelId)).isEqualTo(LlmRegistry.ChatPolicy.DISABLED);
        String sharedPolicy =
                change.replace("\"version\":0", "\"version\":0,\"cache_backend\":\"shared\",\"cache_scope\":\"team\"");
        call(router, "PUT", item, session, sharedPolicy.replace("\"shared\"", "\"other\""), 400);
        call(router, "PUT", item, session, sharedPolicy.replace("\"shared\"", "null"), 400);
        call(router, "PUT", item, session, sharedPolicy.replace("\"team\"", "\"tenant\""), 400);
        var response = netty.put(item, policyManager, sharedPolicy.replace("30", "604800"));
        assertThat(response.statusCode()).isEqualTo(200);
        var saved = JSON.readTree(response.body());
        assertThat(saved.path("version").asLong()).isEqualTo(1);
        assertThat(saved.path("cache_ttl_seconds").asInt()).isEqualTo(604800);
        assertThat(saved.path("cache_backend").asText()).isEqualTo("shared");
        assertThat(saved.path("cache_scope").asText()).isEqualTo("team");
        assertThat(saved.at("/guardrails/rules/0/literal").asText()).isEqualTo("私密内容");
        assertThat(saved.at("/guardrails/rules/0/input_messages").asText()).isEqualTo("all");
        assertThat(saved.at("/guardrails/rules/0/case_sensitive").booleanValue())
                .isFalse();
        assertThat(saved.at("/guardrails/rules/1/regex").asText()).isEqualTo("ref-[0-9]{2}");
        assertThat(saved.at("/guardrails/rules/2/pii").asText()).isEqualTo("china_id_card");
        assertThat(saved.at("/guardrails/rules/3/capture_group").intValue()).isOne();
        assertThat(saved.at("/guardrails/input_messages").asText()).isEqualTo("latest_turn");
        var shared = reader.chatPolicy(team, modelId);
        assertThat(shared.cacheTtlSeconds()).isEqualTo(604800);
        assertThat(shared.guardrails()).isEqualTo(LlmChatGuardrails.Policy.parse(saved.path("guardrails")));
        assertThat(shared.cacheBackend()).isEqualTo(LlmRegistry.CacheBackend.SHARED);
        assertThat(shared.cacheScope()).isEqualTo(LlmRegistry.CacheScope.TEAM);
        call(router, "PUT", item, session, sharedPolicy, 409);
        assertThat(call(router, "GET", item, session, "", 200)).isEqualTo(saved);
        var retained =
                call(router, "PUT", item, session, "{\"version\":1,\"guardrails\":null,\"cache_ttl_seconds\":0}", 200);
        assertThat(retained.path("cache_backend").asText()).isEqualTo("shared");
        assertThat(retained.path("cache_scope").asText()).isEqualTo("team");
        assertThat(reader.chatPolicy(team, modelId).cacheBackend()).isEqualTo(LlmRegistry.CacheBackend.SHARED);
        assertThat(reader.chatPolicy(team, modelId).cacheScope()).isEqualTo(LlmRegistry.CacheScope.TEAM);

        var start = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var left = executor.submit(() -> competingChatPolicyWrite(writer, team, modelId, start, 31));
            var right = executor.submit(() -> competingChatPolicyWrite(reader, team, modelId, start, 32));
            assertThat(left.get(10, TimeUnit.SECONDS) ^ right.get(10, TimeUnit.SECONDS))
                    .as("exactly one replica wins a concurrent update with the same version")
                    .isTrue();
        }
        var winner = reader.chatPolicy(team, modelId);
        assertThat(winner.version()).isEqualTo(3);
        assertThat(winner.cacheTtlSeconds()).isIn(31, 32);
        assertThatThrownBy(() -> writer.replaceChatPolicy(team, modelId, new LlmRegistry.ChatPolicy(2, null, 33)))
                .as("retrying the observed stale version cannot overwrite the committed policy")
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThat(reader.chatPolicy(team, modelId)).isEqualTo(winner);
        call(
                router,
                "PUT",
                item,
                session,
                "{\"version\":3,\"guardrails\":null,\"cache_ttl_seconds\":0,\"cache_backend\":\"memory\"}",
                200);
    }

    private static void exerciseExtendedChatPolicy(
            Router router,
            LlmRegistry store,
            DataSource db,
            String team,
            String other,
            String session,
            String modelId,
            String embeddingId,
            String primaryId,
            String providerBase)
            throws Exception {
        String item = "/teams/" + team + "/llm/models/" + modelId + "/chat-policy";
        String endpoint = providerBase + "/analyze";
        String secret = "external-inspector-key";
        String rotated = "rotated-inspector-key";
        String foreignProvider = UUID.randomUUID().toString();
        String foreignModel = UUID.randomUUID().toString();
        store.createProvider(
                new LlmRegistry.Provider(
                        foreignProvider, other, "foreign-encoder", providerBase, "openai", true, true, 0),
                "foreign-fixture-secret");
        store.createModel(new LlmRegistry.Model(
                foreignModel,
                other,
                "foreign-encoder",
                foreignProvider,
                "encoder",
                true,
                0,
                LlmRegistry.Capability.EMBEDDINGS));
        var change = JSON.createObjectNode()
                .put("version", 4)
                .put("cache_ttl_seconds", 30)
                .putNull("guardrails");
        var ext = change.putObject("external_guardrails")
                .put("endpoint", endpoint)
                .put("direction", "both")
                .put("mode", "enforce")
                .put("action", "redact")
                .put("language", "en")
                .put("timeout_ms", 250)
                .put("credential", secret);
        ext.putArray("entities").add("EMAIL_ADDRESS");
        var semantic = change.putObject("semantic_cache")
                .put("embedding_model_id", embeddingId)
                .put("threshold", .98);
        semantic.putNull("include_history");
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("include_history", true);
        semantic.putNull("include_user_role");
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("include_user_role", true);
        call(router, "PUT", item.replace(team, other), session, change.toString(), 403);
        semantic.put("embedding_model_id", foreignModel);
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("embedding_model_id", modelId);
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("embedding_model_id", embeddingId);
        change.put("cache_ttl_seconds", 0);
        call(router, "PUT", item, session, change.toString(), 400);
        change.put("cache_ttl_seconds", 30);
        ext.put("endpoint", endpoint.replace("127.0.0.1", "127.0.0.2"));
        assertThat(call(router, "PUT", item, session, change.toString(), 400).toString())
                .doesNotContain(secret);
        ext.put("endpoint", endpoint).put("credential", "unsafe secret with spaces");
        assertThat(call(router, "PUT", item, session, change.toString(), 400).toString())
                .doesNotContain("unsafe secret with spaces");
        ext.put("credential", secret).put("input_messages", "latest");
        assertThat(call(router, "PUT", item, session, change.toString(), 400).toString())
                .doesNotContain(secret);
        assertThat(store.chatPolicy(team, modelId).externalGuardrails()).isNull();
        ext.put("input_messages", "latest_turn");
        var saved = call(router, "PUT", item, session, change.toString(), 200);
        assertThat(saved.path("version").asLong()).isEqualTo(5);
        assertThat(saved.at("/external_guardrails/has_credential").asBoolean()).isTrue();
        assertThat(saved.at("/external_guardrails/input_messages").asText()).isEqualTo("latest_turn");
        assertThat(store.chatPolicy(team, modelId)
                        .externalGuardrails()
                        .toJson()
                        .path("input_messages")
                        .asText())
                .isEqualTo("latest_turn");
        assertThat(saved.at("/external_guardrails/credential").isMissingNode()).isTrue();
        assertThat(saved.toString()).doesNotContain(secret);
        assertThat(saved.path("semantic_cache")).isEqualTo(semantic);
        assertThat(store.chatPolicy(team, modelId).semanticCache().includeHistory())
                .isTrue();
        assertThat(call(router, "GET", item, session, "", 200)).isEqualTo(saved);
        assertThat(store.chatPolicy(team, modelId).inspectorCredential()).isEqualTo(secret);
        assertThat(store.chatPolicy(team, modelId).toString()).doesNotContain(secret);
        assertInspectorStorage(db, modelId, secret);

        // The #265 client payload may still update the local policy without clearing either extension.
        var retained =
                call(router, "PUT", item, session, "{\"version\":5,\"guardrails\":null,\"cache_ttl_seconds\":60}", 200);
        assertThat(retained.path("external_guardrails")).isEqualTo(saved.path("external_guardrails"));
        assertThat(retained.path("semantic_cache")).isEqualTo(saved.path("semantic_cache"));
        assertThat(store.chatPolicy(team, modelId).inspectorCredential()).isEqualTo(secret);

        change.put("version", 6);
        ext.put("endpoint", providerBase + "/new/analyze").remove("credential");
        call(router, "PUT", item, session, change.toString(), 400);
        ext.put("credential", rotated);
        change.put("version", 5);
        call(router, "PUT", item, session, change.toString(), 409);
        change.put("version", 6);
        assertThat(call(router, "PUT", item, session, change.toString(), 200).toString())
                .doesNotContain(rotated);
        assertThat(store.chatPolicy(team, modelId).inspectorCredential()).isEqualTo(rotated);
        assertInspectorStorage(db, modelId, rotated);

        change.put("version", 7);
        ext.put("endpoint", endpoint).putNull("credential");
        var cleared = call(router, "PUT", item, session, change.toString(), 200);
        assertThat(cleared.at("/external_guardrails/has_credential").asBoolean())
                .isFalse();
        assertThat(store.chatPolicy(team, modelId).inspectorCredential()).isNull();
        assertInspectorStorage(db, modelId, null);
        var disabled = call(
                router,
                "PUT",
                item,
                session,
                "{\"version\":8,\"guardrails\":null,\"cache_ttl_seconds\":0,\"external_guardrails\":null}",
                200);
        assertThat(disabled.has("external_guardrails")).isFalse();
        assertThat(disabled.has("semantic_cache")).isFalse();
        assertThat(store.chatPolicy(team, modelId))
                .isEqualTo(new LlmRegistry.ChatPolicy(
                        9, null, 0, null, null, null, null, null, null, LlmRegistry.CacheBackend.MEMORY));
        exerciseRoutingChatPolicy(
                router, store, team, other, session, embeddingId, foreignModel, primaryId, providerBase);
    }

    private static void exerciseRoutingChatPolicy(
            Router router,
            LlmRegistry replica,
            String team,
            String other,
            String session,
            String embeddingId,
            String foreignEmbeddingId,
            String primaryId,
            String providerBase)
            throws Exception {
        String modelId = UUID.randomUUID().toString();
        String panelId = UUID.randomUUID().toString();
        String judgeId = UUID.randomUUID().toString();
        for (var providerId : List.of(panelId, judgeId)) {
            replica.createProvider(
                    new LlmRegistry.Provider(providerId, team, providerId, providerBase, "openai", true, true, 0),
                    "routing-fixture-secret");
        }
        replica.createModel(new LlmRegistry.Model(modelId, team, "routed-chat", primaryId, "primary", true, 0));
        String alias = "/teams/" + team + "/llm/models/" + modelId;
        String item = alias + "/chat-policy";
        var semantic = JSON.createObjectNode()
                .put("embedding_model_id", embeddingId)
                .put("threshold", .8)
                .put("default_provider_id", primaryId)
                .put("failure_mode", "default");
        var example =
                semantic.putArray("examples").addObject().put("text", "问一个测试问题").put("provider_id", panelId);
        var change = JSON.createObjectNode()
                .put("version", 0)
                .put("cache_ttl_seconds", 60)
                .putNull("guardrails");
        change.set("semantic_routing", semantic);
        var baseline = call(router, "GET", item, session, "", 200);
        assertThat(baseline.has("semantic_routing")).isFalse();
        assertThat(baseline.has("ensemble")).isFalse();
        call(router, "PUT", item.replace(team, other), session, change.toString(), 403);
        call(router, "PUT", item, session, change.toString(), 400);

        replica.replaceFallbacks(
                team,
                modelId,
                new LlmRegistry.Fallbacks(
                        0,
                        List.of(new LlmRegistry.Target(panelId, "panel"), new LlmRegistry.Target(judgeId, "judge"))));
        semantic.put("embedding_model_id", foreignEmbeddingId);
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("embedding_model_id", modelId);
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("embedding_model_id", embeddingId.toUpperCase(Locale.ROOT));
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("embedding_model_id", embeddingId);
        semantic.put("default_provider_id", primaryId.toUpperCase(Locale.ROOT));
        call(router, "PUT", item, session, change.toString(), 400);
        semantic.put("default_provider_id", primaryId);
        example.put("provider_id", UUID.randomUUID().toString());
        call(router, "PUT", item, session, change.toString(), 400);
        example.put("provider_id", panelId);

        var ensemble = JSON.createObjectNode().put("judge_provider_id", judgeId).put("min_successful", 2);
        ensemble.putArray("panel_provider_ids").add(primaryId).add(panelId);
        change.set("ensemble", ensemble);
        call(router, "PUT", item, session, change.toString(), 400);
        assertThat(replica.chatPolicy(team, modelId)).isEqualTo(LlmRegistry.ChatPolicy.DISABLED);
        change.remove("ensemble");
        var affinity =
                semantic.putObject("session_affinity").put("enabled", true).put("ttl_seconds", 59);
        call(router, "PUT", item, session, change.toString(), 400);
        assertThat(replica.chatPolicy(team, modelId)).isEqualTo(LlmRegistry.ChatPolicy.DISABLED);
        affinity.put("ttl_seconds", 60);
        example.putNull("threshold");
        call(router, "PUT", item, session, change.toString(), 400);
        assertThat(replica.chatPolicy(team, modelId)).isEqualTo(LlmRegistry.ChatPolicy.DISABLED);
        example.put("threshold", 0.91);
        var routed = call(router, "PUT", item, session, change.toString(), 200);
        assertThat(routed.path("semantic_routing")).isEqualTo(semantic);
        assertThat(replica.chatPolicy(team, modelId).semanticRouting())
                .isEqualTo(LlmSemanticRouting.Settings.parse(semantic));
        assertThat(call(router, "GET", item, session, "", 200)).isEqualTo(routed);

        var legacy = JSON.createObjectNode()
                .put("version", 1)
                .put("cache_ttl_seconds", 30)
                .putNull("guardrails");
        var retained = call(router, "PUT", item, session, legacy.toString(), 200);
        assertThat(retained.path("semantic_routing")).isEqualTo(semantic);
        call(router, "PUT", item, session, legacy.toString(), 409);
        legacy.put("version", 2).putNull("semantic_routing");
        legacy.set("ensemble", ensemble);
        ensemble.put("judge_provider_id", UUID.randomUUID().toString());
        call(router, "PUT", item, session, legacy.toString(), 400);
        ensemble.put("judge_provider_id", judgeId).put("min_successful", 3);
        call(router, "PUT", item, session, legacy.toString(), 400);
        ensemble.put("min_successful", 2);
        ensemble.put("stream_judge", 1);
        call(router, "PUT", item, session, legacy.toString(), 400);
        assertThat(replica.chatPolicy(team, modelId).version()).isEqualTo(2);
        ensemble.put("stream_judge", true);
        ensemble.putNull("aggregate_usage");
        call(router, "PUT", item, session, legacy.toString(), 400);
        assertThat(replica.chatPolicy(team, modelId).version()).isEqualTo(2);
        ensemble.put("aggregate_usage", true);
        var combined = call(router, "PUT", item, session, legacy.toString(), 200);
        assertThat(combined.has("semantic_routing")).isFalse();
        assertThat(combined.path("ensemble")).isEqualTo(ensemble);
        var settings = LlmChatEnsemble.Settings.parse(ensemble);
        assertThat(replica.chatPolicy(team, modelId).ensemble()).isEqualTo(settings);

        var validatedAlias = replica.model(team, modelId).orElseThrow();
        replica.replaceFallbacks(
                team, modelId, new LlmRegistry.Fallbacks(1, List.of(new LlmRegistry.Target(panelId, "panel"))));
        assertThatThrownBy(() -> replica.replaceChatPolicy(
                        validatedAlias, new LlmRegistry.ChatPolicy(3, null, 30, null, null, null, null, settings)))
                .isInstanceOf(LlmRegistry.Conflict.class);
        legacy.put("version", 3);
        call(router, "PUT", item, session, legacy.toString(), 400);
        legacy.remove(List.of("semantic_routing", "ensemble"));
        assertThat(call(router, "PUT", item, session, legacy.toString(), 200).path("ensemble"))
                .isEqualTo(ensemble);
        legacy.put("version", 4).putNull("ensemble");
        var cleared = call(router, "PUT", item, session, legacy.toString(), 200);
        assertThat(cleared.has("ensemble")).isFalse();
        assertThat(replica.chatPolicy(team, modelId)).isEqualTo(new LlmRegistry.ChatPolicy(5, null, 30));
        replica.deleteModel(team, modelId, 2);
        for (var providerId : List.of(panelId, judgeId)) replica.deleteProvider(team, providerId, 0);
    }

    private static void assertInspectorStorage(DataSource db, String modelId, String secret) throws Exception {
        try (var connection = db.getConnection();
                var query = connection.prepareStatement(
                        """
                    SELECT chat_external_guardrails,chat_inspector_secret_enc FROM clever_llm_model WHERE id=?
                    """)) {
            query.setString(1, modelId);
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                if (secret == null) assertThat(rows.getString(2)).isNull();
                else {
                    assertThat(rows.getString(1)).doesNotContain(secret, "credential");
                    assertThat(rows.getString(2)).startsWith("v2:").doesNotContain(secret);
                }
            }
        }
    }

    private static boolean competingChatPolicyWrite(
            LlmRegistry store, String team, String modelId, CyclicBarrier start, int ttl) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            store.replaceChatPolicy(team, modelId, new LlmRegistry.ChatPolicy(2, null, ttl));
            return true;
        } catch (LlmRegistry.Conflict expected) {
            return false;
        }
    }

    private static void exercisePromptCache(
            Router router,
            LlmRegistry reader,
            String team,
            String session,
            String providers,
            String models,
            String base,
            String suffix)
            throws Exception {
        var providerPayload = JSON.createObjectNode()
                .put("name", "claude-" + suffix)
                .put("base_url", base)
                .put("secret", "fixture-anthropic")
                .put("adapter", "anthropic");
        String provider = call(router, "POST", providers, session, providerPayload.toString(), 201)
                .path("id")
                .asText();
        var payload = JSON.createObjectNode()
                .put("name", "claude-cache")
                .put("provider_id", provider)
                .put("provider_model", "claude-fixture");
        var cache = payload.putObject("anthropic_prompt_cache").put("ttl", "1h").put("max_breakpoints", 3);
        call(router, "POST", models, session, payload.toString(), 400);
        cache.put("max_breakpoints", 1);
        payload.put("provider_model", "other");
        call(router, "POST", models, session, payload.toString(), 400);
        payload.put("provider_model", "claude-fixture");
        var created = call(router, "POST", models, session, payload.toString(), 201);
        String model = created.path("id").asText();
        assertThat(created.path("anthropic_prompt_cache")).isEqualTo(cache);
        assertThat(reader.model(team, model).orElseThrow().anthropicPromptCache())
                .isEqualTo(new AnthropicPromptCache("1h", 1));
        AnthropicPromptCache active = reader.dispatchCurrent(
                reader.resolve(team, "claude-cache"),
                POLICY,
                (entry, adapter, endpoint, secret) -> entry.anthropicPromptCache());
        assertThat(active).isEqualTo(new AnthropicPromptCache("1h", 1));
        String item = models + "/" + model;
        call(router, "PUT", item, session, "{\"version\":0}", 200);
        call(router, "PUT", item, session, "{\"version\":0,\"anthropic_prompt_cache\":null}", 409);
        assertThat(reader.model(team, model).orElseThrow().anthropicPromptCache())
                .isNotNull();
        assertThat(call(router, "PUT", item, session, "{\"version\":1,\"anthropic_prompt_cache\":null}", 200)
                        .has("anthropic_prompt_cache"))
                .isFalse();
        assertThat(reader.model(team, model).orElseThrow().anthropicPromptCache())
                .isNull();
    }

    private static void exerciseNativeCloud(
            Router router, HikariDataSource db, LlmRegistry replica, String base, String team, String session)
            throws Exception {
        String providers = "/teams/" + team + "/llm/providers";
        String models = "/teams/" + team + "/llm/models";
        String azureEndpoint =
                URI.create(base).resolve("/?api-version=2025-01-01-preview").toString();
        var azure = JSON.createObjectNode()
                .put("name", "native-azure")
                .put("adapter", "azure-openai")
                .put("base_url", azureEndpoint)
                .put("secret", "azure-fixture");
        var azureId = call(router, "POST", providers, session, azure.toString(), 201)
                .path("id")
                .asText();
        var responses = JSON.createObjectNode()
                .put("name", "native-azure-responses")
                .put("provider_id", azureId)
                .put("provider_model", "test-deployment")
                .put("capability", "responses_state");
        call(router, "POST", models, session, responses.toString(), 400);
        call(
                router,
                "POST",
                models,
                session,
                responses.put("capability", "responses").toString(),
                201);
        var azureRoute = replica.resolve(team, "native-azure-responses");
        assertThat(azureRoute.capability()).isEqualTo(LlmRegistry.Capability.RESPONSES);
        assertThat(azureRoute.adapter()).isEqualTo("azure-openai");
        var deployment = replica.dispatchCurrent(azureRoute, POLICY, (entry, adapter, endpoint, secret) -> {
            assertThat(endpoint).isEqualTo(URI.create(azureEndpoint));
            assertThat(secret).isEqualTo("azure-fixture");
            return entry.providerModel();
        });
        assertThat(deployment).isEqualTo("test-deployment");

        var keyGenerator = KeyPairGenerator.getInstance("RSA");
        keyGenerator.initialize(2048);
        byte[] privateKey = keyGenerator.generateKeyPair().getPrivate().getEncoded();
        var vertex = JSON.createObjectNode()
                .put("type", "service_account")
                .put("client_email", "fixture@example-cloud.iam.gserviceaccount.com")
                .put(
                        "private_key",
                        "-----BEGIN PRIVATE KEY-----\n"
                                + Base64.getEncoder().encodeToString(privateKey)
                                + "\n-----END PRIVATE KEY-----");
        String vertexEndpoint = URI.create(base)
                .resolve("/v1/projects/example-cloud/locations/us-central1")
                .toString();
        var google = JSON.createObjectNode()
                .put("name", "native-vertex")
                .put("adapter", "vertex")
                .put("base_url", vertexEndpoint);
        // A loopback fixture must also use its own OAuth endpoint.
        call(
                router,
                "POST",
                providers,
                session,
                google.put("secret", vertex.toString()).toString(),
                400);
        String vertexSecret = vertex.put(
                        "token_uri", URI.create(base).resolve("/token").toString())
                .toString();
        var vertexProvider = call(
                router,
                "POST",
                providers,
                session,
                google.put("secret", vertexSecret).toString(),
                201);
        assertThat(vertexProvider.has("secret")).isFalse();
        String vertexId = vertexProvider.path("id").asText();
        assertThat(ciphertext(db, vertexId)).isNotEqualTo(vertexSecret);

        var credential = JSON.createObjectNode()
                .put("region", "us-east-1")
                .put("access_key_id", "ASIA" + "A".repeat(16))
                .put("secret_access_key", "B".repeat(40))
                .put("session_token", "session-fixture");
        var aws = JSON.createObjectNode()
                .put("name", "native-aws")
                .put("adapter", "bedrock")
                .put("base_url", "https://bedrock-runtime.us-west-2.amazonaws.com")
                .put("secret", credential.toString());
        call(router, "POST", providers, session, aws.toString(), 400);
        String bedrockSecret = credential.toString();
        var awsProvider = call(
                router,
                "POST",
                providers,
                session,
                aws.put("base_url", base + "/bedrock").toString(),
                201);
        assertThat(awsProvider.has("secret")).isFalse();
        String awsId = awsProvider.path("id").asText();
        assertThat(ciphertext(db, awsId)).isNotEqualTo(bedrockSecret);

        var input = JSON.createObjectNode()
                .put("capability", "embeddings")
                .put("name", "native-embeddings")
                .put("provider_id", awsId)
                .put("provider_model", "amazon.unsupported-embed");
        call(router, "POST", models, session, input.toString(), 400);
        var model = call(
                router,
                "POST",
                models,
                session,
                input.put("provider_model", "amazon.titan-embed-text-v2:0").toString(),
                201);
        var route = replica.resolve(team, "native-embeddings");
        assertThat(route.adapter()).isEqualTo("bedrock");
        assertThat(route.capability()).isEqualTo(LlmRegistry.Capability.EMBEDDINGS);
        var requestModel = replica.dispatchCurrent(route, POLICY, (entry, adapter, endpoint, secret) -> {
            assertThat(endpoint).isEqualTo(URI.create(base + "/bedrock"));
            assertThat(secret).isEqualTo(bedrockSecret);
            return entry.providerModel();
        });
        assertThat(requestModel).isEqualTo("amazon.titan-embed-text-v2:0");
        String fallback = models + "/" + model.path("id").asText() + "/fallbacks";
        var fallbacks = JSON.createObjectNode().put("version", 0);
        var target = fallbacks
                .putArray("targets")
                .addObject()
                .put("provider_id", vertexId)
                .put("provider_model", "gemini-2.5-flash");
        call(router, "PUT", fallback, session, fallbacks.toString(), 400);
        target.put("provider_model", "text-embedding-005").put("retries", 4);
        fallbacks.put("strategy", "consistent_hash").put("primary_retries", 0);
        fallbacks.putArray("hash_on").addObject().put("type", "api_key");
        call(router, "PUT", fallback, session, fallbacks.toString(), 200);
        String id = model.path("id").asText();
        var saved = replica.fallbacks(team, id);
        assertThat(saved.targets()).extracting(LlmRegistry.Target::providerId).containsExactly(vertexId);
        var sources = List.of(new LlmRoutingOptions.Source("api_key", null));
        assertThat(saved.routingOptions()).isEqualTo(new LlmRoutingOptions(sources, 0, Map.of(vertexId, 4)));

        // The legacy Java update replaces only targets. Keep overrides by provider, then forget a removed one.
        var updated = new LlmRegistry.Target(vertexId, "text-embedding-005", 3);
        replica.replaceFallbacks(team, id, saved.version(), List.of(updated));
        var retained = call(router, "GET", fallback, session, "", 200);
        assertThat(retained.get("hash_on")).isEqualTo(fallbacks.get("hash_on"));
        assertThat(retained.path("primary_retries").asInt(-1)).isZero();
        assertThat(retained.at("/targets/0/retries").asInt(-1)).isEqualTo(4);
        assertThat(retained.at("/targets/0/weight").asInt(-1)).isEqualTo(3);
        replica.replaceFallbacks(team, id, saved.version() + 1, List.of());
        replica.replaceFallbacks(team, id, saved.version() + 2, List.of(updated));
        assertThat(replica.fallbacks(team, id).routingOptions()).isEqualTo(new LlmRoutingOptions(sources, 0, Map.of()));
        exerciseDecisionProviders(router, db, replica, base, team, session);
    }

    private static void exerciseDecisionProviders(
            Router router, HikariDataSource db, LlmRegistry replica, String base, String team, String session)
            throws Exception {
        String providers = "/teams/" + team + "/llm/providers";
        String models = "/teams/" + team + "/llm/models";
        for (String adapter : List.of("typesafe", "openrouter", "azure-openai")) {
            String alias = "judge-" + adapter;
            String secret = "decision-test-" + adapter;
            var root = URI.create(base).resolve("/");
            var endpoint = root.resolve(
                    switch (adapter) {
                        case "typesafe" -> "/v1/systemone";
                        case "openrouter" -> "/api/v1";
                        default -> "/";
                    });
            var settings = JSON.createObjectNode()
                    .put("name", alias)
                    .put("adapter", adapter)
                    .put("base_url", endpoint.toString())
                    .put("secret", secret);
            if (adapter.equals("openrouter")) {
                call(
                        router,
                        "POST",
                        providers,
                        session,
                        settings.deepCopy().put("base_url", root + "v1").toString(),
                        400);
                call(
                        router,
                        "POST",
                        providers,
                        session,
                        settings.deepCopy().put("secret", "a,b").toString(),
                        400);
            }
            var provider = call(router, "POST", providers, session, settings.toString(), 201);
            assertThat(provider.toString()).doesNotContain(secret);
            String providerId = provider.path("id").asText();
            assertThat(ciphertext(db, providerId)).isNotEqualTo(secret);
            var model = JSON.createObjectNode()
                    .put("name", alias)
                    .put("provider_id", providerId)
                    .put("provider_model", "jev-judge")
                    .put("capability", "decisions");
            if (!"azure-openai".equals(adapter))
                call(
                        router,
                        "POST",
                        models,
                        session,
                        model.deepCopy().put("capability", "chat").toString(),
                        400);
            call(router, "POST", models, session, model.toString(), 201);
            var route = replica.resolve(team, alias);
            assertThat(route.capability()).isEqualTo(LlmRegistry.Capability.DECISIONS);
            assertThat(route.adapter()).isEqualTo(adapter);
            String deployed = replica.dispatchCurrent(route, POLICY, (entry, wire, target, key) -> {
                assertThat(wire).isEqualTo(adapter);
                assertThat(target).isEqualTo(endpoint);
                assertThat(key).isEqualTo(secret);
                return entry.providerModel();
            });
            assertThat(deployed).isEqualTo("jev-judge");
        }
    }

    private static void exerciseTaggedFallback(
            Router router,
            NettyHttp1TestServer netty,
            LlmUsageStore usage,
            HttpServer upstream,
            String base,
            String team,
            String owner,
            String viewer)
            throws Exception {
        var primaryCalls = new AtomicInteger();
        var backupCalls = new AtomicInteger();
        var primaryAvailable = new java.util.concurrent.atomic.AtomicBoolean();
        var backupFailures = new AtomicInteger();
        upstream.createContext("/tags-a/v1/chat/completions", exchange -> {
            try (exchange) {
                primaryCalls.incrementAndGet();
                if (primaryAvailable.get()) taggedReply(exchange, "premium-answer");
                else exchange.sendResponseHeaders(429, -1);
            }
        });
        upstream.createContext("/tags-b/v1/chat/completions", exchange -> {
            try (exchange) {
                backupCalls.incrementAndGet();
                if (backupFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) exchange.sendResponseHeaders(409, -1);
                else taggedReply(exchange, "default-answer");
            }
        });
        String root = "/teams/" + team + "/llm/";
        String providers = root + "providers";
        String baseHost = base.substring(0, base.length() - 3);
        var primaryInput = JSON.createObjectNode()
                .put("name", "tagged-primary")
                .put("base_url", baseHost + "/tags-a/v1")
                .put("secret", "fixture");
        primaryInput.putObject("tags").put("route", "a");
        call(router, "POST", providers, owner, primaryInput.toString().replace("\"route\"", "\"Route\""), 400);
        call(
                router,
                "POST",
                providers,
                owner,
                primaryInput.toString().replace("\"route\":\"a\"", "\"route\":null"),
                400);
        var primary = call(router, "POST", providers, owner, primaryInput.toString(), 201);
        assertThat(primary.path("tags").path("route").asText()).isEqualTo("a");
        String primaryId = primary.path("id").asText();
        String primaryUrl = providers + "/" + primaryId;
        assertThat(call(router, "PUT", primaryUrl, owner, "{\"version\":0,\"name\":\"tagged kept\"}", 200)
                        .path("tags")
                        .path("route")
                        .asText())
                .isEqualTo("a");
        call(router, "PUT", primaryUrl, owner, "{\"version\":0,\"tags\":{}}", 409);
        call(router, "PUT", primaryUrl, viewer, "{\"version\":1,\"tags\":{}}", 403);

        var backupInput = primaryInput.deepCopy().put("name", "tagged-backup").put("base_url", baseHost + "/tags-b/v1");
        backupInput.putObject("tags").put("route", "b");
        String backupId = call(router, "POST", providers, owner, backupInput.toString(), 201)
                .path("id")
                .asText();
        var alias = JSON.createObjectNode()
                .put("name", "tagged-fallback")
                .put("provider_id", primaryId)
                .put("provider_model", "primary");
        String modelId = call(router, "POST", root + "models", owner, alias.toString(), 201)
                .path("id")
                .asText();
        var fallback = JSON.createObjectNode().put("version", 0);
        fallback.putArray("targets").addObject().put("provider_id", backupId).put("provider_model", "backup");
        call(router, "PUT", root + "models/" + modelId + "/fallbacks", owner, fallback.toString(), 200);
        String token = call(
                        router,
                        "POST",
                        "/tokens",
                        owner,
                        """
                {"name":"tagged-fallback","team_id":"%s","permissions":["llm.invoke"],"allowed_model_ids":["%s"]}
                """
                                .formatted(team, modelId),
                        201)
                .path("access_token")
                .asText();
        usage.spend()
                .replacePricing(
                        backupId,
                        "backup",
                        0,
                        new LlmSpendStore.Price(
                                LlmSpendStore.Currency.USD,
                                java.math.BigDecimal.valueOf(1_000_000),
                                null,
                                java.math.BigDecimal.ZERO,
                                java.math.BigDecimal.ONE));
        String conditional = root + "conditional-budgets";
        var limits = JSON.createObjectNode()
                .put("currency", "USD")
                .put("period", "day")
                .put("limit", "1");
        limits.putObject("match").put("provider_key_tag:route", "b");
        var budget = call(router, "POST", conditional, owner, limits.toString(), 201);
        assertThat(budget.path("match").path("provider_key_tag:route").asText()).isEqualTo("b");
        String budgetUrl = conditional + "/" + budget.path("id").asText();
        String chat =
                """
                {"model":"tagged-fallback","messages":[{"role":"user","content":"hello"}]}
                """;
        assertThat(netty.post("/v1/chat/completions", token, chat).statusCode()).isEqualTo(200);
        assertThat(primaryCalls).hasValue(1);
        assertThat(backupCalls).hasValue(1);
        assertThat(call(router, "GET", budgetUrl, owner, "", 200)
                        .path("estimated")
                        .asText())
                .isEqualTo("1");
        assertThat(netty.post("/v1/chat/completions", token, chat).statusCode()).isEqualTo(429);
        assertThat(primaryCalls).hasValue(2);
        assertThat(backupCalls).hasValue(1);

        call(router, "PUT", providers + "/" + backupId, owner, "{\"version\":0,\"tags\":{}}", 200);
        assertThat(call(router, "GET", budgetUrl, owner, "", 200)
                        .path("estimated")
                        .asText())
                .isEqualTo("1");
        assertThat(netty.post("/v1/chat/completions", token, chat).statusCode()).isEqualTo(200);
        assertThat(backupCalls).hasValue(2);
        assertThat(call(router, "GET", budgetUrl, owner, "", 200)
                        .path("estimated")
                        .asText())
                .isEqualTo("1");

        String fallbackPath = root + "models/" + modelId + "/fallbacks";
        fallback.put("version", 1).put("strategy", "round_robin").put("primary_weight", 100);
        var backupTarget = (ObjectNode) fallback.path("targets").get(0);
        backupTarget.put("priority", 3.5);
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 400);
        backupTarget.put("priority", 3).put("stream_timeout_ms", -1);
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 400);
        backupTarget.put("stream_timeout_ms", 2500);
        fallback.put("primary_timeout_ms", 2.5);
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 400);
        fallback.put("primary_timeout_ms", 3000).put("primary_mid_conversation_system", "preserve");
        backupTarget.put("mid_conversation_system", "as_user");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        var policy = call(router, "GET", fallbackPath, owner, "", 200);
        assertThat(policy.path("primary_mid_conversation_system").asText()).isEqualTo("preserve");
        assertThat(policy.at("/targets/0/mid_conversation_system").asText()).isEqualTo("as_user");
        fallback.remove("primary_mid_conversation_system");
        backupTarget.remove("mid_conversation_system");
        assertThat(policy.path("primary_priority").intValue()).isZero();
        assertThat(policy.path("primary_timeout_ms").intValue()).isEqualTo(3000);
        assertThat(policy.path("targets").get(0).path("priority").intValue()).isEqualTo(3);
        assertThat(policy.path("targets").get(0).path("stream_timeout_ms").intValue())
                .isEqualTo(2500);
        fallback.remove("primary_timeout_ms");
        backupTarget.remove("stream_timeout_ms");
        int primaryBefore = primaryCalls.get();
        for (int request = 0; request < 2; request++)
            assertThat(netty.post("/v1/chat/completions", token, chat).statusCode())
                    .isEqualTo(200);
        assertThat(primaryCalls).hasValue(primaryBefore);
        assertThat(backupCalls).hasValue(4);

        fallback.put("version", 2).putArray("primary_tags").add("premium");
        backupTarget.putArray("tags").add("default");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        policy = call(router, "GET", fallbackPath, owner, "", 200);
        assertThat(policy.path("primary_timeout_ms").intValue()).isEqualTo(3000);
        assertThat(policy.path("primary_mid_conversation_system").asText()).isEqualTo("preserve");
        assertThat(policy.at("/targets/0/mid_conversation_system").asText()).isEqualTo("as_user");
        assertThat(policy.path("targets").get(0).path("stream_timeout_ms").intValue())
                .isEqualTo(2500);
        assertThat(policy.path("primary_tags").get(0).textValue()).isEqualTo("premium");
        assertThat(policy.path("targets").get(0).path("tags").get(0).textValue())
                .isEqualTo("default");
        String path = "/v1/chat/completions";
        assertThat(netty.post(path, token, chat, Map.of("X-AISIX-Routing-Tags", List.of("unknown", "premium")))
                        .statusCode())
                .isEqualTo(429);
        assertThat(primaryCalls).hasValue(primaryBefore + 1);
        assertThat(backupCalls).hasValue(4);
        assertThat(netty.post(path, token, chat, Map.of("X-AISIX-Routing-Tags", List.of("unknown")))
                        .statusCode())
                .isEqualTo(200);
        assertThat(netty.post(path, token, chat).statusCode()).isEqualTo(200);
        assertThat(backupCalls).hasValue(6);

        fallback.put("version", 3);
        backupTarget.putNull("tags");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        assertThat(netty.post(path, token, chat, Map.of("X-AISIX-Routing-Tags", List.of("unknown")))
                        .statusCode())
                .isEqualTo(400);
        assertThat(primaryCalls).hasValue(primaryBefore + 1);
        assertThat(backupCalls).hasValue(6);

        fallback.put("version", 4).put("strategy", "failover").put("primary_timeout_ms", 0);
        backupTarget.put("stream_timeout_ms", 0);
        backupTarget.putArray("tags").add("default");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        policy = call(router, "GET", fallbackPath, owner, "", 200);
        assertThat(policy.has("primary_timeout_ms")).isFalse();
        assertThat(policy.path("targets").get(0).has("stream_timeout_ms")).isFalse();
        call(
                router,
                "PUT",
                root + "models/" + modelId + "/chat-policy",
                owner,
                "{\"version\":0,\"guardrails\":null,\"cache_ttl_seconds\":60}",
                200);
        primaryAvailable.set(true);
        assertThat(netty.post(path, token, chat).body()).contains("default-answer");
        var premium = Map.of("X-AISIX-Routing-Tags", List.of("premium"));
        assertThat(netty.post(path, token, chat, premium).body()).contains("premium-answer");
        var defaultCached = netty.post(path, token, chat);
        assertThat(defaultCached.body()).contains("default-answer");
        assertThat(defaultCached.headers().firstValue("x-clever-cache")).contains("hit");
        var premiumCached = netty.post(path, token, chat, premium);
        assertThat(premiumCached.body()).contains("premium-answer");
        assertThat(premiumCached.headers().firstValue("x-clever-cache")).contains("hit");
        assertThat(primaryCalls).hasValue(primaryBefore + 2);
        assertThat(backupCalls).hasValue(7);

        String purge = root + "models/" + modelId + "/chat-policy/cache/purge";
        call(router, "POST", purge, token, "{\"version\":1}", 403);
        call(router, "POST", purge, owner, "{\"version\":\"1\"}", 400);
        var purged = call(router, "POST", purge, owner, "{\"version\":1}", 200);
        assertThat(purged.path("version").longValue()).isEqualTo(2);
        assertThat(purged.path("cache_ttl_seconds").intValue()).isEqualTo(60);
        call(router, "POST", purge, owner, "{\"version\":1}", 409);
        var refreshed = netty.post(path, token, chat, premium);
        assertThat(refreshed.body()).contains("premium-answer");
        assertThat(refreshed.headers().firstValue("x-clever-cache")).isEmpty();
        assertThat(primaryCalls).hasValue(primaryBefore + 3);
        assertThat(backupCalls).hasValue(7);

        fallback.put("version", 5).putArray("primary_tags");
        fallback.putArray("primary_allowed_cidrs").add("192.0.2.0/24");
        backupTarget.putArray("tags");
        backupTarget.putArray("allowed_cidrs").add("127.0.0.0/8");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        var targetNetworks = call(router, "GET", fallbackPath, owner, "", 200);
        assertThat(targetNetworks.at("/primary_allowed_cidrs/0").textValue()).isEqualTo("192.0.2.0/24");
        assertThat(targetNetworks.at("/targets/0/allowed_cidrs/0").textValue()).isEqualTo("127.0.0.0/8");
        assertThat(netty.post(path, token, chat).body()).contains("default-answer");
        assertThat(primaryCalls).hasValue(primaryBefore + 3);
        assertThat(backupCalls).hasValue(8);

        fallback.put("version", 6).remove("primary_allowed_cidrs");
        backupTarget.putArray("allowed_cidrs").add("198.51.100.0/24");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        var blocked = netty.post(path, token, chat);
        assertThat(blocked.statusCode()).isEqualTo(403);
        assertThat(JSON.readTree(blocked.body()).at("/error/code").textValue()).isEqualTo("ip_restricted");
        assertThat(primaryCalls).hasValue(primaryBefore + 3);
        assertThat(backupCalls).hasValue(8);

        fallback.put("version", 7).putArray("primary_allowed_cidrs");
        backupTarget.putArray("allowed_cidrs");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        var currentNetworks = call(router, "GET", fallbackPath, owner, "", 200);
        assertThat(currentNetworks.has("primary_allowed_cidrs")).isFalse();
        assertThat(currentNetworks.at("/targets/0").has("allowed_cidrs")).isFalse();

        fallback.put("version", 8).put("strategy", "consistent_hash").put("primary_weight", 1);
        backupTarget.put("priority", 0);
        var sources = fallback.putArray("hash_on");
        sources.addObject().put("type", "header").put("name", "x-shard");
        sources.addObject().put("type", "cookie").put("name", "sid");
        sources.addObject().put("type", "api_key");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        assertThat(call(router, "GET", fallbackPath, owner, "", 200).get("hash_on"))
                .isEqualTo(sources);
        int beforeHash = primaryCalls.get() + backupCalls.get();
        for (var duplicate : List.of(Map.of("X-Shard", List.of("a", "b")), Map.of("Cookie", List.of("sid=a; sid=b"))))
            assertThat(netty.post(path, token, chat, duplicate).statusCode()).isEqualTo(400);
        assertThat(primaryCalls.get() + backupCalls.get()).isEqualTo(beforeHash);
        for (var headers : List.of(
                Map.of("X-Shard", List.of("key")),
                Map.of("Cookie", List.of("sid=key")),
                Map.<String, List<String>>of())) {
            var first = netty.post(path, token, chat, headers);
            assertThat(first.statusCode()).isEqualTo(200);
            var second = netty.post(path, token, chat, headers);
            assertThat(JSON.readTree(second.body()).at("/choices/0/message/content"))
                    .isEqualTo(JSON.readTree(first.body()).at("/choices/0/message/content"));
            assertThat(second.headers().firstValue("x-clever-cache")).isEmpty();
        }
        assertThat(primaryCalls.get() + backupCalls.get()).isEqualTo(beforeHash + 6);
        fallback.put("version", 9)
                .put("strategy", "failover")
                .putNull("hash_on")
                .put("primary_retries", 0);
        backupTarget.put("retries", 3);
        fallback.putObject("retry_policy")
                .put("same_target_retries", 1)
                .putArray("retryable_statuses")
                .add(429)
                .add(409);
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 409);
        var savedRetries = call(router, "GET", fallbackPath, owner, "", 200);
        assertThat(savedRetries.has("hash_on")).isFalse();
        assertThat(savedRetries.path("primary_retries").asInt(-1)).isZero();
        assertThat(savedRetries.at("/targets/0/retries").asInt(-1)).isEqualTo(3);
        int a = primaryCalls.get(), b = backupCalls.get();
        primaryAvailable.set(false);
        backupFailures.set(3);
        assertThat(netty.post(path, token, chat).body()).contains("default-answer");
        assertThat(primaryCalls).hasValue(a + 1);
        assertThat(backupCalls).hasValue(b + 4);
        fallback.put("version", 10);
        backupTarget.put("retries", 6);
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 400);
        backupTarget.putNull("retries");
        fallback.putNull("primary_retries");
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        var cleared = call(router, "GET", fallbackPath, owner, "", 200);
        assertThat(cleared.has("primary_retries")).isFalse();
        assertThat(cleared.at("/targets/0").has("retries")).isFalse();

        fallback.put("version", 11).put("primary_retries", 5);
        backupTarget.put("retries", 5);
        call(router, "PUT", fallbackPath, owner, fallback.toString(), 200);
        backupFailures.set(5);
        var exhausted = netty.post(path, token, chat);
        assertThat(exhausted.statusCode()).isEqualTo(502);
        assertThat(primaryCalls).hasValue(a + 7);
        assertThat(backupCalls).hasValue(b + 7);

        var googleProvider = JSON.createObjectNode()
                .put("name", "semantic-google")
                .put("adapter", "google")
                .put("base_url", baseHost + "/v1beta")
                .put("secret", "google-fixture");
        String googleId = call(router, "POST", providers, owner, googleProvider.toString(), 201)
                .path("id")
                .asText();
        var classifier = JSON.createObjectNode()
                .put("name", "gemini-classifier")
                .put("provider_id", googleId)
                .put("provider_model", "gemini-decision-1")
                .put("capability", "semantic_classifier");
        var classifierId = call(router, "POST", root + "models", owner, classifier.toString(), 201)
                .path("id")
                .asText();
        var chatPolicy =
                JSON.createObjectNode().put("version", 2).putNull("guardrails").put("cache_ttl_seconds", 0);
        var semantic = chatPolicy
                .putObject("semantic_routing")
                .put("default_provider_id", primaryId)
                .put("failure_mode", "default");
        var nativeClassifier =
                semantic.putObject("classifier").put("type", "jev").put("model_id", classifierId);
        var classifierRoutes = semantic.putArray("routes");
        classifierRoutes
                .addObject()
                .put("name", "first")
                .put("description", "First route")
                .put("provider_id", primaryId);
        var alternate = classifierRoutes
                .addObject()
                .put("name", "other")
                .put("description", "Second route")
                .put("provider_id", googleId);
        String chatPath = root + "models/" + modelId + "/chat-policy";
        call(router, "PUT", chatPath, owner, chatPolicy.toString(), 400);
        nativeClassifier.put("type", "gemini_decision");
        call(router, "PUT", chatPath, owner, chatPolicy.toString(), 400);
        alternate.put("provider_id", backupId);
        var saved = call(router, "PUT", chatPath, owner, chatPolicy.toString(), 200);
        assertThat(saved.at("/semantic_routing/classifier/type").textValue()).isEqualTo("gemini_decision");
        assertThat(saved.at("/semantic_routing/classifier/timeout_ms").intValue())
                .isEqualTo(3000);
        assertThat(call(router, "GET", chatPath, owner, "", 200).path("semantic_routing"))
                .isEqualTo(saved.path("semantic_routing"));
    }

    private static void taggedReply(HttpExchange exchange, String answer) throws IOException {
        byte[] reply =
                """
                {"id":"tagged","object":"chat.completion","created":1,"model":"internal",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1,"completion_tokens":0,"total_tokens":1}}
                """
                        .formatted(answer)
                        .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, reply.length);
        exchange.getResponseBody().write(reply);
    }

    private static void exerciseChatAudio(
            Router router,
            NettyHttp1TestServer netty,
            LlmRegistry replica,
            LlmUsageStore usage,
            HttpServer upstream,
            AtomicInteger otherRequests,
            String base,
            String team,
            String session)
            throws Exception {
        int unrelated = otherRequests.get();
        var requests = new java.util.concurrent.ConcurrentLinkedQueue<JsonNode>();
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
                byte[] body =
                        """
                        {"id":"audio","object":"chat.completion","created":1,"model":"internal",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"decoded"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.createContext("/openai/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
                byte[] body =
                        """
                        data: {"id":"audio","object":"chat.completion.chunk","created":1,"model":"internal","choices":[{"index":0,"delta":{"content":"decoded"},"finish_reason":"stop"}]}

                        data: {"id":"audio","object":"chat.completion.chunk","created":1,"model":"internal","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}

                        data: [DONE]

                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        String providers = "/teams/" + team + "/llm/providers";
        String models = "/teams/" + team + "/llm/models";
        var provider = JSON.createObjectNode().put("base_url", base).put("secret", "test-only");
        String openai = call(
                        router,
                        "POST",
                        providers,
                        session,
                        provider.put("name", "audio-openai").toString(),
                        201)
                .path("id")
                .asText();
        String anthropic = call(
                        router,
                        "POST",
                        providers,
                        session,
                        provider.put("name", "audio-anthropic")
                                .put("adapter", "anthropic")
                                .toString(),
                        201)
                .path("id")
                .asText();
        String azure = call(
                        router,
                        "POST",
                        providers,
                        session,
                        provider.put("name", "audio-azure")
                                .put("adapter", "azure-openai")
                                .put(
                                        "base_url",
                                        URI.create(base)
                                                .resolve("/?api-version=v1")
                                                .toString())
                                .toString(),
                        201)
                .path("id")
                .asText();
        var output = JSON.createObjectNode()
                .put("capability", "chat_audio_output")
                .put("provider_model", "internal")
                .put("name", "audio-output");
        call(
                router,
                "POST",
                models,
                session,
                output.put("provider_id", anthropic).toString(),
                400);
        var outputCreated =
                netty.post(models, session, output.put("provider_id", openai).toString());
        assertThat(outputCreated.statusCode()).isEqualTo(201);
        var outputAlias = JSON.readTree(outputCreated.body());
        assertThat(outputAlias.path("capability").asText()).isEqualTo("chat_audio_output");
        call(router, "GET", models + "/" + outputAlias.path("id").asText() + "/chat-policy", session, "", 200);
        assertThat(replica.resolve(team, "audio-output").capability())
                .isEqualTo(LlmRegistry.Capability.CHAT_AUDIO_OUTPUT);
        call(
                router,
                "POST",
                models,
                session,
                output.put("name", "azure-output").put("provider_id", azure).toString(),
                201);
        assertThat(replica.resolve(team, "azure-output").capability())
                .isEqualTo(LlmRegistry.Capability.CHAT_AUDIO_OUTPUT);

        var model =
                JSON.createObjectNode().put("capability", "chat_audio_input").put("provider_model", "internal");
        call(
                router,
                "POST",
                models,
                session,
                model.put("name", "audio-invalid").put("provider_id", anthropic).toString(),
                400);
        String audio = call(
                        router,
                        "POST",
                        models,
                        session,
                        model.put("name", "audio").put("provider_id", openai).toString(),
                        201)
                .path("id")
                .asText();
        String audioAzure = call(
                        router,
                        "POST",
                        models,
                        session,
                        model.put("name", "azure").put("provider_id", azure).toString(),
                        201)
                .path("id")
                .asText();
        String text = call(
                        router,
                        "POST",
                        models,
                        session,
                        model.put("name", "plain")
                                .put("provider_id", openai)
                                .put("capability", "chat")
                                .toString(),
                        201)
                .path("id")
                .asText();
        var fallback = JSON.createObjectNode().put("version", 0);
        fallback.putArray("targets").addObject().put("provider_id", anthropic).put("provider_model", "internal");
        call(router, "PUT", models + "/" + audio + "/fallbacks", session, fallback.toString(), 400);
        assertThat(replica.resolve(team, "audio").capability()).isEqualTo(LlmRegistry.Capability.CHAT_AUDIO_INPUT);
        assertThat(replica.resolve(team, "azure").adapter()).isEqualTo("azure-openai");
        var token = JSON.createObjectNode().put("name", "audio-caller").put("team_id", team);
        token.putArray("permissions").add("llm.invoke");
        token.putArray("allowed_model_ids").add(audio).add(audioAzure).add(text);
        var issued = call(router, "POST", "/tokens", session, token.toString(), 201);
        String bearer = issued.path("access_token").asText();
        String chat = "/v1/chat/completions";
        var audioRequest = (tools.jackson.databind.node.ObjectNode)
                JSON.readTree(
                        """
                {"model":"audio","modalities":["text"],"messages":[{"role":"user","content":[
                    {"type":"text","text":"before"},
                    {"type":"input_audio","input_audio":{"data":"AAEC/w==","format":"wav"}},
                    {"type":"text","text":"later"}]}]}
                """);
        var buffered = netty.post(chat, bearer, audioRequest.toString());
        assertThat(buffered.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(buffered.body()).path("model").asText()).isEqualTo("audio");
        assertThat(requests.remove()).isEqualTo(audioRequest.deepCopy().put("model", "internal"));
        var streaming = audioRequest.deepCopy().put("model", "azure").put("stream", true);
        streaming.putObject("stream_options").put("include_usage", true);
        ((tools.jackson.databind.node.ObjectNode) streaming.at("/messages/0/content/1/input_audio"))
                .put("format", "mp3");
        var sse = netty.post(chat, bearer, streaming.toString());
        assertThat(sse.statusCode()).isEqualTo(200);
        assertThat(sse.body()).contains("decoded", "\"model\":\"azure\"", "\"total_tokens\":4", "data: [DONE]");
        assertThat(requests.remove()).isEqualTo(streaming.deepCopy().put("model", "internal"));
        String textRequest =
                """
                {"model":"audio","messages":[{"role":"user","content":"text only"}]}
                """;
        assertThat(netty.post(chat, bearer, textRequest).statusCode()).isEqualTo(200);
        assertThat(requests.remove().at("/messages/0/content").asText()).isEqualTo("text only");

        String input = audioRequest.toString();
        assertThat(netty.post(chat, bearer, input.replace("\"model\":\"audio\"", "\"model\":\"plain\""))
                        .statusCode())
                .isEqualTo(400);
        assertThat(netty.post(chat, bearer, input.replace("AAEC/w==", "AA_A")).statusCode())
                .isEqualTo(400);
        assertThat(netty.post(chat, bearer, input.replace("\"wav\"", "\"flac\""))
                        .statusCode())
                .isEqualTo(400);
        assertThat(netty.post(chat, bearer, input.replace("\"user\"", "\"assistant\""))
                        .statusCode())
                .isEqualTo(400);
        assertThat(netty.post(chat, bearer, input.replace("[\"text\"]", "[\"audio\"]"))
                        .statusCode())
                .isEqualTo(400);
        assertThat(netty.post(chat, bearer, input.replace("AAEC/w==", "A".repeat(CHAT_LIMIT)))
                        .statusCode())
                .isEqualTo(413);
        call(router, "PUT", models + "/" + audio, session, "{\"version\":0,\"capability\":\"chat\"}", 200);
        assertThat(netty.post(chat, bearer, input).statusCode()).isEqualTo(400);
        assertThat(requests).isEmpty();
        assertThat(otherRequests.get()).isEqualTo(unrelated);
        var aggregate = usage.aggregate(team, issued.at("/token/id").asText(), null);
        assertThat(aggregate.attempts()).isEqualTo(3);
        assertThat(aggregate.reported()).isEqualTo(3);
        assertThat(aggregate.total()).isEqualByComparingTo("12");
    }

    private static void exerciseCatalog(
            Router router,
            LlmRegistry replica,
            AuthService auth,
            HikariDataSource db,
            HttpClient client,
            AtomicReference<String> received,
            AtomicInteger sent,
            String team,
            String other,
            String teamSession,
            String admin,
            String base,
            String suffix,
            String first,
            String next)
            throws Exception {
        String providers = "/llm/providers";
        String models = "/llm/models";
        String name = "catalog-" + suffix;
        String payload = JSON.createObjectNode()
                .put("name", name)
                .put("base_url", base)
                .put("secret", first)
                .toString();
        call(router, "GET", providers, null, "", 401);
        call(router, "GET", providers, teamSession, "", 403);
        call(router, "POST", providers, teamSession, payload, 403);
        call(router, "GET", "/teams/%40platform/llm/providers", teamSession, "", 403);
        var provider = call(router, "POST", providers, admin, payload, 201);
        String providerId = provider.get("id").asText();
        assertThat(provider.get("team_id").isNull()).isTrue();
        assertThat(provider.toString()).doesNotContain(first);
        assertThat(ciphertext(db, providerId)).isNotBlank().doesNotContain(first);
        String catalogId = call(
                        router,
                        "POST",
                        models,
                        admin,
                        JSON.createObjectNode()
                                .put("name", name)
                                .put("provider_id", providerId)
                                .put("provider_model", "native")
                                .toString(),
                        201)
                .get("id")
                .asText();
        String backupId = call(
                        router,
                        "POST",
                        providers,
                        admin,
                        JSON.createObjectNode()
                                .put("name", name + "-backup")
                                .put("base_url", base)
                                .put("secret", first)
                                .toString(),
                        201)
                .get("id")
                .asText();
        var retry = new LlmRetryPolicy(1, 1, 50, java.util.Set.of(429, 503), 2000);
        var policy = JSON.createObjectNode().put("version", 0);
        policy.set("retry_policy", retry.toJson());
        policy.set("health_policy", LlmHealthPolicy.DEFAULT.toJson());
        policy.putArray("targets").addObject().put("provider_id", backupId).put("provider_model", "backup-native");
        call(
                router,
                "PUT",
                models + "/" + catalogId + "/fallbacks",
                admin,
                """
                {"version":0,"targets":[],"health_policy":{"background_check":{}}}
                """,
                400);
        call(router, "PUT", models + "/" + catalogId + "/fallbacks", admin, policy.toString(), 200);

        var invalidToken = JSON.createObjectNode().put("name", name).put("team_id", LlmRegistry.PLATFORM);
        invalidToken.putArray("permissions").add("llm.invoke");
        invalidToken.putArray("allowed_model_ids").add(catalogId);
        call(router, "POST", "/tokens", admin, invalidToken.toString(), 400);
        invalidToken.put("team_id", team);
        call(router, "POST", "/tokens", teamSession, invalidToken.toString(), 400);

        String grants = models + "/" + catalogId + "/teams";
        String teamGrant = grants + "/" + team;
        String otherGrant = grants + "/" + other;
        call(router, "PUT", teamGrant, teamSession, "{}", 403);
        assertThat(replica.models(team, "", 100)).isEmpty();
        var foreign =
                JSON.createObjectNode().put("name", "budget-caller-" + suffix).put("team_id", other);
        foreign.putArray("permissions").add("llm.invoke");
        String foreignCaller = call(router, "POST", "/tokens", admin, foreign.toString(), 201)
                .path("token")
                .path("id")
                .asText();
        String callerBudget = "/teams/" + team + "/llm/budgets/caller/" + foreignCaller;
        call(router, "GET", callerBudget, teamSession, "", 404);
        call(router, "GET", callerBudget.replace(team, other), admin, "", 200);
        String providerBudget = "/teams/" + team + "/llm/budgets/provider/" + providerId;
        String backupBudget = "/teams/" + team + "/llm/budgets/provider/" + backupId;
        call(router, "GET", providerBudget, teamSession, "", 404);
        call(router, "PUT", teamGrant, admin, "{}", 204);
        call(router, "GET", providerBudget, teamSession, "", 200);
        call(router, "GET", backupBudget, teamSession, "", 200);
        call(router, "PUT", otherGrant, admin, "{}", 204);
        call(router, "PUT", teamGrant, admin, "{}", 409);
        assertThat(call(router, "GET", grants, admin, "", 200).get("items").size())
                .isEqualTo(2);
        var grant = replica.models(team, "", 100).getFirst();
        assertThat(grant.id())
                .isNotEqualTo(catalogId)
                .isNotEqualTo(replica.models(other, "", 100).getFirst().id());
        assertThat(grant.catalogModelId()).isEqualTo(catalogId);
        String catalogPolicy = models + "/" + catalogId + "/chat-policy";
        String teamPolicy = "/teams/" + team + "/llm/models/" + grant.id() + "/chat-policy";
        call(router, "GET", catalogPolicy, teamSession, "", 403);
        call(router, "PUT", catalogPolicy, admin, "{\"version\":0,\"guardrails\":null,\"cache_ttl_seconds\":15}", 200);
        assertThat(replica.chatPolicy(team, grant.id())).isEqualTo(LlmRegistry.ChatPolicy.DISABLED);
        call(
                router,
                "PUT",
                teamPolicy,
                teamSession,
                "{\"version\":0,\"guardrails\":null,\"cache_ttl_seconds\":25}",
                200);
        assertThat(replica.chatPolicy(team, grant.id()).cacheTtlSeconds()).isEqualTo(25);
        assertThat(replica.chatPolicy(LlmRegistry.PLATFORM, catalogId).cacheTtlSeconds())
                .isEqualTo(15);
        assertThatThrownBy(() -> replica.chatPolicy("@PLATFORM", catalogId)).isInstanceOf(LlmRegistry.Conflict.class);
        assertThatThrownBy(() ->
                        replica.replaceChatPolicy("@PLATFORM", catalogId, new LlmRegistry.ChatPolicy(1, null, 99)))
                .isInstanceOf(LlmRegistry.Conflict.class);
        String otherAlias = replica.models(other, "", 100).getFirst().id();
        call(router, "GET", teamPolicy.replace(grant.id(), otherAlias), teamSession, "", 404);
        assertThat(replica.chatPolicy(other, otherAlias)).isEqualTo(LlmRegistry.ChatPolicy.DISABLED);
        assertThat(replica.fallbacks(team, grant.id()).retryPolicy()).isEqualTo(retry);
        assertThat(replica.fallbacks(team, grant.id()).healthPolicy()).isEqualTo(LlmHealthPolicy.DEFAULT);
        var teamEnsemble = new LlmChatEnsemble.Settings(List.of(providerId), backupId, 1);
        var teamRouting = JSON.createObjectNode()
                .put("version", 1)
                .put("cache_ttl_seconds", 25)
                .putNull("guardrails");
        teamRouting.set("ensemble", teamEnsemble.toJson());
        call(router, "PUT", teamPolicy, teamSession, teamRouting.toString(), 200);
        assertThat(replica.chatPolicy(team, grant.id()).ensemble()).isEqualTo(teamEnsemble);
        assertThat(replica.chatPolicy(LlmRegistry.PLATFORM, catalogId).ensemble())
                .isNull();
        assertThat(replica.chatPolicy(other, otherAlias).ensemble()).isNull();
        teamRouting.put("version", 2).putNull("ensemble");
        call(router, "PUT", teamPolicy, teamSession, teamRouting.toString(), 200);
        var shared = call(router, "GET", "/teams/" + team + "/llm/providers/" + providerId, teamSession, "", 200);
        assertThat(shared.get("shared").asBoolean()).isTrue();
        assertThat(shared.toString()).doesNotContain(base, first);
        call(
                router,
                "PUT",
                "/teams/" + team + "/llm/providers/" + providerId,
                teamSession,
                "{\"version\":0,\"enabled\":false}",
                409);
        call(
                router,
                "PUT",
                "/teams/" + team + "/llm/models/" + grant.id(),
                teamSession,
                "{\"version\":0,\"enabled\":false}",
                409);
        call(
                router,
                "PUT",
                "/teams/" + team + "/llm/quotas/targets/" + providerId,
                teamSession,
                "{\"version\":0,\"rpm\":10}",
                200);
        var tokenPayload = JSON.createObjectNode().put("name", name).put("team_id", team);
        tokenPayload.putArray("permissions").add("llm.invoke");
        tokenPayload.putArray("allowed_model_ids").add(grant.id());
        var foreignToken = tokenPayload.deepCopy();
        foreignToken
                .putArray("allowed_model_ids")
                .add(replica.models(other, "", 100).getFirst().id());
        call(router, "POST", "/tokens", teamSession, foreignToken.toString(), 400);
        String bearer = call(router, "POST", "/tokens", teamSession, tokenPayload.toString(), 201)
                .get("access_token")
                .asText();
        var request = new GatewayRequest(
                "POST",
                "/v1/chat/completions",
                null,
                Map.of("authorization", List.of("Bearer " + bearer)),
                new byte[0],
                null);
        var caller = new LlmCallerAccess(auth, (LlmCallerStore) replica, POLICY);
        LlmCallerAccess.Dispatch<Integer> forward = (id, m, adapter, uri, key) -> {
            assertThat(m.teamId()).isEqualTo(team);
            assertThat(m.id()).isEqualTo(grant.id());
            return client.send(
                            HttpRequest.newBuilder(uri)
                                    .header("Authorization", "Bearer " + key)
                                    .build(),
                            HttpResponse.BodyHandlers.discarding())
                    .statusCode();
        };
        assertThat(caller.discover(request)).containsExactly(new LlmCallerStore.Alias(grant.id(), name));
        assertThat(caller.invoke(request, name, forward)).isEqualTo(204);
        assertThat(received.get()).isEqualTo("Bearer " + first);
        var verifiedCaller = caller.verify(request);
        var routes = caller.candidates(verifiedCaller, name);
        assertThat(routes).extracting(LlmRegistry.Route::providerId).containsExactly(providerId, backupId);
        assertThat(routes).extracting(LlmRegistry.Route::retryPolicy).containsOnly(retry);
        assertThat(routes)
                .allSatisfy(
                        route -> assertThat(route.health().target().modelId()).isEqualTo(catalogId));
        int backupStatus = caller.dispatch(verifiedCaller, routes.get(1), (id, model, adapter, uri, secret) -> {
            assertThat(model.id()).isEqualTo(grant.id());
            assertThat(model.providerModel()).isEqualTo("backup-native");
            return client.send(
                            HttpRequest.newBuilder(uri)
                                    .header("Authorization", "Bearer " + secret)
                                    .build(),
                            HttpResponse.BodyHandlers.discarding())
                    .statusCode();
        });
        assertThat(backupStatus).isEqualTo(204);
        var stale = routes.getFirst();
        call(
                router,
                "PUT",
                providers + "/" + providerId,
                admin,
                JSON.createObjectNode().put("version", 0).put("secret", next).toString(),
                200);
        int afterFirst = sent.get();
        assertThatThrownBy(() -> caller.dispatch(caller.verify(request), stale, forward))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThat(sent).hasValue(afterFirst);
        assertThat(caller.invoke(request, name, forward)).isEqualTo(204);
        assertThat(received.get()).isEqualTo("Bearer " + next);
        call(router, "DELETE", models + "/" + catalogId + "?version=1", admin, "", 409);
        var selectedBeforeRevoke = caller.candidates(verifiedCaller, name).getFirst();
        call(router, "DELETE", teamGrant, admin, "", 204);
        call(router, "GET", providerBudget, teamSession, "", 404);
        call(router, "GET", backupBudget, teamSession, "", 404);
        assertThatThrownBy(() -> caller.dispatch(verifiedCaller, selectedBeforeRevoke, forward))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThat(caller.discover(request)).isEmpty();
        assertThatThrownBy(() -> caller.invoke(request, name, forward)).isInstanceOf(LlmCallerAccess.Denied.class);
        assertThat(sent).hasValue(afterFirst + 1);
        assertThat(replica.resolve(other, name).providerId()).isEqualTo(providerId);
        call(router, "PUT", teamGrant, admin, "{}", 204);
        assertThat(caller.discover(request)).isEmpty();
        call(router, "DELETE", teamGrant, admin, "", 204);
        call(router, "DELETE", otherGrant, admin, "", 204);
        call(router, "DELETE", models + "/" + catalogId + "?version=1", admin, "", 204);
        call(router, "DELETE", providers + "/" + providerId + "?version=1", admin, "", 204);
        call(router, "DELETE", providers + "/" + backupId + "?version=0", admin, "", 204);
    }

    private static LlmRegistry registry(HikariDataSource db, StandardDatabaseDialect dialect, SecretCipher cipher)
            throws Exception {
        var stores = StoreRegistry.builder();
        ServiceLoader.load(JdbcStoreModule.class).stream()
                .map(ServiceLoader.Provider::get)
                .filter(module -> module.id().equals("llm"))
                .findFirst()
                .orElseThrow()
                .register(stores, new JdbcStoreContext(db, dialect, cipher));
        return stores.build().require(LlmRegistry.class);
    }

    private static String ciphertext(HikariDataSource db, String id) throws Exception {
        try (var c = db.getConnection();
                var ps = c.prepareStatement("SELECT secret_enc FROM clever_llm_provider WHERE id=?")) {
            ps.setString(1, id);
            try (var row = ps.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getString(1);
            }
        }
    }

    private static JsonNode call(Router router, String method, String path, String token, String body, int status)
            throws Exception {
        String[] parts = path.split("\\?", 2);
        var match = router.lookup(method, parts[0]);
        Map<String, List<String>> headers = token == null
                ? Map.of()
                : Map.of("authorization", List.of("Bearer " + token), "content-type", List.of("application/json"));
        var req = new GatewayRequest(
                        method,
                        parts[0],
                        parts.length == 2 ? parts[1] : null,
                        headers,
                        body.getBytes(StandardCharsets.UTF_8),
                        null)
                .withPathParams(match.pathParams());
        var result = match.handler().handle(req);
        assertThat(result.status()).as("%s %s", method, path).isEqualTo(status);
        assertThat(result.headers()).containsEntry("cache-control", "no-store");
        return result.body().length == 0 ? JSON.nullNode() : JSON.readTree(result.body());
    }
}
