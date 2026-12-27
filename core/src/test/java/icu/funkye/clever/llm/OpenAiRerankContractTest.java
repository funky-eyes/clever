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
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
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

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiRerankContractTest {
    private static final String PATH = "/v1/rerank";
    private static final String REQUEST =
            """
            {"model":"rank","query":"向量检索","documents":["keyword search","vector index"],"top_n":1}
            """;
    private static final String ONE_RESULT =
            """
            {"id":"provider-metadata","model":"private-model","results":[{"index":1,"relevance_score":0.94,
              "document":{"text":"not in public response"}}],"usage":{"total_tokens":21}}
            """;
    private static final String ALL_RESULTS =
            """
            {"results":[{"index":1,"relevance_score":0.93},{"index":0,"relevance_score":-0.2}]}
            """;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int LIMIT = 64 * 1024;

    @Test
    void validatesRealWireAndScopesBeforeUpstreamAndMetersEveryAdmittedAttempt() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        var observed = new ConcurrentLinkedQueue<Wire>();
        var primaryReply = new AtomicReference<>(new Reply(200, ONE_RESULT));
        var backupReply = new AtomicReference<>(new Reply(200, ONE_RESULT));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                observed.add(new Wire(
                        path,
                        exchange.getRequestMethod(),
                        exchange.getRequestHeaders().get("Authorization"),
                        OpenAiChatJson.object(exchange.getRequestBody().readAllBytes())));
                var reply = path.startsWith("/backup/") ? backupReply.get() : primaryReply.get();
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        try (var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(4, TIMEOUT);
                var review = new LlmScreeningWireTest.Fixture()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("search", "", owner.id(), List.of()).id();
            String other = identities.createTeam("outside", "", null, List.of()).id();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var jwt = new LocalJwtService(Optional.of("test-only-rerank-signing-key-longer-than-thirty-two"));
            var tokenStore = new JdbcApiTokenStore(db);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokenStore, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var usage = new JdbcLlmUsageStore(db);
            var router = new Router();
            new LlmManagementApi(auth, registry, policy, audit).register(router, usage);
            new TokenApi(auth, tokenStore, jwt, audit, registry).register(router);
            long now = Instant.now().getEpochSecond();
            String session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            try (var adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, new PlatformRuntimeMetrics(), usage)) {
                new OpenAiApi(
                                new LlmCallerAccess(auth, registry, policy),
                                adapter,
                                LIMIT,
                                LIMIT,
                                cipher,
                                icu.funkye.clever.observability.TelemetryTracer.disabled(),
                                review.engine)
                        .register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
                    var primary = provider(registry, team, "primary", base + "/v1");
                    var backup = provider(registry, team, "backup", base + "/backup/v1");
                    var foreign = provider(registry, other, "foreign", base + "/foreign/v1");
                    String modelPath = "/teams/" + team + "/llm/models";
                    var model = OpenAiChatJson.JSON
                            .createObjectNode()
                            .put("name", "rank")
                            .put("provider_id", primary.id())
                            .put("provider_model", "private-model")
                            .put("capability", "rerank");
                    var created = json(gateway.post(modelPath, session, model.toString()), 201);
                    assertThat(created.path("capability").asText()).isEqualTo("rerank");
                    String modelId = created.path("id").asText();
                    var chat = new LlmRegistry.Model(id(), team, "chat", primary.id(), "private-chat", true, 0);
                    registry.createModel(chat);
                    var hidden = new LlmRegistry.Model(
                            id(),
                            team,
                            "hidden",
                            primary.id(),
                            "private-hidden",
                            true,
                            0,
                            LlmRegistry.Capability.RERANK);
                    registry.createModel(hidden);
                    var outside = new LlmRegistry.Model(
                            id(),
                            other,
                            "foreign",
                            foreign.id(),
                            "private-foreign",
                            true,
                            0,
                            LlmRegistry.Capability.RERANK);
                    registry.createModel(outside);
                    var tokenRequest = OpenAiChatJson.JSON
                            .createObjectNode()
                            .put("name", "caller")
                            .put("team_id", team);
                    tokenRequest.putArray("permissions").add("llm.invoke");
                    tokenRequest.putArray("allowed_model_ids").add(modelId).add(chat.id());
                    var issued = json(gateway.post("/tokens", session, tokenRequest.toString()), 201);
                    String token = issued.path("access_token").asText();
                    String tokenId = issued.path("token").path("id").asText();

                    json(gateway.post(PATH, null, REQUEST), 401);
                    for (String alias : List.of("chat", "hidden", "foreign", "absent"))
                        json(gateway.post(PATH, token, REQUEST.replace("\"rank\"", "\"" + alias + "\"")), 403);
                    json(
                            gateway.post(
                                    "/v1/chat/completions",
                                    token,
                                    """
                            {"model":"rank","messages":[{"role":"user","content":"hello"}]}
                            """),
                            403);
                    for (String malformed : List.of(
                            REQUEST.replace("向量检索", " "),
                            REQUEST.replace("向量检索", "\\ud83d"),
                            REQUEST.replace("keyword search", "\\udde80"),
                            REQUEST.replace("向量检索", "q".repeat(4097)),
                            REQUEST.replace("\"keyword search\",\"vector index\"", ""),
                            REQUEST.replace("\"keyword search\"", "{\"text\":\"unsupported\"}"),
                            REQUEST.replace("\"keyword search\"", "\"" + "d".repeat(32769) + "\""),
                            REQUEST.replace("\"keyword search\"", "\"d\",".repeat(255) + "\"d\""),
                            REQUEST.replace("top_n\":1", "top_n\":3"),
                            REQUEST.replace("top_n\":1", "top_n\":1.0"),
                            REQUEST.stripTrailing() + "{}",
                            REQUEST.replace("top_n\":1", "top_n\":1,\"top_n\":1")))
                        json(gateway.post(PATH, token, malformed), 400);
                    json(gateway.post(PATH, token, REQUEST + " ".repeat(LIMIT)), 413);
                    assertThat(observed).isEmpty();
                    assertThat(usage.aggregate(team, tokenId, modelId).attempts())
                            .isZero();

                    var result = json(gateway.post(PATH, token, REQUEST), 200);
                    assertThat(result.path("model").asText()).isEqualTo("rank");
                    assertThat(result.path("results").toString()).isEqualTo("[{\"index\":1,\"relevance_score\":0.94}]");
                    assertThat(result.path("usage").path("total_tokens").longValue())
                            .isEqualTo(21);
                    assertThat(result.toString()).doesNotContain("private-model", "provider-metadata", "document");
                    assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 1);

                    primaryReply.set(new Reply(200, ALL_RESULTS));
                    var all = json(gateway.post(PATH, token, REQUEST.replace(",\"top_n\":1", "")), 200);
                    assertThat(all.path("results").get(1).path("index").intValue())
                            .isZero();
                    assertThat(all.has("usage")).isFalse();
                    assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 2);

                    primaryReply.set(new Reply(200, ALL_RESULTS.replace("\"index\":0", "\"index\":1")));
                    json(gateway.post(PATH, token, REQUEST.replace(",\"top_n\":1", "")), 502);
                    assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 2);

                    var targets = List.of(new LlmRegistry.Target(backup.id(), "backup-native"));
                    registry.replaceFallbacks(team, modelId, new LlmRegistry.Fallbacks(0, targets));
                    primaryReply.set(new Reply(429, "{}"));
                    json(gateway.post(PATH, token, REQUEST), 200);
                    assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 1);
                    assertWire(observed.remove(), "/backup/v1/rerank", "backup", "backup-native", 1);

                    var totals = usage.aggregate(team, tokenId, modelId);
                    assertThat(totals.requests()).isEqualTo(4);
                    assertThat(totals.attempts()).isEqualTo(5);
                    assertThat(totals.reported()).isEqualTo(2);
                    assertThat(totals.succeeded()).isEqualTo(3);
                    assertThat(totals.firstContentEvents()).isEqualTo(3);
                    assertThat(totals.input()).isEqualByComparingTo("42");
                    assertThat(totals.output()).isEqualByComparingTo("0");

                    // A top-level error mixed into a valid rerank reply must fail closed. The attempt is still
                    // metered, but it reports no tokens and does not count as a success.
                    for (String error : List.of("null", "{\"message\":\"private-mixed-error-marker\"}")) {
                        long attemptsBefore =
                                usage.aggregate(team, tokenId, modelId).attempts();
                        primaryReply.set(new Reply(200, ONE_RESULT.replaceFirst("\\{", "{\"error\":" + error + ",")));
                        var mixed = gateway.post(PATH, token, REQUEST);
                        assertThat(mixed.statusCode())
                                .as("error %s: %s", error, mixed.body())
                                .isEqualTo(502);
                        assertThat(mixed.body())
                                .as("error %s", error)
                                .doesNotContain("private-mixed-error-marker", "private-model", "provider-metadata");
                        assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 1);
                        assertThat(observed).isEmpty();
                        var afterMixed = usage.aggregate(team, tokenId, modelId);
                        assertThat(afterMixed.attempts()).as("error %s", error).isEqualTo(attemptsBefore + 1);
                        assertThat(afterMixed.succeeded()).isEqualTo(totals.succeeded());
                        assertThat(afterMixed.reported()).isEqualTo(totals.reported());
                        assertThat(afterMixed.input()).isEqualByComparingTo("42");
                    }
                    primaryReply.set(new Reply(200, ONE_RESULT));

                    for (String fields : List.of(
                            "\"usage\":{\"input_tokens\":21}",
                            "\"meta\":{\"billed_units\":{\"input_tokens\":21,\"search_units\":1}}")) {
                        primaryReply.set(new Reply(200, ONE_RESULT.replace("\"usage\":{\"total_tokens\":21}", fields)));
                        var counted = json(gateway.post(PATH, token, REQUEST), 200);
                        assertThat(counted.path("usage").path("prompt_tokens").asLong())
                                .isEqualTo(21);
                        assertThat(counted.toString()).doesNotContain("billed_units", "search_units");
                        assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 1);
                    }
                    for (String fields : List.of(
                            "\"usage\":{\"input_tokens\":20,\"total_tokens\":21}",
                            "\"meta\":{\"billed_units\":{\"search_units\":1}}",
                            "\"usage\":{\"total_tokens\":21,\"output_tokens\":5}",
                            "\"usage\":{\"total_tokens\":21,\"output_tokens\":5,\"completion_tokens\":0}",
                            "\"usage\":{\"input_tokens\":21,\"output_tokens\":null}")) {
                        primaryReply.set(new Reply(200, ONE_RESULT.replace("\"usage\":{\"total_tokens\":21}", fields)));
                        assertThat(json(gateway.post(PATH, token, REQUEST), 200).has("usage"))
                                .isFalse();
                        assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 1);
                    }
                    assertThat(usage.aggregate(team, tokenId, modelId).input()).isEqualByComparingTo("84");

                    var spend = usage.spend();
                    spend.replacePricing(primary.id(), "private-model", 0, price("1", "999"));
                    spend.replacePricing(backup.id(), "backup-native", 0, price("10", "0"));
                    registry.replaceFallbacks(
                            team,
                            modelId,
                            new LlmRegistry.Fallbacks(1, targets, LlmRegistry.RoutingStrategy.LEAST_COST, 1));
                    primaryReply.set(new Reply(200, ONE_RESULT));
                    json(gateway.post(PATH, token, REQUEST), 200);
                    assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 1);
                    assertThat(observed).isEmpty();
                    assertInputGuardrails(
                            router, gateway, usage, modelPath, session, team, modelId, tokenId, token, observed);
                    assertRerankReviewPolicyChange(
                            review,
                            registry,
                            gateway,
                            usage,
                            modelPath + "/" + modelId + "/chat-policy",
                            session,
                            team,
                            modelId,
                            tokenId,
                            token,
                            observed);
                    assertRoutingSignals(
                            registry,
                            usage,
                            new JdbcLlmQuotaStore(db),
                            team,
                            modelId,
                            tokenId,
                            primary.id(),
                            targets,
                            gateway,
                            token,
                            observed);
                    assertNativeAdapters(
                            registry, usage, gateway, session, team, base, observed, primaryReply, backupReply);
                    assertCloudAdapters(registry, usage, gateway, session, team, base, observed, primaryReply);
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void rejectsTopLevelErrorMixedWithAValidResponse() {
        var input = OpenAiRerank.request(REQUEST.getBytes(StandardCharsets.UTF_8));
        // An otherwise valid rerank result that also carries a top-level error member is not a success.
        for (String error : List.of("null", "{\"message\":\"private-error-marker\"}")) {
            String response = ONE_RESULT.replaceFirst("\\{", "{\"error\":" + error + ",");
            assertThatThrownBy(() -> OpenAiRerank.response(response.getBytes(StandardCharsets.UTF_8), "rank", input))
                    .as("error %s", error)
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(502);
                        assertThat(failure.getMessage()).doesNotContain("private-error-marker", "private-model");
                    });
        }
        // A non-object document is not a rerank result either.
        assertThatThrownBy(() -> OpenAiRerank.response("[]".getBytes(StandardCharsets.UTF_8), "rank", input))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void resolvesNativePathsWhilePreservingProxyPrefixesAndGenericBases() {
        for (String path : List.of("", "/", "/v1", "/v2/", "/compatibility/v1", "/v2/rerank/")) {
            assertThat(OpenAiRerank.endpoint(URI.create("https://api.cohere.com/proxy" + path), "cohere"))
                    .hasToString("https://api.cohere.com/proxy/v2/rerank");
        }
        for (String path : List.of("", "/", "/v1/", "/v1/rerank/")) {
            assertThat(OpenAiRerank.endpoint(URI.create("https://api.jina.ai" + path), "jina"))
                    .hasToString("https://api.jina.ai/v1/rerank");
        }
        assertThat(OpenAiRerank.endpoint(URI.create("https://v1"), "jina")).hasToString("https://v1/v1/rerank");
        assertThat(OpenAiRerank.endpoint(URI.create("https://api.cohere.com/v2"), "openai"))
                .hasToString("https://api.cohere.com/v2/rerank");
    }

    @Test
    void validatesCohereSpanOffsetsInUnicodeCodePoints() {
        String request = REQUEST.replace("vector index", "索引📚")
                .replace("}", ",\"relevant_spans\":{\"mode\":\"enabled\",\"max_spans\":1}}");
        var input = OpenAiRerank.request(request.getBytes(StandardCharsets.UTF_8));
        assertThat(input.supportedBy("cohere")).isTrue();
        assertThat(input.supportedBy("jina")).isFalse();
        assertThat(input.supportedBy("openai")).isFalse();
        String span = "{\"start\":1,\"end\":3,\"score\":0.8}";
        String response = ONE_RESULT.replace("\"document\":", "\"relevant_spans\":[" + span + "],\"document\":");
        var result = OpenAiRerank.response(response.getBytes(StandardCharsets.UTF_8), "rank", input);
        assertThat(result.body().at("/results/0/relevant_spans/0/end").intValue())
                .isEqualTo(3);
        for (String malformed : List.of(
                response.replace("\"end\":3", "\"end\":4"),
                response.replace("\"end\":3", "\"end\":1"),
                response.replace("\"start\":1", "\"start\":-1"),
                response.replace("\"score\":0.8", "\"score\":1.1"),
                response.replace(span, span + "," + span))) {
            assertThatThrownBy(() -> OpenAiRerank.response(malformed.getBytes(StandardCharsets.UTF_8), "rank", input))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var disabled =
                OpenAiRerank.request(request.replace("enabled", "disabled").getBytes(StandardCharsets.UTF_8));
        assertThat(OpenAiRerank.response(response.getBytes(StandardCharsets.UTF_8), "rank", disabled)
                        .body()
                        .at("/results/0")
                        .has("relevant_spans"))
                .isFalse();
    }

    @Test
    void rejectsLoneSurrogateEscapesInQueryScalarAndStructuredDocuments() {
        String high = "\\ud83d";
        String low = "\\udde80";
        for (var bad : new String[] {
            REQUEST.replace("rank", high),
            rerank(high, "\"a\""),
            rerank(low, "\"a\""),
            rerank("a", "\"" + low + "\""),
            rerank("a", "\"a\",\"" + high + "\""),
            rerank("a", "{\"text\":\"" + high + "\"}"),
            rerank("a", "{\"text\":\"a" + low + "\"}")
        })
            assertThatThrownBy(() -> OpenAiRerank.request(bad.getBytes(StandardCharsets.UTF_8)))
                    .as(bad)
                    .isInstanceOf(OpenAiApi.Failure.class);
        for (var valid : new String[] {
            rerank(high + low, "\"a\""),
            rerank("文字", "\"" + high + low + "\""),
            rerank("a", "{\"text\":\"" + high + low + "文字\"}")
        })
            assertThatCode(() -> OpenAiRerank.request(valid.getBytes(StandardCharsets.UTF_8)))
                    .as(valid)
                    .doesNotThrowAnyException();
    }

    private static String rerank(String query, String documents) {
        return "{\"model\":\"rank\",\"query\":\"" + query + "\",\"documents\":[" + documents + "],\"top_n\":1}";
    }

    @Test
    void rejectsNonZeroOutputTokensForInputOnlyRerankUsage() {
        var input = OpenAiRerank.request(REQUEST.getBytes(StandardCharsets.UTF_8));
        var results = OpenAiRerank.response(ONE_RESULT.getBytes(StandardCharsets.UTF_8), "rank", input)
                .body()
                .path("results");
        for (String output : List.of("5", "null", "\"5\"", "-1", "0.5")) {
            for (String usage : List.of(
                    "{\"total_tokens\":21,\"output_tokens\":" + output + "}",
                    "{\"total_tokens\":21,\"completion_tokens\":" + output + ",\"output_tokens\":0}",
                    "{\"total_tokens\":21,\"output_tokens\":" + output + ",\"completion_tokens\":0}",
                    "{\"input_tokens\":21,\"output_tokens\":" + output + "}")) {
                String response = ONE_RESULT.replace("\"usage\":{\"total_tokens\":21}", "\"usage\":" + usage);
                var result = OpenAiRerank.response(response.getBytes(StandardCharsets.UTF_8), "rank", input);
                assertThat(result.body().has("usage")).as(usage).isFalse();
                assertThat(result.counts()).as(usage).isNull();
                assertThat(result.body().path("results")).as(usage).isEqualTo(results);
            }
        }
        for (String usage : List.of(
                "{\"total_tokens\":21,\"output_tokens\":0}",
                "{\"total_tokens\":21,\"input_tokens\":21,\"output_tokens\":0}",
                "{\"total_tokens\":21,\"output_tokens\":0,\"completion_tokens\":0}")) {
            String response = ONE_RESULT.replace("\"usage\":{\"total_tokens\":21}", "\"usage\":" + usage);
            var result = OpenAiRerank.response(response.getBytes(StandardCharsets.UTF_8), "rank", input);
            assertThat(result.counts()).as(usage).isEqualTo(new LlmUsageStore.Counts(21, 0, null, 21));
        }
    }

    private static void assertNativeAdapters(
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            NettyHttp1TestServer gateway,
            String session,
            String team,
            String base,
            ConcurrentLinkedQueue<Wire> observed,
            AtomicReference<Reply> primaryReply,
            AtomicReference<Reply> backupReply)
            throws Exception {
        String configPath = "/teams/" + team + "/llm";
        var cohere = nativeProvider(gateway, session, configPath, "cohere", base + "/cohere/compatibility/v1/");
        var jina = nativeProvider(gateway, session, configPath, "jina", base + "/backup/jina/v1/");
        var body = OpenAiChatJson.JSON
                .createObjectNode()
                .put("name", "native-rank")
                .put("provider_id", cohere)
                .put("provider_model", "rerank-v3.5")
                .put("capability", "chat");
        json(gateway.post(configPath + "/models", session, body.toString()), 400);
        body.put("capability", "rerank");
        String aliasId = json(gateway.post(configPath + "/models", session, body.toString()), 201)
                .path("id")
                .asText();

        var tokenRequest = OpenAiChatJson.JSON
                .createObjectNode()
                .put("name", "native-rank-caller")
                .put("team_id", team);
        tokenRequest.putArray("permissions").add("llm.invoke");
        tokenRequest.putArray("allowed_model_ids").add(aliasId);
        var issued = json(gateway.post("/tokens", session, tokenRequest.toString()), 201);
        String token = issued.path("access_token").asText();
        String tokenId = issued.path("token").path("id").asText();
        assertThat(registry.discover(tokenId, team))
                .extracting(LlmCallerStore.Alias::name)
                .containsExactly("native-rank");
        String request = REQUEST.replace("\"rank\"", "\"native-rank\"");
        for (String option : List.of(
                ",\"max_tokens_per_doc\":0",
                ",\"max_tokens_per_doc\":2.5",
                ",\"priority\":1000",
                ",\"priority\":1.5",
                ",\"relevant_spans\":{\"threshold\":0.5}",
                ",\"relevant_spans\":{\"mode\":\"enabled\",\"threshold\":1.2}",
                ",\"relevant_spans\":{\"mode\":\"enabled\",\"max_spans\":0}",
                ",\"priority\":2,\"return_documents\":false",
                ",\"return_documents\":1",
                ",\"return_documents\":true",
                ",\"return_documents\":true,\"max_tokens_per_doc\":512")) {
            json(gateway.post(PATH, token, request.replace("}", option + "}")), 400);
        }
        String structured = request.replace("\"vector index\"", "{\"text\":\" 向量索引 📚 \"}");
        json(gateway.post(PATH, token, structured), 400);
        json(
                gateway.post(PATH, token, structured.replace("\"top_n\":1", "\"top_n\":1,\"max_tokens_per_doc\":512")),
                400);
        assertThat(observed).isEmpty();
        assertThat(usage.aggregate(team, tokenId, aliasId).attempts()).isZero();

        primaryReply.set(new Reply(
                200,
                ONE_RESULT.replace(
                        "\"usage\":{\"total_tokens\":21}",
                        "\"meta\":{\"billed_units\":{\"input_tokens\":13,\"search_units\":1}}")));
        primaryReply.set(
                new Reply(
                        200,
                        primaryReply
                                .get()
                                .body()
                                .replace(
                                        "\"document\":",
                                        "\"relevant_spans\":[{\"start\":0,\"end\":12,\"score\":0.91,\"internal\":\"private\"}],\"document\":")));
        String cohereRequest = request.replace(
                "}",
                ",\"max_tokens_per_doc\":512,\"priority\":17,\"relevant_spans\":{\"mode\":\"enabled\",\"threshold\":0.1,\"max_spans\":1}}");
        var cohereResult = json(gateway.post(PATH, token, cohereRequest), 200);
        assertThat(cohereResult.path("model").asText()).isEqualTo("native-rank");
        assertThat(cohereResult.path("usage").path("prompt_tokens").asLong()).isEqualTo(13);
        assertThat(cohereResult.toString()).doesNotContain("search_units", "provider-metadata");
        var cohereWire = observed.remove();
        assertWire(cohereWire, "/cohere/v2/rerank", "cohere-key", "rerank-v3.5", 1);
        assertThat(cohereWire.body().path("max_tokens_per_doc").asInt()).isEqualTo(512);
        assertThat(cohereWire.body().path("priority").asInt()).isEqualTo(17);
        assertThat(cohereWire.body().at("/relevant_spans/max_spans").intValue()).isOne();
        assertThat(cohereResult.at("/results/0/relevant_spans/0").propertyNames())
                .containsExactly("start", "end", "score");
        assertThat(cohereResult.at("/results/0/relevant_spans/0/end").intValue())
                .isEqualTo(12);
        assertThat(cohereWire.body().has("return_documents")).isFalse();

        registry.replaceFallbacks(
                team, aliasId, new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(jina, "jina-reranker-v3"))));
        backupReply.set(new Reply(200, ONE_RESULT));
        for (String invalid : List.of(
                "{}",
                "{\"text\":null}",
                "{\"text\":5}",
                "{\"text\":\" \"}",
                "{\"text\":\"x\",\"id\":\"document-1\"}",
                "{\"image\":\"https://example.test/image.png\"}",
                "{\"text\":\"x\",\"text\":\"y\"}",
                "{\"text\":\"" + "d".repeat(32769) + "\"}")) {
            json(gateway.post(PATH, token, request.replace("\"vector index\"", invalid)), 400);
        }
        assertThat(observed).isEmpty();
        var jinaResult = json(gateway.post(PATH, token, request.replace("}", ",\"return_documents\":true}")), 200);
        assertThat(jinaResult.path("model").asText()).isEqualTo("native-rank");
        assertThat(jinaResult.path("usage").path("total_tokens").asLong()).isEqualTo(21);
        assertThat(jinaResult
                        .path("results")
                        .get(0)
                        .path("document")
                        .path("text")
                        .asText())
                .isEqualTo("vector index");
        assertThat(jinaResult.toString()).doesNotContain("private-model", "not in public response");
        var jinaWire = observed.remove();
        assertWire(jinaWire, "/backup/jina/v1/rerank", "jina-key", "jina-reranker-v3", 1);
        assertThat(jinaWire.body().path("return_documents").asBoolean()).isTrue();
        assertThat(jinaWire.body().has("max_tokens_per_doc")).isFalse();
        assertThat(observed).isEmpty();

        var structuredResult = json(gateway.post(PATH, token, structured), 200);
        assertThat(structuredResult.path("results").get(0).has("document")).isFalse();
        assertThat(structuredResult.path("usage").path("prompt_tokens").asLong())
                .isEqualTo(21);
        var structuredWire = observed.remove();
        assertThat(structuredWire.path()).isEqualTo("/backup/jina/v1/rerank");
        assertThat(structuredWire.authorization()).containsExactly("Bearer jina-key");
        assertThat(structuredWire.body().path("model").asText()).isEqualTo("jina-reranker-v3");
        var structuredDocuments = structuredWire.body().path("documents");
        assertThat(structuredDocuments.get(0).asText()).isEqualTo("keyword search");
        assertThat(structuredDocuments.get(1).propertyNames()).containsExactly("text");
        assertThat(structuredDocuments.get(1).path("text").asText()).isEqualTo(" 向量索引 📚 ");
        assertThat(structuredWire.body().path("return_documents").booleanValue())
                .isFalse();

        String structuredWithDocuments = structured.replace("\"top_n\":1", "\"top_n\":1,\"return_documents\":true");
        var withDocuments = json(gateway.post(PATH, token, structuredWithDocuments), 200);
        var ranked = withDocuments.path("results").get(0).path("document");
        assertThat(ranked.propertyNames()).containsExactly("text");
        assertThat(ranked.path("text").asText()).isEqualTo(" 向量索引 📚 ");
        var withDocumentsWire = observed.remove();
        assertThat(withDocumentsWire.path()).isEqualTo("/backup/jina/v1/rerank");
        assertThat(withDocumentsWire.body().path("documents")).isEqualTo(structuredDocuments);
        assertThat(withDocumentsWire.body().path("return_documents").booleanValue())
                .isTrue();
        assertThat(observed).isEmpty();

        primaryReply.set(new Reply(429, "{}"));
        var defaultResult = json(gateway.post(PATH, token, request), 200);
        assertThat(defaultResult.path("results").get(0).has("document")).isFalse();
        assertWire(observed.remove(), "/cohere/v2/rerank", "cohere-key", "rerank-v3.5", 1);
        var backupWire = observed.remove();
        assertWire(backupWire, "/backup/jina/v1/rerank", "jina-key", "jina-reranker-v3", 1);
        assertThat(backupWire.body().path("return_documents").booleanValue()).isFalse();
        assertThat(observed).isEmpty();

        var totals = usage.aggregate(team, tokenId, aliasId);
        assertThat(totals.requests()).isEqualTo(5);
        assertThat(totals.attempts()).isEqualTo(6);
        assertThat(totals.reported()).isEqualTo(5);
        assertThat(totals.input()).isEqualByComparingTo("97");
        assertThat(totals.output()).isEqualByComparingTo("0");

        json(gateway.post(PATH, token, cohereRequest), 429);
        assertWire(observed.remove(), "/cohere/v2/rerank", "cohere-key", "rerank-v3.5", 1);
        assertThat(observed).isEmpty();
    }

    private static void assertCloudAdapters(
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            NettyHttp1TestServer gateway,
            String session,
            String team,
            String base,
            ConcurrentLinkedQueue<Wire> observed,
            AtomicReference<Reply> reply)
            throws Exception {
        String configPath = "/teams/" + team + "/llm";
        String foundry =
                nativeProvider(gateway, session, configPath, AzureCohere.ADAPTER, base + "/providers/cohere/v2/");
        var aws = OpenAiChatJson.JSON
                .createObjectNode()
                .put("name", "aws-rerank")
                .put("adapter", "bedrock")
                .put("base_url", base)
                .put(
                        "secret",
                        """
                        {"region":"us-east-1","access_key_id":"AKIDEXAMPLE123456","secret_access_key":"0123456789012345678901234567890123456789"}
                        """
                                .trim());
        String bedrock = json(gateway.post(configPath + "/providers", session, aws.toString()), 201)
                .path("id")
                .asText();

        String rankFoundry =
                cloudAlias(gateway, session, configPath, foundry, "foundry-rank", "Cohere-rerank", "rerank");
        String rankBedrock =
                cloudAlias(gateway, session, configPath, bedrock, "bedrock-rank", BedrockLlm.COHERE_RERANK, "rerank");
        String embedFoundry =
                cloudAlias(gateway, session, configPath, foundry, "foundry-embed", "Cohere-embed", "embeddings");
        String embedBedrock =
                cloudAlias(gateway, session, configPath, bedrock, "bedrock-embed", "cohere.embed-v4:0", "embeddings");

        var tokenRequest = OpenAiChatJson.JSON
                .createObjectNode()
                .put("name", "cloud-search")
                .put("team_id", team);
        tokenRequest.putArray("permissions").add("llm.invoke");
        tokenRequest
                .putArray("allowed_model_ids")
                .add(rankFoundry)
                .add(rankBedrock)
                .add(embedFoundry)
                .add(embedBedrock);
        var issued = json(gateway.post("/tokens", session, tokenRequest.toString()), 201);
        String token = issued.path("access_token").asText();
        String tokenId = issued.path("token").path("id").asText();
        assertThat(registry.discover(tokenId, team))
                .extracting(LlmCallerStore.Alias::name)
                .containsExactlyInAnyOrder("foundry-rank", "bedrock-rank", "foundry-embed", "bedrock-embed");

        reply.set(new Reply(200, ONE_RESULT));
        String foundryRequest = REQUEST.replace("\"rank\"", "\"foundry-rank\"").replace("}", ",\"priority\":17}");
        String bedrockRequest = REQUEST.replace("\"rank\"", "\"bedrock-rank\"");
        json(gateway.post(PATH, token, bedrockRequest.replace("}", ",\"priority\":17}")), 400);
        assertThat(observed).isEmpty();
        assertThat(json(gateway.post(PATH, token, foundryRequest), 200)
                        .path("model")
                        .asText())
                .isEqualTo("foundry-rank");
        var foundryWire = observed.remove();
        assertWire(foundryWire, "/providers/cohere/v2/rerank", "azure-cohere-key", "Cohere-rerank", 1);
        assertThat(foundryWire.body().path("priority").intValue()).isEqualTo(17);

        assertThat(json(gateway.post(PATH, token, bedrockRequest), 200)
                        .path("model")
                        .asText())
                .isEqualTo("bedrock-rank");
        var bedrockWire = observed.remove();
        assertThat(bedrockWire.path()).isEqualTo("/model/cohere.rerank-v3-5:0/invoke");
        assertThat(bedrockWire.authorization())
                .singleElement()
                .asString()
                .matches("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE123456/[0-9]{8}/us-east-1/bedrock/aws4_request,.*");
        assertThat(bedrockWire.body().propertyNames())
                .containsExactlyInAnyOrder("query", "documents", "top_n", "api_version");
        assertThat(bedrockWire.body().path("api_version").intValue()).isEqualTo(2);
        assertThat(usage.aggregate(team, tokenId, rankFoundry).input()).isEqualByComparingTo("21");
        assertThat(usage.aggregate(team, tokenId, rankBedrock).input()).isEqualByComparingTo("21");

        reply.set(
                new Reply(
                        200,
                        """
                {"embeddings":{"base64":["AAAAPwAAwL8="]},"meta":{"billed_units":{"input_tokens":7}}}
                """));
        String embed = "/v1/embeddings";
        for (String malformed : List.of(
                "{\"model\":\"foundry-embed\",\"input\":\"\\ud83d\"}",
                "{\"model\":\"foundry-embed\",\"input\":[\"ok\",\"\\udde80\"]}",
                "{\"model\":\"foundry-embed\",\"input\":\"ok\",\"user\":\"\\ud83d\"}")) {
            json(gateway.post(embed, token, malformed), 400);
        }
        assertThat(observed).isEmpty();
        assertThat(json(
                                gateway.post(
                                        embed,
                                        token,
                                        """
                {"model":"foundry-embed","input":"向量","input_type":"search_query","dimensions":2,"encoding_format":"base64"}
                """),
                                200)
                        .at("/data/0/embedding")
                        .asText())
                .isEqualTo("AAAAPwAAwL8=");
        var foundryEmbed = observed.remove();
        assertThat(foundryEmbed.path()).isEqualTo("/providers/cohere/v2/embed");
        assertThat(foundryEmbed.authorization()).containsExactly("Bearer azure-cohere-key");
        assertThat(foundryEmbed.body().at("/texts/0").asText()).isEqualTo("向量");
        assertThat(foundryEmbed.body().path("model").asText()).isEqualTo("Cohere-embed");
        assertThat(foundryEmbed.body().path("input_type").asText()).isEqualTo("search_query");
        assertThat(foundryEmbed.body().path("output_dimension").intValue()).isEqualTo(2);
        assertThat(foundryEmbed.body().path("embedding_types").toString()).isEqualTo("[\"base64\"]");
        assertThat(foundryEmbed.body().has("encoding_format")).isFalse();
        String explicit =
                """
                {"model":"foundry-embed","input":["one","two"],"embedding_types":["base64"]}
                """;
        var previous = usage.aggregate(team, tokenId, embedFoundry);
        assertThat(previous.input()).isEqualByComparingTo("7");
        for (String unsupported : List.of(
                explicit.replace("foundry-embed", "bedrock-embed"),
                explicit.replace("\"embedding_types\"", "\"encoding_format\":\"float\",\"embedding_types\""),
                explicit.replace("[\"base64\"]", "[\"base64\",\"float\"]"))) {
            json(gateway.post(embed, token, unsupported), 400);
        }
        assertThat(observed).isEmpty();
        assertThat(usage.aggregate(team, tokenId, embedFoundry).attempts()).isEqualTo(previous.attempts());
        reply.set(
                new Reply(
                        200,
                        """
                {"embeddings":{"base64":["AAAAPwAAwL8=","AACAPwAAgD8="]},"meta":{"billed_units":{"input_tokens":3}}}
                """));
        var pair = json(gateway.post(embed, token, explicit), 200);
        assertThat(pair.at("/data/1/embedding").asText()).isEqualTo("AACAPwAAgD8=");
        assertThat(pair.at("/usage/prompt_tokens").intValue()).isEqualTo(3);
        var explicitWire = observed.remove();
        assertThat(explicitWire.body().at("/embedding_types/0").asText()).isEqualTo("base64");
        assertThat(explicitWire.body().path("input_type").asText()).isEqualTo("search_document");
        assertThat(usage.aggregate(team, tokenId, embedFoundry).succeeded()).isEqualTo(previous.succeeded() + 1);
        reply.set(
                new Reply(
                        200,
                        """
                {"embeddings":{"float":[[0.5,-1.5],[1,1]]},"meta":{"billed_units":{"input_tokens":95}}}
                """));
        var wrongEncoding = gateway.post(embed, token, explicit);
        assertThat(wrongEncoding.statusCode()).isEqualTo(502);
        assertThat(wrongEncoding.body()).doesNotContain("azure-cohere-key", "billed_units");
        assertThat(observed.remove().body().at("/embedding_types/0").asText()).isEqualTo("base64");
        assertThat(usage.aggregate(team, tokenId, embedFoundry).upstreamErrors())
                .isEqualTo(previous.upstreamErrors() + 1);
        var floating = json(gateway.post(embed, token, explicit.replace("base64", "float")), 200);
        assertThat(floating.at("/data/0/embedding/0").doubleValue()).isEqualTo(0.5);
        assertThat(observed.remove().body().at("/embedding_types/0").asText()).isEqualTo("float");
        assertThat(observed).isEmpty();

        json(gateway.post(embed, token, "{\"model\":\"foundry-embed\",\"input\":[1,2]}"), 400);
        json(gateway.post(embed, token, "{\"model\":\"bedrock-embed\",\"input\":\"text\",\"dimensions\":2}"), 400);
        assertThat(observed).isEmpty();
        String row = "0.5,".repeat(255) + "0.5";
        reply.set(new Reply(200, "{\"embeddings\":{\"float\":[[" + row + "]]}}"));
        var result = json(
                gateway.post(
                        embed,
                        token,
                        """
                {"model":"bedrock-embed","input":"text","input_type":"search_query","dimensions":256}
                """),
                200);
        assertThat(result.at("/data/0/embedding").size()).isEqualTo(256);
        var awsEmbed = observed.remove();
        assertThat(awsEmbed.path()).isEqualTo("/model/cohere.embed-v4:0/invoke");
        assertThat(awsEmbed.body().path("input_type").asText()).isEqualTo("search_query");
        assertThat(awsEmbed.body().path("output_dimension").intValue()).isEqualTo(256);
        assertThat(awsEmbed.body().at("/embedding_types/0").asText()).isEqualTo("float");
        assertThat(usage.aggregate(team, tokenId, embedFoundry).input()).isEqualByComparingTo("105");
        assertThat(usage.aggregate(team, tokenId, embedBedrock).reported()).isZero();
        assertThat(observed).isEmpty();
        for (boolean azure : List.of(true, false)) {
            String id = azure ? embedFoundry : embedBedrock;
            String alias = azure ? "foundry-embed" : "bedrock-embed";
            String request =
                    """
                    {"model":"%s","input":"text","input_type":"search_query","dimensions":256}
                    """
                            .formatted(alias);
            var before = usage.aggregate(team, tokenId, id);
            reply.set(new Reply(
                    200,
                    """
                    {"embeddings":{"float":[[%s]]},"error":{"message":"private-vector-error"},
                     "meta":{"billed_units":{"input_tokens":99}}}
                    """
                            .formatted(row)));
            var failed = gateway.post(embed, token, request);
            assertThat(failed.statusCode()).as(alias).isEqualTo(502);
            assertThat(failed.body())
                    .contains("upstream_error")
                    .doesNotContain("private-vector-error", "azure-cohere-key");
            assertThat(observed.remove().path()).isEqualTo(azure ? foundryEmbed.path() : awsEmbed.path());
            assertThat(observed).isEmpty();
            var after = usage.aggregate(team, tokenId, id);
            assertThat(after.attempts()).isEqualTo(before.attempts() + 1);
            assertThat(after.succeeded()).isEqualTo(before.succeeded());
            assertThat(after.reported()).isEqualTo(before.reported());
            assertThat(after.input()).isEqualTo(before.input());
            assertThat(after.upstreamErrors()).isEqualTo(before.upstreamErrors() + 1);
        }

        var rankOnly = tokenRequest.deepCopy().put("name", "foundry-rank-only");
        rankOnly.putArray("allowed_model_ids").add(rankFoundry);
        var restricted = json(gateway.post("/tokens", session, rankOnly.toString()), 201);
        var limitedId = restricted.at("/token/id").textValue();
        var totals = usage.aggregate(team, tokenId, embedFoundry);
        json(gateway.post(embed, null, explicit), 401);
        json(gateway.post(embed, "invalid-credential", explicit), 401);
        json(gateway.post(embed, restricted.path("access_token").textValue(), explicit), 403);
        assertThat(observed).isEmpty();
        assertThat(usage.aggregate(team, limitedId, embedFoundry).attempts()).isZero();
        assertThat(usage.aggregate(team, tokenId, embedFoundry).attempts()).isEqualTo(totals.attempts());

        // Valid first vector followed by a malformed second one. Never return a partial batch
        // or count untrusted billed_units as a successful report.
        var malformedSecondVectors = List.of(
                "null",
                "[0.5,1.5]",
                "\"invalid!\"",
                "\"AA==\"",
                "\"AACAPw==\"",
                "\"AADAfwAAwL8=\"",
                "\"AACAfwAAgD8=\"");
        for (var element : malformedSecondVectors) {
            reply.set(new Reply(
                    200,
                    """
                    {"embeddings":{"base64":["AAAAPwAAwL8=",%s]},"meta":{"billed_units":{"input_tokens":99}}}
                    """
                            .formatted(element)));
            var failed = gateway.post(embed, token, explicit);
            assertThat(failed.statusCode()).as(element).isEqualTo(502);
            assertThat(failed.body())
                    .contains("upstream_error")
                    .doesNotContain("AAAAPwAAwL8=", "billed_units", "azure-cohere-key");
            var sent = observed.remove();
            assertThat(sent.path()).isEqualTo("/providers/cohere/v2/embed");
            assertThat(sent.body().path("texts").toString()).isEqualTo("[\"one\",\"two\"]");
            assertThat(sent.body().path("embedding_types").toString()).isEqualTo("[\"base64\"]");
            assertThat(observed).isEmpty();
        }
        var settled = usage.aggregate(team, tokenId, embedFoundry);
        assertThat(settled.attempts()).isEqualTo(totals.attempts() + malformedSecondVectors.size());
        assertThat(settled.upstreamErrors()).isEqualTo(totals.upstreamErrors() + malformedSecondVectors.size());
        assertThat(settled.succeeded()).isEqualTo(totals.succeeded());
        assertThat(settled.reported()).isEqualTo(totals.reported());
        assertThat(settled.input()).isEqualByComparingTo(totals.input());
    }

    private static String cloudAlias(
            NettyHttp1TestServer gateway,
            String session,
            String configPath,
            String provider,
            String alias,
            String providerModel,
            String capability)
            throws Exception {
        var body = OpenAiChatJson.JSON
                .createObjectNode()
                .put("name", alias)
                .put("provider_id", provider)
                .put("provider_model", providerModel)
                .put("capability", capability);
        return json(gateway.post(configPath + "/models", session, body.toString()), 201)
                .path("id")
                .asText();
    }

    private static String nativeProvider(
            NettyHttp1TestServer gateway, String session, String configPath, String adapter, String base)
            throws Exception {
        var body = OpenAiChatJson.JSON
                .createObjectNode()
                .put("name", adapter)
                .put("adapter", adapter)
                .put("base_url", base)
                .put("secret", adapter + "-key");
        var response = json(gateway.post(configPath + "/providers", session, body.toString()), 201);
        assertThat(response.path("adapter").asText()).isEqualTo(adapter);
        assertThat(response.toString()).doesNotContain(adapter + "-key");
        return response.path("id").asText();
    }

    private static void assertInputGuardrails(
            Router router,
            NettyHttp1TestServer gateway,
            LlmUsageStore usage,
            String modelPath,
            String session,
            String team,
            String modelId,
            String tokenId,
            String token,
            ConcurrentLinkedQueue<Wire> observed)
            throws Exception {
        String path = modelPath + "/" + modelId + "/chat-policy";
        String policy =
                """
                {"version":0,"cache_ttl_seconds":0,"guardrails":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"BLOCK_DOCUMENT"},
                  {"direction":"input","action":"redact","literal":"REDACT_DOCUMENT"}]}}
                """;
        var match = router.lookup("PUT", path);
        var headers =
                Map.of("authorization", List.of("Bearer " + session), "content-type", List.of("application/json"));
        var invalid = new GatewayRequest(
                "PUT",
                path,
                null,
                headers,
                policy.replaceFirst("input", "output").getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 0),
                match.pathParams());
        assertThat(match.handler().handle(invalid).status()).isEqualTo(400);
        var teamScope = new GatewayRequest(
                "PUT",
                path,
                null,
                headers,
                policy.replace("\"cache_ttl_seconds\":0,", "\"cache_ttl_seconds\":0,\"cache_scope\":\"team\",")
                        .getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 0),
                match.pathParams());
        assertThat(match.handler().handle(teamScope).status()).isEqualTo(400);
        var update = new GatewayRequest(
                "PUT",
                path,
                null,
                headers,
                policy.getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 0),
                match.pathParams());
        assertThat(match.handler().handle(update).status()).isEqualTo(200);
        assertThat(json(gateway.get(path, session), 200).path("version").longValue())
                .isOne();
        long counted = usage.aggregate(team, tokenId, modelId).attempts();
        var blocked = json(gateway.post(PATH, token, REQUEST.replace("keyword search", "BLOCK_DOCUMENT")), 422);
        assertThat(blocked.at("/error/code").stringValue(null)).isEqualTo("guardrail_blocked");
        assertThat(blocked.toString()).doesNotContain("BLOCK_DOCUMENT");
        assertThat(observed).isEmpty();
        assertThat(usage.aggregate(team, tokenId, modelId).attempts()).isEqualTo(counted);
        json(
                gateway.post(
                        PATH,
                        token,
                        REQUEST.replace("keyword search", "REDACT_DOCUMENT").replace("向量检索", "REDACT_DOCUMENT")),
                200);
        var sent = observed.remove().body();
        assertThat(sent.path("query").stringValue(null)).isEqualTo("[REDACTED]");
        assertThat(sent.at("/documents/0").stringValue(null)).isEqualTo("[REDACTED]");
        assertThat(observed).isEmpty();
    }

    private static void assertRerankReviewPolicyChange(
            LlmScreeningWireTest.Fixture review,
            LlmRegistry registry,
            NettyHttp1TestServer gateway,
            LlmUsageStore usage,
            String path,
            String session,
            String team,
            String modelId,
            String tokenId,
            String token,
            ConcurrentLinkedQueue<Wire> observed)
            throws Exception {
        var command = OpenAiChatJson.JSON
                .createObjectNode()
                .put("version", 1)
                .put("cache_ttl_seconds", 0)
                .putNull("guardrails");
        var external = LlmScreeningServiceTest.policy("custom")
                .put("endpoint", "https://127.0.0.1/v1/review")
                .put("credential", "review-only-key")
                .put("include_model", true);
        command.set("external_guardrails", external);
        json(gateway.put(path, session, command.toString()), 400);
        assertThat(review.sent).isEmpty();
        external.put("direction", "input");
        json(gateway.put(path, session, command.toString()), 400);
        assertThat(review.sent).isEmpty();
        external.remove("output_fail_open");
        var saved = json(gateway.put(path, session, command.toString()), 200);
        assertThat(saved.path("version").longValue()).isEqualTo(2);
        assertThat(saved.toString()).doesNotContain("review-only-key");
        long before = usage.aggregate(team, tokenId, modelId).attempts();
        review.reply = request -> "{\"decision\":\"block\"}";
        json(gateway.post(PATH, null, REQUEST), 401);
        assertThat(review.sent).isEmpty();
        var blocked = json(gateway.post(PATH, token, REQUEST), 422);
        assertThat(blocked.toString()).doesNotContain("review-only-key", "向量检索", "keyword search");
        assertThat(review.sent).hasSize(1);
        assertThat(review.sent.getFirst().json().path("model").textValue()).isEqualTo("rank");
        assertThat(review.sent.getFirst().json().path("segments").toString())
                .isEqualTo("[\"向量检索\",\"keyword search\",\"vector index\"]");
        assertThat(review.sent.getFirst().auth()).isEqualTo("Bearer review-only-key");
        assertThat(review.sent.getFirst().body()).doesNotContain(token, session, "private-model", "primary");
        assertThat(observed).isEmpty();
        review.reply = request -> {
            try {
                registry.replaceChatPolicy(
                        registry.model(team, modelId).orElseThrow(), new LlmRegistry.ChatPolicy(2, null, 0));
            } catch (java.sql.SQLException failure) {
                throw new AssertionError(failure);
            }
            return "{\"decision\":\"allow\"}";
        };
        var stale = json(gateway.post(PATH, token, REQUEST), 409);
        assertThat(stale.at("/error/code").textValue()).isEqualTo("chat_policy_changed");
        assertThat(review.sent).hasSize(2);
        assertThat(observed).isEmpty();
        assertThat(usage.aggregate(team, tokenId, modelId).attempts()).isEqualTo(before);
        json(gateway.post(PATH, token, REQUEST), 200);
        assertWire(observed.remove(), "/v1/rerank", "primary", "private-model", 1);
        assertThat(observed).isEmpty();
        assertThat(review.sent).hasSize(2);
        assertThat(usage.aggregate(team, tokenId, modelId).attempts()).isEqualTo(before + 1);
    }

    private static void assertRoutingSignals(
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            JdbcLlmQuotaStore quotas,
            String team,
            String modelId,
            String tokenId,
            String providerId,
            List<LlmRegistry.Target> targets,
            NettyHttp1TestServer gateway,
            String token,
            ConcurrentLinkedQueue<Wire> observed)
            throws Exception {
        registry.replaceFallbacks(
                team, modelId, new LlmRegistry.Fallbacks(2, targets, LlmRegistry.RoutingStrategy.LEAST_LATENCY, 1));
        var latencyRoutes = registry.candidates(tokenId, team, "rank");
        assertThat(registry.routingSignals(latencyRoutes, LlmRoutingSignal.Kind.RERANK, false)
                        .get(providerId)
                        .latencyNanos())
                .isPositive();
        assertThat(registry.routingSignals(latencyRoutes, LlmRoutingSignal.Kind.EMBEDDINGS, false)
                        .get(providerId)
                        .latencyNanos())
                .isNull();

        registry.replaceFallbacks(
                team, modelId, new LlmRegistry.Fallbacks(3, targets, LlmRegistry.RoutingStrategy.LEAST_BUSY, 1));
        quotas.replace(team, LlmQuotaStore.Scope.CALLER, tokenId, 0, new LlmQuotaStore.Limits(null, 1L, null, null));
        var loadRoutes = registry.candidates(tokenId, team, "rank");
        var model = registry.model(team, modelId).orElseThrow();
        var pending = new LlmUsageStore.Key(id(), 1);
        var attempt = new LlmRoutingSignal.Attempt(
                LlmRoutingSignal.Kind.RERANK, loadRoutes.getFirst().providerVersion(), 30_000, null);
        assertThat(usage.beginRouted(
                        pending, tokenId, model, false, System.currentTimeMillis(), 30_000, false, attempt))
                .isTrue();
        try {
            assertThat(registry.routingSignals(loadRoutes, LlmRoutingSignal.Kind.RERANK, false)
                            .get(providerId)
                            .inFlight())
                    .isOne();
            assertThat(registry.routingSignals(loadRoutes, LlmRoutingSignal.Kind.EMBEDDINGS, false)
                            .get(providerId)
                            .inFlight())
                    .isZero();
            json(gateway.post(PATH, token, REQUEST), 429);
            assertThat(observed).isEmpty();
        } finally {
            usage.finish(pending, PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED, null, 1, null);
        }
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("Response %s", response.body()).isEqualTo(status);
        return OpenAiChatJson.JSON.readTree(response.body());
    }

    private static void assertWire(Wire wire, String path, String credential, String model, int topN) {
        assertThat(wire.path()).isEqualTo(path);
        assertThat(wire.method()).isEqualTo("POST");
        assertThat(wire.authorization()).containsExactly("Bearer " + credential);
        assertThat(wire.body().path("model").asText()).isEqualTo(model);
        assertThat(wire.body().path("query").asText()).isEqualTo("向量检索");
        assertThat(wire.body().path("documents").toString()).isEqualTo("[\"keyword search\",\"vector index\"]");
        assertThat(wire.body().path("top_n").intValue()).isEqualTo(topN);
    }

    private static LlmSpendStore.Price price(String input, String output) {
        return new LlmSpendStore.Price(
                LlmSpendStore.Currency.USD, new BigDecimal(input), null, new BigDecimal(output), BigDecimal.ONE);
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

    private record Wire(String path, String method, List<String> authorization, JsonNode body) {}

    private record Reply(int status, String body) {}
}
