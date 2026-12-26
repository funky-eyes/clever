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
import icu.funkye.clever.observability.SpanData;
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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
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

    private record Call(String method, String path, String model, boolean questionsArray, String safetyId) {}

    private record NativeCall(String path, List<String> bearer, List<String> key, JsonNode body) {}

    private static final class Wire {
        final AtomicReference<String> reply = new AtomicReference<>("");
        final ConcurrentLinkedQueue<Call> openAi = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<NativeCall> nativeCalls = new ConcurrentLinkedQueue<>();
        final AtomicBoolean throttle = new AtomicBoolean();
        final AtomicBoolean rejectExchange = new AtomicBoolean();
        final AtomicReference<Runnable> beforeTokenReply = new AtomicReference<>();
    }

    private static final String NATIVE =
            """
            {"model":"private-native","answers":{
              "severity":{"type":"score","confidence":0.98,"score":0.8,
                "probabilities":{"1":0.8,"0":0.2},"legend":{"1":"major","0":"minor"}},
              "active":{"type":"noul","noul":0.99},
              "team":{"type":"choice","choice":"eng","confidence":0.9,
                "probabilities":{"eng":0.8,"support":0.2}}},
              "usage":{"input_tokens":20,"output_tokens":5},"private":"provider-only"}
            """;

    @Test
    void rejectsAMixedErrorReplyOnBothDecisionRoutes() throws Exception {
        var expected = new Call("POST", "/v1/decisions", "private-judge", true, null);
        var wire = new Wire();
        var reply = wire.reply;
        var requests = wire.openAi;
        var exchanged = new ConcurrentLinkedQueue<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + upstream.getAddress().getPort());
        upstream.createContext("/11111111-1111-1111-1111-111111111111/oauth2/v2.0/token", exchange -> {
            try (exchange) {
                exchanged.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (wire.rejectExchange.getAndSet(false)) {
                    var error = "{\"error\":\"private-entra-diagnostic\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(401, error.length);
                    exchange.getResponseBody().write(error);
                    return;
                }
                var rotation = wire.beforeTokenReply.getAndSet(null);
                if (rotation != null) rotation.run();
                var bytes =
                        """
                    {"access_token":"test-foundry-bearer","token_type":"Bearer","expires_in":600}
                    """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.createContext("/", exchange -> {
            try (exchange) {
                var sent =
                        OpenAiChatJson.JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (sent.path("questions").isObject()) {
                    var headers = exchange.getRequestHeaders();
                    wire.nativeCalls.add(new NativeCall(
                            exchange.getRequestURI().toString(),
                            headers.getOrDefault("Authorization", List.of()),
                            headers.getOrDefault("api-key", List.of()),
                            sent));
                } else
                    requests.add(new Call(
                            exchange.getRequestMethod(),
                            exchange.getRequestURI().toString(),
                            sent.path("model").asText(),
                            sent.path("questions").isArray(),
                            sent.path("safety_identifier").stringValue(null)));
                boolean limited = sent.path("questions").isObject() && wire.throttle.getAndSet(false);
                byte[] bytes = (limited ? "{\"error\":{\"message\":\"private limit\"}}" : reply.get())
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(limited ? 429 : 200, bytes.length);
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
            var spans = new ConcurrentLinkedQueue<SpanData>();
            try (var tracer = new TelemetryTracer(true, 1.0, spans::add);
                    var adapter = new OpenAiChatAdapter(
                            transport,
                            TIMEOUT,
                            LIMIT,
                            LIMIT,
                            PlatformRuntimeMetrics.disabled(),
                            usage,
                            new AzureOpenAi(transport, origin));
                    var gateway = new NettyHttp1TestServer(router)) {
                new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, LIMIT, null, tracer)
                        .register(router);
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
                verifyNativeDecisions(gateway, origin, team, session, token, wire, registry, provider.id(), usage);
                assertThat(requests).isEmpty();
                assertThat(exchanged).hasSize(5).allSatisfy(form -> assertThat(form)
                        .contains("scope=https%3A%2F%2Fcognitiveservices.azure.com%2F.default"));
                assertThat(spans)
                        .extracting(span -> span.attributes().get("gen_ai.provider.name"))
                        .contains("typesafe", "openrouter", "azure.ai.openai", "openai");
                assertThat(spans).allSatisfy(span -> assertThat(
                                span.attributes().toString())
                        .doesNotContain(
                                "test-entra-secret", "test-foundry-bearer", "rotated-key", "private-entra-diagnostic"));
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static void verifyNativeDecisions(
            NettyHttp1TestServer gateway,
            URI base,
            String team,
            String session,
            String ungranted,
            Wire wire,
            LlmRegistry registry,
            String openAiProvider,
            JdbcLlmUsageStore usage)
            throws Exception {
        var reply = wire.reply;
        var requests = wire.nativeCalls;
        String path = "/teams/" + team + "/llm/";
        for (String name : List.of("typesafe", "openrouter", "azure-openai", "entra")) {
            boolean entra = "entra".equals(name);
            boolean foundry = entra || "azure-openai".equals(name);
            String adapter = entra ? "azure-openai" : name;
            String endpoint = foundry
                    ? "/providers/microsoft/v1/systemone"
                    : "typesafe".equals(name) ? "/v1/systemone" : "/api/v1/systemone";
            String secret = entra
                    ? """
                    {"tenant_id":"11111111-1111-1111-1111-111111111111","client_id":"22222222-2222-2222-2222-222222222222",
                     "client_secret":"test-entra-secret"}
                    """
                            .replace("\n", "")
                    : "key-" + name;
            String resource = base + (foundry ? "?api-version=v1" : "openrouter".equals(name) ? "/api/v1/" : "/v1");
            var config = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", name)
                    .put("adapter", adapter)
                    .put("base_url", resource)
                    .put("secret", secret);
            if ("openrouter".equals(name)) {
                var badAdapter = config.deepCopy().put("adapter", "unknown-router");
                var rejected = gateway.post(path + "providers", session, badAdapter.toString());
                assertThat(rejected.statusCode()).isEqualTo(400);
                assertThat(rejected.body()).doesNotContain(secret);
            }
            var provider = gateway.post(path + "providers", session, config.toString());
            assertThat(provider.statusCode()).as(name).isEqualTo(201);
            assertThat(provider.body()).doesNotContain(secret);
            String providerId =
                    OpenAiChatJson.JSON.readTree(provider.body()).path("id").asText();
            String alias = "judge-" + name;
            var registration = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", alias)
                    .put("provider_id", providerId)
                    .put("provider_model", "private-native")
                    .put("capability", "decisions");
            var model = gateway.post(path + "models", session, registration.toString());
            assertThat(model.statusCode()).as(name).isEqualTo(201);
            var id = OpenAiChatJson.JSON.readTree(model.body()).path("id").asText();
            var grant = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", "native-" + name)
                    .put("team_id", team);
            grant.putArray("permissions").add("llm.invoke");
            grant.putArray("allowed_model_ids").add(id);
            var issued = gateway.post("/tokens", session, grant.toString());
            assertThat(issued.statusCode()).isEqualTo(201);
            String token = OpenAiChatJson.JSON
                    .readTree(issued.body())
                    .path("access_token")
                    .asText();
            String decisions = DECISIONS.replace("\"judge\"", "\"" + alias + "\"");
            String system = SYSTEM_ONE.replace("\"judge\"", "\"" + alias + "\"");
            assertThat(gateway.post("/v1/systemone", ungranted, system).statusCode())
                    .isEqualTo(403);
            for (String unsupported : List.of(
                    decisions.replace("\"input\"", "\"safety_identifier\":\"private\",\"input\""),
                    decisions.replace("\"eng\"", "true").replace("\"support\"", "\"true\""))) {
                assertThat(gateway.post("/v1/decisions", token, unsupported).statusCode())
                        .isEqualTo(400);
            }
            assertThat(requests).isEmpty();
            assertThat(usage.aggregate(team, null, id).attempts()).isZero();
            reply.set(NATIVE);
            for (boolean nativeCaller : List.of(false, true)) {
                var result = gateway.post(
                        nativeCaller ? "/v1/systemone" : "/v1/decisions", token, nativeCaller ? system : decisions);
                assertThat(result.statusCode()).as("%s %s", name, result.body()).isEqualTo(200);
                assertThat(result.body())
                        .doesNotContain("private-native", "provider-only", "test-entra-secret", "test-foundry-bearer");
                var data = OpenAiChatJson.JSON.readTree(result.body());
                assertThat(data.path("model").asText()).isEqualTo(alias);
                var sent = requests.remove();
                assertThat(sent.path()).isEqualTo(endpoint);
                assertThat(sent.key()).isEqualTo(foundry && !entra ? List.of(secret) : List.of());
                assertThat(sent.bearer())
                        .isEqualTo(
                                foundry && !entra
                                        ? List.of()
                                        : List.of("Bearer " + (entra ? "test-foundry-bearer" : secret)));
                assertThat(sent.body().path("model").asText()).isEqualTo("private-native");
                assertThat(sent.body().path("state").asText()).isEqualTo("缺陷");
                assertThat(sent.body().at("/questions/active/type").asText()).isEqualTo("noul");
                assertThat(sent.body().at("/questions/severity/criteria/1").asText())
                        .isEqualTo("major");
                if (nativeCaller) {
                    assertThat(sent.body().path("questions"))
                            .isEqualTo(OpenAiChatJson.JSON.readTree(system).path("questions"));
                    assertThat(data.at("/answers/active/noul").doubleValue()).isEqualTo(0.99);
                    assertThat(data.at("/answers/team/choice").asText()).isEqualTo("eng");
                    assertThat(data.at("/answers/severity/legend/1").asText()).isEqualTo("major");
                    assertThat(data.path("usage").size()).isEqualTo(2);
                } else {
                    assertThat(sent.body().at("/questions/team/criteria/eng").isNull())
                            .isTrue();
                    assertThat(data.at("/answers/0/name").asText()).isEqualTo("active");
                    assertThat(data.at("/answers/0/probability").doubleValue()).isEqualTo(0.99);
                    assertThat(data.at("/answers/1/choice").asText()).isEqualTo("eng");
                    assertThat(data.at("/answers/2/score").doubleValue()).isEqualTo(0.8);
                    assertThat(data.at("/usage/total_tokens").intValue()).isEqualTo(25);
                }
                assertThat(requests).isEmpty();
            }
            reply.set(NATIVE.replace("\"answers\"", "\"error\":{\"message\":\"private-error\"},\"answers\""));
            var mixed = gateway.post("/v1/decisions", token, decisions);
            assertThat(mixed.statusCode()).isEqualTo(502);
            assertThat(mixed.body()).doesNotContain("private-error", "private-native");
            assertThat(requests.remove().path()).isEqualTo(endpoint);
            assertThat(requests).isEmpty();
            var after = usage.aggregate(team, null, id);
            assertThat(after.attempts()).isEqualTo(3);
            assertThat(after.succeeded()).isEqualTo(2);
            assertThat(after.reported()).isEqualTo(2);
            assertThat(after.total()).isEqualByComparingTo("50");
            assertThat(after.upstreamErrors()).isOne();

            if ("typesafe".equals(name)) {
                var policy = OpenAiChatJson.JSON.createObjectNode().put("version", 0);
                policy.putArray("targets")
                        .addObject()
                        .put("provider_id", openAiProvider)
                        .put("provider_model", "private-judge");
                var update = gateway.put(path + "models/" + id + "/fallbacks", session, policy.toString());
                assertThat(update.statusCode()).as(update.body()).isEqualTo(200);
                reply.set(document("null"));
                // A safety identifier excludes System One without spending its attempt budget.
                var safety = decisions.replace("\"input\"", "\"safety_identifier\":\"caller-hint\",\"input\"");
                assertThat(gateway.post("/v1/decisions", token, safety).statusCode())
                        .isEqualTo(200);
                assertThat(requests).isEmpty();
                assertThat(wire.openAi.remove())
                        .isEqualTo(new Call("POST", "/v1/decisions", "private-judge", true, "caller-hint"));
                // A real 429 triggers an eligible fallback using the other wire format.
                wire.throttle.set(true);
                var fallback = gateway.post("/v1/systemone", token, system);
                assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
                assertThat(OpenAiChatJson.JSON
                                .readTree(fallback.body())
                                .at("/answers/active/noul")
                                .doubleValue())
                        .isEqualTo(0.99);
                assertThat(requests.remove().path()).isEqualTo(endpoint);
                assertThat(wire.openAi.remove())
                        .isEqualTo(new Call("POST", "/v1/decisions", "private-judge", true, null));
                assertThat(requests).isEmpty();
                assertThat(wire.openAi).isEmpty();
                assertThat(usage.aggregate(team, null, id, providerId).attempts())
                        .isEqualTo(4);
                assertThat(usage.aggregate(team, null, id, openAiProvider).succeeded())
                        .isEqualTo(2);
                assertThat(usage.aggregate(team, null, id).total()).isEqualByComparingTo("100");
            }
            if (entra) {
                wire.rejectExchange.set(true);
                var rejected = gateway.post("/v1/systemone", token, system);
                assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(502);
                assertThat(rejected.body()).doesNotContain("private-entra-diagnostic", "test-entra-secret");
                assertThat(requests).isEmpty();
                var afterDenial = usage.aggregate(team, null, id);
                assertThat(afterDenial.attempts()).isEqualTo(4);
                assertThat(afterDenial.upstreamErrors()).isEqualTo(2);
                assertThat(afterDenial.total()).isEqualByComparingTo("50");
                var original = registry.provider(team, providerId).orElseThrow();
                wire.beforeTokenReply.set(() -> {
                    try {
                        registry.updateProvider(original, true, "rotated-key");
                    } catch (java.sql.SQLException failure) {
                        throw new AssertionError(failure);
                    }
                });
                reply.set(NATIVE);
                var stale = gateway.post("/v1/systemone", token, system);
                assertThat(stale.statusCode()).as(stale.body()).isEqualTo(403);
                assertThat(stale.body()).doesNotContain("rotated-key", "test-entra-secret", "test-foundry-bearer");
                assertThat(requests).isEmpty();
                assertThat(usage.aggregate(team, null, id).succeeded()).isEqualTo(2);
                assertThat(gateway.post("/v1/systemone", token, system).statusCode())
                        .isEqualTo(200);
                var current = requests.remove();
                assertThat(current.key()).containsExactly("rotated-key");
                assertThat(current.bearer()).isEmpty();
                assertThat(requests).isEmpty();
                assertThat(usage.aggregate(team, null, id).succeeded()).isEqualTo(3);
            }
        }
    }

    /** A valid Decisions reply document with the given top-level {@code error} member. */
    private static String document(String error) {
        return "{\"model\":\"private-judge\",\"answers\":" + ANSWERS + ",\"usage\":" + USAGE + ",\"error\":" + error
                + "}";
    }
}
