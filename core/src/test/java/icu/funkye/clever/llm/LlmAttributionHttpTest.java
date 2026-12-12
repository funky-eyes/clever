package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LlmAttributionHttpTest {
    private static final int LIMIT = 64 * 1024;
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String PATH = "/llm/usage/attribution";
    private static final String WINDOW = "?from_ms=0&to_ms=86400000";

    @Test
    void scopesReportsToExactTeamOperatorsAndGroupsAcrossRenewedMemberCredentials() throws Exception {
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var dispatches = new AtomicInteger();
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                dispatches.incrementAndGet();
                byte[] reply =
                        """
                        {"id":"chatcmpl-test","object":"chat.completion","created":1,"model":"wire",
                        "choices":[{"index":0,"message":{"role":"assistant","content":"private-reply"},"finish_reason":"stop"}],
                        "usage":{"prompt_tokens":4,"completion_tokens":3,"total_tokens":7}}
                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        upstream.start();
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + uuid() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(4, timeout)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.of(KEY)));
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("alice", null, null, "hash", false, List.of());
            var reader = identities.createUser("bob", null, null, "hash", false, List.of());
            var team = identities.createTeam("First", "", owner.id(), List.of()).id();
            var other =
                    identities.createTeam("Second", "", reader.id(), List.of()).id();
            identities.addTeamMembers(team, List.of(new MemberSeed(reader.id(), "developer")));
            var jwt = new LocalJwtService(Optional.of("test-attribution-jwt-secret-longer-than-32-bytes"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var tokens = new JdbcApiTokenStore(db);
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var usage = new JdbcLlmUsageStore(db);
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var metrics = PlatformRuntimeMetrics.disabled();
            var router = new Router(metrics, TelemetryTracer.disabled());
            new LlmManagementApi(auth, registry, policy, audit).register(router, usage);
            new TokenApi(auth, tokens, jwt, audit, registry).register(router);
            long now = Instant.now().getEpochSecond();
            var admin = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var viewer = sessions.issue(jwt, reader.id(), null, reader.version(), now, now + 3600)
                    .token();
            var provider = new LlmRegistry.Provider(
                    uuid(),
                    team,
                    "vendor",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                    "openai",
                    true,
                    true,
                    0);
            registry.createProvider(provider, "private-provider-key");
            var model = new LlmRegistry.Model(uuid(), team, "chat", provider.id(), "wire", true, 0);
            registry.createModel(model);
            var callers = new LlmCallerAccess(
                    auth, registry, policy, LlmOidcCallers.disabled().withUsageAttributionKey(KEY));
            try (var adapter = new OpenAiChatAdapter(transport, timeout, LIMIT, LIMIT, metrics, usage)) {
                new OpenAiApi(callers, adapter, LIMIT).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    var path = "/teams/" + team + PATH;
                    var initial = get(gateway, path + WINDOW, admin, 200);
                    assertThat(initial.path("items").isEmpty()).isTrue();
                    assertThat(initial.path("team_id").textValue()).isEqualTo(team);
                    assertThat(initial.path("group_by").textValue()).isEqualTo("identity");
                    get(gateway, path + WINDOW, null, 401);
                    get(gateway, path + WINDOW, viewer, 403);
                    get(gateway, path.replace(team, other) + WINDOW, admin, 403);
                    var manage = key(gateway, admin, team, null, "llm.manage");
                    get(gateway, path + WINDOW, manage, 403);
                    invalidQueries(gateway, path, admin);

                    var first = key(gateway, admin, team, model.id(), "llm.invoke");
                    var second = key(gateway, admin, team, model.id(), "llm.invoke");
                    var from = System.currentTimeMillis() - 1000;
                    var id1 = chat(gateway, first);
                    var id2 = chat(gateway, second);
                    assertThat(id1).isNotEqualTo(id2);
                    var window = "?from_ms=" + from + "&to_ms=" + (System.currentTimeMillis() + 1000);
                    get(gateway, path + window, first, 403);
                    var report = get(gateway, path + window + "&group_by=user", admin, 200);
                    assertThat(report.path("items").size()).isOne();
                    var row = report.at("/items/0");
                    assertThat(row.path("user_key").textValue()).matches("[a-f0-9]{64}");
                    assertThat(row.path("issuer_key").isNull()).isTrue();
                    assertThat(row.path("mapping_key").isNull()).isTrue();
                    assertThat(row.path("requests").intValue()).isEqualTo(2);
                    assertThat(row.path("attempts").intValue()).isEqualTo(2);
                    assertThat(row.path("reported_attempts").intValue()).isEqualTo(2);
                    assertThat(row.path("input_tokens").intValue()).isEqualTo(8);
                    assertThat(row.path("output_tokens").intValue()).isEqualTo(6);
                    assertThat(row.path("total_tokens").intValue()).isEqualTo(14);
                    assertThat(row.path("estimated_total_tokens").intValue()).isZero();
                    assertThat(report.toString())
                            .doesNotContain(owner.id(), "alice", "private", first, second, id1, id2);
                    for (var id : List.of(id1, id2)) {
                        var query = "?request_id=" + id;
                        var detail = get(gateway, path + query, admin, 200);
                        assertThat(detail.path("request_id").textValue()).isEqualTo(id);
                        assertThat(detail.at("/items/0/user_key")).isEqualTo(row.path("user_key"));
                        assertThat(detail.at("/items/0/total_tokens").intValue())
                                .isEqualTo(7);
                        get(gateway, path + query, viewer, 403);
                        var elsewhere = get(gateway, path.replace(team, other) + query, viewer, 200);
                        assertThat(elsewhere.path("items").isEmpty()).isTrue();
                    }
                    for (var group : List.of("issuer", "mapping")) {
                        var result = get(gateway, path + window + "&group_by=" + group, admin, 200);
                        assertThat(result.at("/items/0/user_key").isNull()).isTrue();
                        assertThat(result.at("/items/0/total_tokens").intValue())
                                .isEqualTo(14);
                    }
                    assertThat(get(gateway, path + window + "&group_by=identity", admin, 200)
                                    .path("items"))
                            .isEqualTo(report.path("items"));
                    assertThat(dispatches).hasValue(2);
                    rejectOverflowAndMalformedKeys(db, team, gateway, path, admin);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static void rejectOverflowAndMalformedKeys(
            HikariDataSource db, String team, NettyHttp1TestServer gateway, String path, String admin)
            throws Exception {
        try (var connection = db.getConnection();
                var insert = connection.prepareStatement(
                        """
                    INSERT INTO clever_llm_usage
                    (request_id,attempt_no,team_id,caller_id,model_id,alias_name,provider_id,provider_model,streaming,
                     started_ms,outcome,usage_state,attribution_user_key,input_tokens,output_tokens,total_tokens)
                    VALUES (?,1,?,'anonymous','test-model','alias','provider','upstream',FALSE,1,'success','provider_reported',?,4,6,10)
                    """)) {
            insert.setString(2, team);
            for (int i = 0; i < 1001; i++) {
                insert.setString(1, uuid());
                insert.setString(3, String.format(Locale.ROOT, "%064x", i));
                insert.addBatch();
            }
            insert.executeBatch();
            var denied = get(gateway, path + WINDOW + "&group_by=user", admin, 400);
            assertThat(denied.has("items")).isFalse();
            var reduced = get(gateway, path + WINDOW + "&group_by=issuer", admin, 200);
            assertThat(reduced.at("/items/0/total_tokens").isIntegralNumber()).isTrue();
            assertThat(reduced.at("/items/0/total_tokens").longValue()).isEqualTo(10010);
            var id = uuid();
            insert.setString(1, id);
            insert.setString(3, "invalid-sensitive-subject");
            insert.executeUpdate();
            var failure = get(gateway, path + "?request_id=" + id, admin, 503);
            assertThat(failure.toString()).doesNotContain("invalid-sensitive-subject");
        }
    }

    private static void invalidQueries(NettyHttp1TestServer server, String path, String session) throws Exception {
        for (String query : List.of(
                "",
                "?request_id=no",
                "?request_id=" + uuid() + "&from_ms=0",
                "?from_ms=0",
                "?to_ms=25",
                "?from_ms=-1&to_ms=1",
                "?from_ms=00&to_ms=2",
                "?from_ms=1&to_ms=1",
                "?from_ms=0&to_ms=86400001",
                "?from_ms=253402300799999&to_ms=253402300800000",
                WINDOW + "&from_ms=0",
                WINDOW + "&group_by=identity&group_by=identity",
                WINDOW + "&group_by=other",
                WINDOW + "&raw=true")) {
            get(server, path + query, session, 400);
        }
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private static String key(NettyHttp1TestServer server, String admin, String team, String model, String permission)
            throws Exception {
        var body = OpenAiChatJson.JSON.createObjectNode().put("name", uuid()).put("team_id", team);
        body.putArray("permissions").add(permission);
        if (model != null) body.putArray("allowed_model_ids").add(model);
        var response = server.post("/tokens", admin, body.toString());
        assertThat(response.statusCode()).isEqualTo(201);
        return OpenAiChatJson.JSON
                .readTree(response.body())
                .path("access_token")
                .textValue();
    }

    private static String chat(NettyHttp1TestServer server, String key) throws Exception {
        var response = server.post(
                "/v1/chat/completions",
                key,
                """
                {"model":"chat","messages":[{"role":"user","content":"private-prompt"}]}
                """);
        assertThat(response.statusCode()).isEqualTo(200);
        return response.headers().firstValue("x-clever-request-id").orElseThrow();
    }

    private static JsonNode get(NettyHttp1TestServer server, String path, String bearer, int status) throws Exception {
        var response = server.get(path, bearer);
        assertThat(response.statusCode()).as(path).isEqualTo(status);
        assertThat(response.headers().firstValue("cache-control")).contains("no-store");
        return OpenAiChatJson.JSON.readTree(response.body());
    }
}
