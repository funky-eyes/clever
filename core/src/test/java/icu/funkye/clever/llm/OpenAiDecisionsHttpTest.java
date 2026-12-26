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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Real HTTP contract for a Decisions provider that mixes an error object into an otherwise valid reply. */
class OpenAiDecisionsHttpTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int LIMIT = 64 * 1024;
    private static final String ANSWERS =
            """
            [{"type":"predicate","name":"active","probability":0.99},
             {"type":"choice","name":"team","choice":"eng","confidence":0.9,"probabilities":[
               {"value":"eng","probability":0.8},{"value":"support","probability":0.2}]},
             {"type":"score","name":"severity","score":0.8,"confidence":0.98,"probabilities":[
               {"value":1,"label":"major","probability":0.8},{"value":0,"label":"minor","probability":0.2}]}]
            """;
    private static final String USAGE =
            """
            {"input_tokens":20,"output_tokens":5,"total_tokens":25}
            """;
    private static final String DECISIONS =
            """
            {"model":"judge","input":"缺陷","questions":[
              {"type":"predicate","name":"active","instructions":"Ready?"},
              {"type":"choice","name":"team","instructions":"Team?","choices":[{"value":"eng"},{"value":"support"}]},
              {"type":"score","name":"severity","instructions":"Rate","levels":[{"label":"minor"},{"label":"major"}]}]}
            """;
    private static final String SYSTEM_ONE =
            """
            {"model":"judge","state":"缺陷","questions":{
              "active":{"type":"noul","criteria":{"true":"ready","false":"waiting"}},
              "team":{"type":"choice","criteria":{"support":null,"eng":"Engineering"}},
              "severity":{"type":"score","criteria":["minor","major"]}}}
            """;

    private record Call(String method, String path, String model, boolean questionsArray) {}

    @Test
    void rejectsAMixedErrorReplyOnBothDecisionRoutes() throws Exception {
        var expected = new Call("POST", "/v1/decisions", "private-judge", true);
        var reply = new AtomicReference<>("");
        var requests = new ConcurrentLinkedQueue<Call>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                var sent =
                        OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes());
                requests.add(new Call(
                        exchange.getRequestMethod(),
                        exchange.getRequestURI().toString(),
                        sent.path("model").asText(),
                        sent.path("questions").isArray()));
                byte[] bytes = reply.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, TIMEOUT)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("decisions", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "judge",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                    "openai",
                    true,
                    false,
                    0);
            registry.createProvider(provider, "provider-judge-key");
            var model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "judge",
                    provider.id(),
                    "private-judge",
                    true,
                    0,
                    LlmRegistry.Capability.DECISIONS);
            registry.createModel(model);
            var jwt = new LocalJwtService(Optional.of("test-only-decisions-signing-key-longer-than-thirty-two"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var usage = new JdbcLlmUsageStore(db);
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            new LlmManagementApi(auth, registry, policy, audit).register(router, usage);
            new TokenApi(auth, new JdbcApiTokenStore(db), jwt, audit, registry).register(router);
            long now = Instant.now().getEpochSecond();
            String session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            try (var adapter = new OpenAiChatAdapter(
                            transport, TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage);
                    var gateway = new NettyHttp1TestServer(router)) {
                new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, LIMIT).register(router);
                var tokenRequest = OpenAiChatJson.JSON
                        .createObjectNode()
                        .put("name", "caller")
                        .put("team_id", team);
                tokenRequest.putArray("permissions").add("llm.invoke");
                tokenRequest.putArray("allowed_model_ids").add(model.id());
                var issued = gateway.post("/tokens", session, tokenRequest.toString());
                assertThat(issued.statusCode()).isEqualTo(201);
                String token = OpenAiChatJson.JSON
                        .readTree(issued.body())
                        .path("access_token")
                        .asText();

                for (var route : List.of(
                        new String[] {"/v1/decisions", DECISIONS}, new String[] {"/v1/systemone", SYSTEM_ONE})) {
                    // A null error is a valid reply on each route and is metered once.
                    reply.set(document("null"));
                    var previous = usage.aggregate(team, null, model.id());
                    var valid = gateway.post(route[0], token, route[1]);
                    assertThat(valid.statusCode())
                            .as("null error on %s: %s", route[0], valid.body())
                            .isEqualTo(200);
                    var accepted = usage.aggregate(team, null, model.id());
                    assertThat(requests).containsExactly(expected);
                    assertThat(accepted.attempts()).isEqualTo(previous.attempts() + 1);
                    assertThat(accepted.reported()).isEqualTo(previous.reported() + 1);
                    assertThat(accepted.succeeded()).isEqualTo(previous.succeeded() + 1);
                    assertThat(accepted.total()).isEqualByComparingTo(Long.toString(accepted.succeeded() * 25));

                    // A non-null error next to valid answers fails closed and adds no success or usage.
                    reply.set(document("{\"code\":\"server_error\",\"message\":\"private-decision-detail\"}"));
                    long succeeded = accepted.succeeded();
                    var reported = accepted.reported();
                    var mixed = gateway.post(route[0], token, route[1]);
                    assertThat(mixed.statusCode())
                            .as("mixed error on %s: %s", route[0], mixed.body())
                            .isEqualTo(502);
                    assertThat(mixed.body())
                            .doesNotContain("private-decision-detail", "private-judge", "\"answers\"")
                            .contains("upstream_error");
                    // One upstream request was made for the rejected attempt, and nothing was counted as success.
                    assertThat(requests).containsExactly(expected, expected);
                    requests.clear();
                    var after = usage.aggregate(team, null, model.id());
                    assertThat(after.succeeded()).isEqualTo(succeeded);
                    assertThat(after.reported()).isEqualTo(reported);
                    assertThat(after.upstreamErrors()).isEqualTo(accepted.upstreamErrors() + 1);
                    assertThat(after.total()).isEqualByComparingTo(accepted.total());
                    assertThat(after.attempts()).isEqualTo(accepted.attempts() + 1);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    /** A valid Decisions reply document with the given top-level {@code error} member. */
    private static String document(String error) {
        return "{\"model\":\"private-judge\",\"answers\":" + ANSWERS + ",\"usage\":" + USAGE + ",\"error\":" + error
                + "}";
    }
}
