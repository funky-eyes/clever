package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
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
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmRegistry.Capability.RESPONSES;
import static icu.funkye.clever.llm.LlmRegistry.Capability.RESPONSES_AUTO;
import static icu.funkye.clever.llm.LlmRegistry.Capability.RESPONSES_BRIDGE;
import static icu.funkye.clever.llm.LlmRegistry.Capability.RESPONSES_STATE;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class AzureOpenAiResponsesTest {
    private static final String ROUTE = "/v1/responses";
    private static final String TENANT = "11111111-1111-1111-1111-111111111111";
    private static final String ENTRA =
            """
            {"tenant_id":"%s","client_id":"22222222-2222-2222-2222-222222222222","client_secret":"fixture+secret"}
            """
                    .formatted(TENANT)
                    .strip();
    private static final String REQUEST =
            """
            {"model":"alias","input":[{"role":"user","content":[{"type":"input_text","text":"你好"}]}],
            "tools":[{"type":"function","name":"lookup","parameters":{"type":"object"}}],
            "parallel_tool_calls":false,"tool_choice":"auto","store":false,"stream":false,
            "reasoning":{"effort":"high","summary":"auto"},"include":["reasoning.encrypted_content"],
            "prompt_cache_key":"local-private","client_metadata":{"id":"session-private"}}
            """;

    @Test
    void rejectsMalformedProviderSecretsBeforeRegistryChanges() throws Exception {
        try (var fixture = new AzureOpenAiMediaContractTest.Fixture()) {
            String root = "/teams/" + fixture.team + "/llm/providers";
            var body = JSON.createObjectNode()
                    .put("name", "azure")
                    .put("adapter", AzureOpenAi.ADAPTER)
                    .put("base_url", fixture.origin);
            for (String field : List.of("tenant_id", "client_id", "client_secret")) {
                var invalid = ((tools.jackson.databind.node.ObjectNode) JSON.readTree(ENTRA)).put(field, false);
                var response = fixture.gateway.post(
                        root,
                        fixture.session,
                        body.put("secret", invalid.toString()).toString());
                assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
                assertThat(response.body()).doesNotContain("fixture+secret", TENANT);
                assertThat(fixture.registry.providers(fixture.team, "", 10)).isEmpty();
            }
            var accepted = fixture.gateway.post(
                    root, fixture.session, body.put("secret", ENTRA).toString());
            assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
            assertThat(accepted.body()).doesNotContain("fixture+secret", TENANT);
            assertThat(fixture.registry.providers(fixture.team, "", 10)).hasSize(1);
            assertThat(fixture.observed).isEmpty();
        }
    }

    @Test
    void enablesOnlyExplicitStatelessAzureNativeTargetsAndKeepsAutomaticChat() {
        var input = OpenAiResponses.request(REQUEST.getBytes(StandardCharsets.UTF_8));
        String wire = AzureOpenAi.ADAPTER;
        String base = "https://deployment.openai.azure.com";
        assertThat(LlmRegistry.supportsModel(wire, RESPONSES, "safe-deployment"))
                .isTrue();
        assertThat(LlmRegistry.supportsModel(wire, RESPONSES, "../deployment")).isFalse();
        assertThat(LlmRegistry.supports(wire, RESPONSES_STATE)).isFalse();
        assertThat(LlmResponsesSurface.NATIVE.supports(RESPONSES_AUTO, wire, "deployment"))
                .isTrue();
        assertThat(LlmResponsesSurface.NATIVE.supports(RESPONSES_AUTO, "anthropic", "claude"))
                .isFalse();
        assertThat(OpenAiApi.responsesBridge(RESPONSES, wire, base, LlmResponsesSurface.AUTO, input))
                .isFalse();
        assertThat(OpenAiApi.responsesBridge(RESPONSES_AUTO, wire, base, LlmResponsesSurface.NATIVE, input))
                .isFalse();
        assertThat(OpenAiApi.responsesBridge(RESPONSES_AUTO, wire, base, LlmResponsesSurface.AUTO, input))
                .isTrue();
        assertThat(OpenAiApi.responsesBridge(RESPONSES_BRIDGE, wire, base, LlmResponsesSurface.AUTO, input))
                .isTrue();
    }

    @ParameterizedTest
    @CsvSource({"'', false, false", "?api-version=2025-01-01-preview, false, true", "?api-version=v1, true, false"})
    @Timeout(30)
    void routesOnlyNativeResponsesAndMetersEveryAttempt(String query, boolean entra, boolean override)
            throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        try (var provider = new Provider();
                var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, timeout);
                var adapter = new OpenAiChatAdapter(
                        transport,
                        timeout,
                        65536,
                        65536,
                        PlatformRuntimeMetrics.disabled(),
                        new JdbcLlmUsageStore(db),
                        new AzureOpenAi(transport, provider.origin))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("azure-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("azure-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var target = new LlmRegistry.Provider(
                    id(), team, "azure", provider.origin + query, AzureOpenAi.ADAPTER, true, true, 0);
            registry.createProvider(target, entra ? ENTRA : "fixture-key");
            var model = new LlmRegistry.Model(
                    id(), team, "alias", target.id(), "deployment", true, 0, override ? RESPONSES_AUTO : RESPONSES);
            registry.createModel(model);
            if (override) {
                var policy = registry.fallbacks(team, model.id());
                registry.replaceFallbacks(
                        team,
                        model.id(),
                        new LlmRegistry.Fallbacks(
                                0,
                                List.of(),
                                policy.strategy(),
                                policy.primaryWeight(),
                                policy.retryPolicy(),
                                policy.healthPolicy(),
                                policy.primaryPriorityTier(),
                                policy.routingTags(),
                                policy.timeouts(),
                                new LlmResponsesSurface.Policy(LlmResponsesSurface.NATIVE, Map.of()),
                                policy.primaryNetworks(),
                                policy.effortMappings(),
                                policy.instructionPolicies()));
            }
            var jwt = new LocalJwtService(Optional.of("azure-responses-issuer-testing-at-least-32-bytes"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner.id(), id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(token, Set.of(model.id()));
            String bearer = jwt.issueApiToken(token);
            var router = new Router();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, 65536).register(router);
            try (var gateway = new NettyHttp1TestServer(router)) {
                for (String bad : List.of(
                        REQUEST.replace("\"store\":false", "\"store\":true"),
                        REQUEST.replace("\"store\":false", "\"previous_response_id\":\"resp_x\""),
                        REQUEST.replace("\"model\":\"alias\"", "\"model\":\"missing\""))) {
                    assertThat(gateway.post(ROUTE, bearer, bad).statusCode()).isIn(400, 403);
                }
                assertThat(provider.calls).isEmpty();
                assertThat(provider.exchanges).isEmpty();
                var json = gateway.post(ROUTE, bearer, REQUEST, Map.of("api-key", List.of("injected")));
                assertThat(json.statusCode()).as(json.body()).isEqualTo(200);
                var body = JSON.readTree(json.body());
                assertThat(body.path("model").stringValue(null)).isEqualTo("alias");
                assertThat(body.at("/output/0/name").stringValue(null)).isEqualTo("lookup");
                assertThat(body.at("/usage/total_tokens").intValue()).isEqualTo(7);
                assertThat(json.body()).doesNotContain("private-provider", "deployment", "fixture-key");
                provider.verify(entra, false);
                attempt(adapter, team, json, "SUCCESS", false);
                String streaming = REQUEST.replace("\"stream\":false", "\"stream\":true");
                var stream = gateway.post(ROUTE, bearer, streaming);
                assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
                assertThat(stream.body())
                        .contains(
                                "event: response.created",
                                "event: response.completed",
                                "\"model\":\"alias\"",
                                "\"total_tokens\":7")
                        .doesNotContain("private-provider", "deployment");
                provider.verify(entra, true);
                attempt(adapter, team, stream, "SUCCESS", true);
                provider.malformed = true;
                var malformed = gateway.post(ROUTE, bearer, REQUEST);
                assertThat(malformed.statusCode()).as(malformed.body()).isEqualTo(502);
                assertThat(malformed.body()).contains("upstream_error").doesNotContain("private-provider");
                provider.verify(entra, false);
                attempt(adapter, team, malformed, "UPSTREAM_ERROR", false);
                var brokenStream = gateway.post(ROUTE, bearer, streaming);
                assertThat(brokenStream.statusCode()).isEqualTo(200);
                assertThat(brokenStream.body())
                        .contains("event: response.created", "event: error", "upstream_error")
                        .doesNotContain("private-provider", "event: response.completed", "total_tokens");
                provider.verify(entra, true);
                attempt(adapter, team, brokenStream, "UPSTREAM_ERROR", true);
                provider.malformed = false;
                if (entra) {
                    provider.failMint = true;
                    var denied = gateway.post(ROUTE, bearer, REQUEST);
                    assertThat(denied.statusCode()).as(denied.body()).isEqualTo(502);
                    assertThat(denied.body()).doesNotContain("private-identity", "fixture", "minted");
                    assertThat(provider.calls).isEmpty();
                    assertThat(provider.exchanges).hasSize(1);
                    attempt(adapter, team, denied, "UPSTREAM_ERROR", false);
                    provider.exchanges.clear();
                    provider.failMint = false;
                    provider.onMint.set(() -> {
                        registry.updateProvider(target, true, "rotated-key");
                        return null;
                    });
                    var stale = gateway.post(ROUTE, bearer, REQUEST);
                    assertThat(stale.statusCode()).as(stale.body()).isEqualTo(403);
                    assertThat(stale.body()).doesNotContain("fixture", "rotated");
                    assertThat(provider.exchanges).hasSize(1);
                    assertThat(provider.calls).isEmpty();
                    provider.exchanges.clear();
                    var fresh = gateway.post(ROUTE, bearer, REQUEST);
                    assertThat(fresh.statusCode()).isEqualTo(200);
                    assertThat(provider.calls.remove().keys()).containsExactly("rotated-key");
                    assertThat(provider.calls).isEmpty();
                }
                var quotas = new JdbcLlmQuotaStore(db);
                quotas.replace(
                        team, LlmQuotaStore.Scope.MODEL, model.id(), 0, new LlmQuotaStore.Limits(1L, null, null, null));
                assertThat(gateway.post(ROUTE, bearer, REQUEST).statusCode()).isEqualTo(200);
                provider.calls.remove();
                provider.exchanges.clear();
                assertThat(gateway.post(ROUTE, bearer, REQUEST).statusCode()).isEqualTo(429);
                assertThat(provider.exchanges).isEmpty();
                assertThat(provider.calls).isEmpty();
            }
        }
    }

    private static void attempt(
            OpenAiChatAdapter adapter, String team, HttpResponse<String> response, String outcome, boolean stream)
            throws Exception {
        String requestId = response.headers().firstValue("x-clever-request-id").orElseThrow();
        var attempts = adapter.usageStore().diagnostics(team, requestId);
        // Terminal SSE bytes can reach the client before the existing attempt is settled.
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (stream
                && attempts.size() == 1
                && "pending".equals(attempts.getFirst().outcome())
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
            attempts = adapter.usageStore().diagnostics(team, requestId);
        }
        assertThat(attempts).singleElement().satisfies(attempt -> {
            assertThat(attempt.operation()).isEqualTo("RESPONSES");
            assertThat(attempt.streaming()).isEqualTo(stream);
            assertThat(attempt.outcome()).isEqualTo(outcome);
            if (outcome.equals("SUCCESS")) {
                assertThat(attempt.inputTokens()).isEqualTo(5L);
                assertThat(attempt.outputTokens()).isEqualTo(2L);
            } else {
                assertThat(attempt.inputTokens()).isNull();
                assertThat(attempt.outputTokens()).isNull();
            }
        });
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private record Call(String path, List<String> keys, List<String> authorization, String accept, JsonNode body) {}

    private static final class Provider implements AutoCloseable {
        private final HttpServer server;
        final URI origin;
        final LinkedBlockingQueue<Call> calls = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> exchanges = new LinkedBlockingQueue<>();
        final AtomicReference<Callable<Void>> onMint = new AtomicReference<>();
        volatile boolean malformed;
        volatile boolean failMint;

        Provider() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            server.createContext("/", this::receive);
            server.start();
        }

        private void receive(HttpExchange exchange) throws IOException {
            try (exchange) {
                var path = exchange.getRequestURI().toString();
                var bytes = exchange.getRequestBody().readAllBytes();
                if (path.equals("/" + TENANT + "/oauth2/v2.0/token")) {
                    exchanges.add(new String(bytes, StandardCharsets.UTF_8));
                    if (failMint) {
                        reply(exchange, "application/json", "{\"error\":\"private-identity\"}");
                        return;
                    }
                    var action = onMint.getAndSet(null);
                    if (action != null) {
                        try {
                            action.call();
                        } catch (Exception failure) {
                            throw new IOException(failure);
                        }
                    }
                    reply(
                            exchange,
                            "application/json",
                            "{\"access_token\":\"minted\",\"token_type\":\"Bearer\",\"expires_in\":60}");
                    return;
                }
                var headers = exchange.getRequestHeaders();
                var body = JSON.readTree(bytes);
                calls.add(new Call(
                        path,
                        headers.getOrDefault("api-key", List.of()),
                        headers.getOrDefault("Authorization", List.of()),
                        headers.getFirst("Accept"),
                        body));
                var envelope = JSON.createObjectNode()
                        .put("id", "resp_x")
                        .put("object", "response")
                        .put("created_at", 1)
                        .put("model", "deployment")
                        .put("status", "in_progress")
                        .put("private", "private-provider");
                var output = envelope.putArray("output");
                String created = frame("response.created", 0, "\"response\":" + envelope);
                envelope.put("status", "completed");
                envelope.putObject("usage")
                        .put("input_tokens", 5)
                        .put("output_tokens", 2)
                        .put("total_tokens", 7);
                if (malformed) envelope.putObject("error").put("message", "private-provider");
                var item = output.addObject()
                        .put("id", "fc_lookup")
                        .put("type", "function_call")
                        .put("status", "in_progress")
                        .put("call_id", "call_x")
                        .put("name", "lookup")
                        .put("arguments", "");
                String added = frame("response.output_item.added", 1, "\"output_index\":0,\"item\":" + item);
                item.put("status", "completed").put("arguments", "{}");
                if (body.path("stream").asBoolean(false)) {
                    String itemId = "\"item_id\":\"fc_lookup\",\"output_index\":0,";
                    reply(
                            exchange,
                            "text/event-stream",
                            created
                                    + added
                                    + frame("response.function_call_arguments.delta", 2, itemId + "\"delta\":\"{}\"")
                                    + frame(
                                            "response.function_call_arguments.done",
                                            3,
                                            itemId + "\"name\":\"lookup\",\"arguments\":\"{}\"")
                                    + frame("response.output_item.done", 4, "\"output_index\":0,\"item\":" + item)
                                    + frame("response.completed", 5, "\"response\":" + envelope));
                } else reply(exchange, "application/json", envelope.toString());
            }
        }

        private static String frame(String type, int sequence, String fields) {
            return "event: " + type + "\ndata: {\"type\":\"" + type + "\",\"sequence_number\":" + sequence + ","
                    + fields + "}\n\n";
        }

        private static void reply(HttpExchange exchange, String type, String body) throws IOException {
            var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", type);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        void verify(boolean entra, boolean streaming) {
            assertThat(calls).hasSize(1);
            var call = calls.remove();
            assertThat(call.path()).isEqualTo("/openai/v1/responses");
            assertThat(call.accept()).isEqualTo(streaming ? "text/event-stream" : "application/json");
            if (entra) {
                assertThat(exchanges).hasSize(1);
                assertThat(exchanges.remove())
                        .contains(
                                "client_secret=fixture%2Bsecret",
                                "scope=https%3A%2F%2Fcognitiveservices.azure.com%2F.default");
                assertThat(call.keys()).isEmpty();
                assertThat(call.authorization()).containsExactly("Bearer minted");
            } else {
                assertThat(exchanges).isEmpty();
                assertThat(call.authorization()).isEmpty();
                assertThat(call.keys()).containsExactly("fixture-key");
            }
            assertThat(call.body().path("model").stringValue(null)).isEqualTo("deployment");
            assertThat(call.body().path("store").booleanValue()).isFalse();
            assertThat(call.body().at("/reasoning/effort").stringValue(null)).isEqualTo("high");
            assertThat(call.body().at("/input/0/content/0/text").stringValue(null))
                    .isEqualTo("你好");
            assertThat(call.body().at("/tools/0/name").stringValue(null)).isEqualTo("lookup");
            assertThat(call.body().propertyNames())
                    .doesNotContain("client_metadata", "prompt_cache_key", "include", "messages");
        }

        public void close() {
            server.stop(0);
        }
    }
}
