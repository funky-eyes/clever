package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.JdbcStoreContext;
import icu.funkye.clever.persistence.JdbcStoreModule;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class LlmRegistryContractTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final UpstreamTargetPolicy POLICY = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);

    @Test
    void h2() throws Exception {
        exercise(
                StandardDatabaseDialect.H2,
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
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
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        try (var db = new HikariDataSource(config);
                var replicaDb = new HikariDataSource(config);
                var client = HttpClient.newHttpClient()) {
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
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
            var auditStore = new JdbcAuditTrailStore(db);
            var audit = new AuditTrailService(auditStore, identities);
            long now = Instant.now().getEpochSecond();
            String token = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            String viewerToken = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                    .token();
            Router router = new Router();
            new LlmManagementApi(auth, writer, POLICY, audit).register(router);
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
                call(router, "DELETE", provider + "?version=5", token, "", 204);
                call(router, "GET", provider, token, "", 404);
                var records = auditStore.search(AuditQuery.latest(100));
                assertThat(records).anyMatch(r -> modelId.equals(r.resourceId()));
                assertThat(records.toString()).doesNotContain(first, next, token);
            } finally {
                upstream.stop(0);
            }
            assertThat(db.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(replicaDb.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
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
