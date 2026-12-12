package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmFileStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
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
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmRegistry.Capability.CHAT;
import static icu.funkye.clever.llm.LlmRegistry.Capability.FILES;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.junit.jupiter.api.Assertions.*;

class LlmModelNetworksContractTest {
    private static final String CHAT_PATH = "/v1/chat/completions";
    private static final String CHAT_BODY =
            "{\"model\":\"%s\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
    private static final String CHAT_REPLY =
            """
            {"id":"chatcmpl-fixture","object":"chat.completion","model":"private","created":1,
             "choices":[{"index":0,"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    @Test
    void restrictsModelInvocationAndRetainedHandlesAtBothSelectionAndDispatch() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        var hits = new AtomicInteger();
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext("/v1", exchange -> {
            try (exchange) {
                hits.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                String reply = exchange.getRequestURI().getPath().startsWith("/v1/files/")
                        ? """
                          {"id":"file-upstream","object":"file","bytes":4,"created_at":1,
                           "filename":"sample.jsonl","purpose":"batch","status":"processed"}
                          """
                        : CHAT_REPLY;
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        mock.start();
        var timeout = Duration.ofSeconds(5);
        try (var db = new HikariDataSource(cfg);
                var http = new ApacheLlmTransport(2, timeout);
                var adapter = new OpenAiChatAdapter(http, timeout, 16384, 16384);
                var client = HttpClient.newHttpClient()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("cidr-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("cidr-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var files = new JdbcLlmFileStore(db);
            String endpoint = "http://127.0.0.1:" + mock.getAddress().getPort() + "/v1";
            var local = provider(team, endpoint);
            var platform = provider(LlmRegistry.PLATFORM, endpoint);
            registry.createProvider(local, "model-fixture-key");
            registry.createProvider(platform, "platform-fixture-key");
            var allow = networks("10.0.0.0/8");
            var open = model(local, "open", CHAT, LlmModelNetworks.NONE);
            var fileAlias = model(local, "file-store", FILES, allow);
            var catalog = model(platform, "shared-cidr", CHAT, allow);
            registry.createModel(open);
            registry.createModel(fileAlias);
            registry.createModel(catalog);
            registry.grantModel(catalog.id(), team);
            var linked = registry.models(team, "", 100).stream()
                    .filter(m -> m.name().equals("shared-cidr"))
                    .findFirst()
                    .orElseThrow();

            var jwt = new LocalJwtService(Optional.of("model-network-fixture-signing-key-long"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
            long now = Instant.now().getEpochSecond();
            var operator = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var direct = new LlmCallerAccess(auth, registry, targets);
            var trusted = new LlmCallerAccess(
                    auth,
                    registry,
                    targets,
                    LlmOidcCallers.disabled(),
                    registry,
                    null,
                    new LlmClientIp(List.of("127.0.0.1/32", "198.51.100.10/32"), true));
            var directRouter = new Router();
            var trustedRouter = new Router();
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            new LlmManagementApi(auth, registry, targets, audit).register(trustedRouter);
            new OpenAiApi(direct, adapter, 16384).register(directRouter, files);
            new OpenAiApi(trusted, adapter, 16384).register(trustedRouter, files);

            try (var sockets = new NettyHttp1TestServer(directRouter);
                    var proxy = new NettyHttp1TestServer(trustedRouter)) {
                String models = "/teams/" + team + "/llm/models";
                String config =
                        """
                    {"name":"restricted","provider_id":"%s","provider_model":"private",
                     "allowed_cidrs":["10.0.0.0/8"]}
                    """
                                .formatted(local.id());
                var bad = proxy.post(models, operator, config.replace("10.0.0.0/8", "localhost/32"));
                assertEquals(400, bad.statusCode(), bad.body());
                var created = proxy.post(models, operator, config);
                assertEquals(201, created.statusCode(), created.body());
                var restricted = JSON.readTree(created.body());
                assertEquals("10.0.0.0/8", restricted.at("/allowed_cidrs/0").asText());
                String restrictedId = restricted.path("id").asText();
                String recordPath = models + "/" + restrictedId;
                var uri = proxy.get(recordPath, operator).uri();
                var preserved = put(client, uri, operator, "{\"version\":0}");
                assertEquals(200, preserved.statusCode(), preserved.body());
                assertEquals(
                        "10.0.0.0/8",
                        JSON.readTree(preserved.body()).at("/allowed_cidrs/0").asText());

                var token = new ApiTokenRecord(
                        id(),
                        owner.id(),
                        "cidr-token",
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now,
                        now + 3600,
                        null);
                registry.issue(token, Set.of(restrictedId, open.id(), fileAlias.id(), linked.id()));
                String bearer = jwt.issueApiToken(token);
                var allowed = forwarded("10.1.2.3, 198.51.100.10");
                var denied = forwarded("10.1.2.3, 203.0.113.4, 198.51.100.10");
                // Discovery is grant-based. The source network is checked on invocation.
                for (var source : List.of(allowed, denied)) {
                    var listing = proxy.get("/v1/models", bearer, source);
                    assertEquals(200, listing.statusCode(), listing.body());
                    var ids = JSON.readTree(listing.body())
                            .path("data")
                            .valueStream()
                            .map(entry -> entry.path("id").stringValue(null))
                            .toList();
                    assertTrue(ids.containsAll(List.of("open", "restricted", "shared-cidr")), listing.body());
                    assertFalse(ids.contains("private"), listing.body());
                }
                assertRestricted(sockets.post(CHAT_PATH, bearer, CHAT_BODY.formatted("restricted"), allowed));
                assertRestricted(proxy.post(CHAT_PATH, bearer, CHAT_BODY.formatted("restricted"), denied));
                assertRestricted(proxy.post(CHAT_PATH, bearer, CHAT_BODY.formatted("shared-cidr"), denied));
                assertEquals(0, hits.get());
                assertEquals(
                        200,
                        proxy.post(CHAT_PATH, bearer, CHAT_BODY.formatted("restricted"), allowed)
                                .statusCode());
                assertEquals(
                        200,
                        proxy.post(CHAT_PATH, bearer, CHAT_BODY.formatted("shared-cidr"), allowed)
                                .statusCode());
                assertEquals(
                        200,
                        proxy.post(CHAT_PATH, bearer, CHAT_BODY.formatted("open"), denied)
                                .statusCode());
                assertEquals(3, hits.get());

                String fileId = "file-0123456789abcdef0123456789abcdef";
                files.insert(new LlmFileStore.Entry(
                        fileId,
                        team,
                        fileAlias.name(),
                        fileAlias.id(),
                        local.id(),
                        0,
                        "file-upstream",
                        "sample.jsonl",
                        "batch",
                        4,
                        1,
                        "processed",
                        null));
                assertRestricted(proxy.get("/v1/files/" + fileId, bearer, denied));
                assertEquals(3, hits.get());
                var file = proxy.get("/v1/files/" + fileId, bearer, allowed);
                assertEquals(200, file.statusCode(), file.body());
                assertEquals(4, hits.get());

                var directCaller = trusted.verify(new GatewayRequest(
                        "POST",
                        CHAT_PATH,
                        null,
                        Map.of(
                                "authorization",
                                List.of("Bearer " + bearer),
                                "x-forwarded-for",
                                allowed.get("x-forwarded-for")),
                        new byte[0],
                        new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 10001)));
                var selected = trusted.candidates(directCaller, "restricted").getFirst();
                // A legacy writer that fails to increment version still cannot use the old CIDR selection.
                try (var connection = db.getConnection();
                        var statement =
                                connection.prepareStatement("UPDATE clever_llm_model SET allowed_cidrs=? WHERE id=?")) {
                    statement.setString(1, "[\"203.0.113.0/24\"]");
                    statement.setString(2, restrictedId);
                    assertEquals(1, statement.executeUpdate());
                }
                assertThrows(
                        LlmCallerAccess.IpRestricted.class,
                        () -> trusted.dispatch(directCaller, selected, (id, route, wire, base, key) -> {
                            throw new AssertionError("Dispatched with the stale model policy");
                        }));
                assertRestricted(proxy.post(CHAT_PATH, bearer, CHAT_BODY.formatted("restricted"), allowed));
                assertEquals(4, hits.get());
                var cleared = put(client, uri, operator, "{\"version\":1,\"allowed_cidrs\":[]}");
                assertEquals(200, cleared.statusCode(), cleared.body());
                assertTrue(JSON.readTree(cleared.body()).path("allowed_cidrs").isEmpty());
                var stale = put(client, uri, operator, "{\"version\":1,\"allowed_cidrs\":[\"10.0.0.0/8\"]}");
                assertEquals(409, stale.statusCode(), stale.body());
                assertEquals(
                        200,
                        sockets.post(CHAT_PATH, bearer, CHAT_BODY.formatted("restricted"), allowed)
                                .statusCode());
                assertEquals(5, hits.get());
            }
        } finally {
            mock.stop(0);
        }
    }

    private static HttpResponse<String> put(HttpClient client, java.net.URI uri, String bearer, String body)
            throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri)
                        .header("authorization", "Bearer " + bearer)
                        .header("content-type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertRestricted(HttpResponse<String> response) {
        assertEquals(403, response.statusCode(), response.body());
        assertEquals(
                "ip_restricted",
                JSON.readTree(response.body()).at("/error/code").asText());
    }

    private static Map<String, List<String>> forwarded(String value) {
        return Map.of("x-forwarded-for", List.of(value));
    }

    private static LlmModelNetworks networks(String range) {
        return LlmModelNetworks.read(JSON.createArrayNode().add(range));
    }

    private static LlmRegistry.Provider provider(String team, String endpoint) {
        return new LlmRegistry.Provider(id(), team, "provider", endpoint, "openai", true, true, 0);
    }

    private static LlmRegistry.Model model(
            LlmRegistry.Provider provider, String alias, LlmRegistry.Capability capability, LlmModelNetworks networks) {
        return new LlmRegistry.Model(
                id(), provider.teamId(), alias, provider.id(), "private", true, 0, capability, null, null, networks);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
