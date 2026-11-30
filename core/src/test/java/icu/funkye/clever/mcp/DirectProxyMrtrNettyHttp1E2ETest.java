package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcDirectProxyMrtrStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Production Netty HTTP/1 -> JWT -> Direct Proxy -> upstream with a shared encrypted MRTR CAS. */
class DirectProxyMrtrNettyHttp1E2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String PROTOCOL = "2026-07-28";
    private static final String UPSTREAM_STATE = "private-interactive-request-state";
    private static final String JWT_SECRET = "mrtr-netty-jwt-secret-must-be-at-least-32-characters";

    @Test
    void continuationUsesOriginalArgumentsForOwnershipAndTransformedArgumentsOnWire() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var plugin = new icu.funkye.clever.plugins.CleverPlugin() {
            @Override
            public String name() {
                return "mrtr-transform";
            }

            @Override
            public Set<icu.funkye.clever.plugins.PluginHook> hooks() {
                return Set.of(icu.funkye.clever.plugins.PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public icu.funkye.clever.plugins.PluginDecision onToolPreInvoke(
                    icu.funkye.clever.plugins.ToolPreInvokeContext context) {
                ObjectNode transformed = (ObjectNode) context.arguments().deepCopy();
                transformed.put("value", 99);
                return icu.funkye.clever.plugins.PluginDecision.allow(transformed);
            }
        };
        try (HttpClient http = HttpClient.newHttpClient();
                Upstream backend = new Upstream(calls);
                PluginPipeline pipeline = new PluginPipeline(
                        new icu.funkye.clever.plugins.PluginRegistry(true, List.of(plugin)),
                        new icu.funkye.clever.plugins.PluginExecutionSettings(Duration.ofSeconds(5)))) {
            var gateway = new AtomicReference<>(gateway(backend.url()));
            Auth auth = auth();
            String key = Base64.getEncoder()
                    .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            var coordinator = new DirectProxyMrtrCoordinator(
                    new JdbcDirectProxyMrtrStore(database("mrtr_policy"), SecretCipher.fromBase64(Optional.of(key))),
                    Duration.ofSeconds(60));
            try (var netty = new NettyHttp1TestServer(router(gateway, http, auth.service(), coordinator, pipeline))) {
                ObjectNode original = JSON.createObjectNode().put("name", "interactive");
                original.putObject("arguments").put("value", 1);
                var opening = netty.post("/mcp", auth.bearer(), rpc(original), headers());
                String handle = JSON.readTree(opening.body())
                        .path("result")
                        .path("requestState")
                        .asText();
                assertThat(UUID.fromString(handle).version()).isEqualTo(4);
                assertThat(backend.lastArguments.get().path("value").asInt()).isEqualTo(99);
                ObjectNode continuation = original.deepCopy().put("requestState", handle);
                continuation
                        .putObject("inputResponses")
                        .putObject("roots-1")
                        .putArray("roots")
                        .addObject()
                        .put("uri", "file:///tmp/allowed-root");
                ObjectNode altered = continuation.deepCopy();
                altered.withObject("arguments").put("value", 2);
                assertRpcCode(netty.post("/mcp", auth.bearer(), rpc(altered), headers()), -32602);
                assertThat(calls).hasValue(1);
                var completed = netty.post("/mcp", auth.bearer(), rpc(continuation), headers());
                assertThat(JSON.readTree(completed.body())
                                .path("result")
                                .path("resultType")
                                .asText())
                        .isEqualTo("complete");
                assertThat(backend.lastArguments.get().path("value").asInt()).isEqualTo(99);
                assertThat(calls).hasValue(2);
                assertRpcCode(netty.post("/mcp", auth.bearer(), rpc(continuation), headers()), -32602);
                assertThat(calls).hasValue(2);
            }
        }
    }

    @Test
    @Timeout(30)
    void crossInstanceRetryHidesPrivateStateAndConsumesLocalHandleExactlyOnce() throws Exception {
        AtomicInteger toolCalls = new AtomicInteger();
        try (HttpClient http = HttpClient.newHttpClient();
                Upstream backend = new Upstream(toolCalls)) {
            AtomicReference<GatewayRecord> gateway = new AtomicReference<>(gateway(backend.url()));
            Auth auth = auth();
            JdbcDataSource ds = database("mrtr_netty");
            String encodedKey = Base64.getEncoder()
                    .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            DirectProxyMrtrCoordinator coordinatorA = new DirectProxyMrtrCoordinator(
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(encodedKey))),
                    Duration.ofSeconds(60));
            DirectProxyMrtrCoordinator coordinatorB = new DirectProxyMrtrCoordinator(
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(encodedKey))),
                    Duration.ofSeconds(60));
            try (NettyHttp1TestServer nettyA =
                            new NettyHttp1TestServer(router(gateway, http, auth.service(), coordinatorA));
                    NettyHttp1TestServer nettyB =
                            new NettyHttp1TestServer(router(gateway, http, auth.service(), coordinatorB))) {
                ObjectNode firstParams = JSON.createObjectNode().put("name", "interactive");
                firstParams.putObject("arguments").put("value", 1);
                HttpResponse<String> first = nettyA.post("/mcp", auth.bearer(), rpc(firstParams), headers());
                assertThat(first.statusCode()).isEqualTo(200);
                JsonNode result = JSON.readTree(first.body()).path("result");
                assertThat(result.path("resultType").asText()).isEqualTo("input_required");
                String localState = result.path("requestState").asText();
                assertThat(UUID.fromString(localState).version()).isEqualTo(4);
                assertThat(result.path("inputRequests")
                                .path("roots-1")
                                .path("method")
                                .asText())
                        .isEqualTo("roots/list");
                assertThat(first.body()).doesNotContain(UPSTREAM_STATE, backend.url());
                assertThat(toolCalls).hasValue(1);

                ObjectNode retry = firstParams.deepCopy();
                retry.put("requestState", localState);
                retry.putObject("inputResponses")
                        .putObject("roots-1")
                        .putArray("roots")
                        .addObject()
                        .put("uri", "file:///tmp/allowed-root");

                GatewayRecord original = gateway.get();
                gateway.set(new GatewayRecord(
                        original.id(),
                        original.name(),
                        original.url(),
                        original.transport(),
                        original.authType(),
                        original.oauthConfig(),
                        false,
                        original.visibility(),
                        original.teamId(),
                        original.ownerId(),
                        original.addHeaders(),
                        original.removeHeaders(),
                        original.createdAt(),
                        original.updatedAt() + 1,
                        original.version() + 1,
                        original.toolCount(),
                        original.promptCount(),
                        original.resourceCount(),
                        original.mode()));
                HttpResponse<String> revoked = nettyB.post("/mcp", auth.bearer(), rpc(retry), headers());
                assertRpcCode(revoked, -32601);
                assertThat(toolCalls).hasValue(1);
                gateway.set(original);

                ObjectNode altered = retry.deepCopy();
                altered.withObject("arguments").put("value", 2);
                HttpResponse<String> differentArgs = nettyB.post("/mcp", auth.bearer(), rpc(altered), headers());
                assertRpcCode(differentArgs, -32602);
                assertThat(toolCalls).hasValue(1);
                assertThat(differentArgs.body()).doesNotContain(UPSTREAM_STATE);

                HttpResponse<String> completed = nettyB.post("/mcp", auth.bearer(), rpc(retry), headers());
                assertThat(completed.statusCode()).isEqualTo(200);
                JsonNode done = JSON.readTree(completed.body()).path("result");
                assertThat(done.path("resultType").asText()).isEqualTo("complete");
                assertThat(done.path("content").path(0).path("text").asText()).isEqualTo("resumed-ok");
                assertThat(completed.body()).doesNotContain(UPSTREAM_STATE, backend.url());
                assertThat(toolCalls).hasValue(2);

                HttpResponse<String> replay = nettyA.post("/mcp", auth.bearer(), rpc(retry), headers());
                assertRpcCode(replay, -32602);
                assertThat(toolCalls).hasValue(2);
                assertThat(replay.body()).doesNotContain(UPSTREAM_STATE);

                // A trusted upstream can reflect its private state in a
                // JSON-RPC error; never propagate that remote error text to
                // an MCP client holding only the local opaque state handle.
                ObjectNode failingCall = JSON.createObjectNode().put("name", "interactive");
                failingCall.putObject("arguments").put("fail", true);
                HttpResponse<String> secondOpening = nettyA.post("/mcp", auth.bearer(), rpc(failingCall), headers());
                assertThat(secondOpening.statusCode()).isEqualTo(200);
                String failureHandle = JSON.readTree(secondOpening.body())
                        .path("result")
                        .path("requestState")
                        .asText();
                assertThat(UUID.fromString(failureHandle).version()).isEqualTo(4);
                ObjectNode failingRetry = failingCall.deepCopy();
                failingRetry.put("requestState", failureHandle);
                failingRetry
                        .putObject("inputResponses")
                        .putObject("roots-1")
                        .putArray("roots")
                        .addObject()
                        .put("uri", "file:///tmp/allowed-root");
                HttpResponse<String> redacted = nettyB.post("/mcp", auth.bearer(), rpc(failingRetry), headers());
                assertRpcCode(redacted, -32001);
                assertThat(redacted.body()).doesNotContain(UPSTREAM_STATE, backend.url());
                assertThat(toolCalls).hasValue(4);

                HttpResponse<String> noReplay = nettyA.post("/mcp", auth.bearer(), rpc(failingRetry), headers());
                assertRpcCode(noReplay, -32602);
                assertThat(toolCalls).hasValue(4);
            }
        }
    }

    /**
     * A successful first continuation may itself return input_required.
     * It must issue a new local state ID without reviving or sharing the
     * already consumed ID from round one.
     */
    @Test
    @Timeout(30)
    void twoConsecutiveInputRequiredRoundsUseFreshOneUseHandlesAcrossReplicas() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        try (HttpClient http = HttpClient.newHttpClient();
                Upstream backend = new Upstream(upstreamCalls, true)) {
            AtomicReference<GatewayRecord> gateway = new AtomicReference<>(gateway(backend.url()));
            Auth auth = auth();
            JdbcDataSource ds = database("mrtr_two_rounds");
            String key = Base64.getEncoder()
                    .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            DirectProxyMrtrCoordinator coordinatorA = new DirectProxyMrtrCoordinator(
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key))),
                    Duration.ofSeconds(60));
            DirectProxyMrtrCoordinator coordinatorB = new DirectProxyMrtrCoordinator(
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key))),
                    Duration.ofSeconds(60));

            try (NettyHttp1TestServer nettyA =
                            new NettyHttp1TestServer(router(gateway, http, auth.service(), coordinatorA));
                    NettyHttp1TestServer nettyB =
                            new NettyHttp1TestServer(router(gateway, http, auth.service(), coordinatorB))) {
                ObjectNode original = JSON.createObjectNode().put("name", "interactive");
                original.putObject("arguments").put("number", 42);

                HttpResponse<String> opening = nettyA.post("/mcp", auth.bearer(), rpc(original), headers());
                assertThat(opening.statusCode()).isEqualTo(200);
                JsonNode result1 = JSON.readTree(opening.body()).path("result");
                assertThat(result1.path("resultType").asText()).isEqualTo("input_required");
                assertThat(result1.path("inputRequests")
                                .path("roots-1")
                                .path("method")
                                .asText())
                        .isEqualTo("roots/list");
                String local1 = result1.path("requestState").asText();
                assertThat(UUID.fromString(local1).version()).isEqualTo(4);
                assertThat(opening.body()).doesNotContain(UPSTREAM_STATE);
                assertThat(upstreamCalls).hasValue(1);

                ObjectNode retry1 = original.deepCopy();
                retry1.put("requestState", local1);
                retry1.putObject("inputResponses")
                        .putObject("roots-1")
                        .putArray("roots")
                        .addObject()
                        .put("uri", "file:///tmp/allowed-root");
                HttpResponse<String> next = nettyB.post("/mcp", auth.bearer(), rpc(retry1), headers());
                assertThat(next.statusCode()).isEqualTo(200);
                JsonNode result2 = JSON.readTree(next.body()).path("result");
                assertThat(result2.path("resultType").asText()).isEqualTo("input_required");
                assertThat(result2.path("inputRequests")
                                .path("roots-2")
                                .path("method")
                                .asText())
                        .isEqualTo("roots/list");
                String local2 = result2.path("requestState").asText();
                assertThat(local2).isNotEqualTo(local1);
                assertThat(UUID.fromString(local2).version()).isEqualTo(4);
                assertThat(next.body()).doesNotContain(UPSTREAM_STATE, local1);
                assertThat(upstreamCalls).hasValue(2);

                // Round one stays spent even after round two has been issued.
                HttpResponse<String> firstReplay = nettyA.post("/mcp", auth.bearer(), rpc(retry1), headers());
                assertRpcCode(firstReplay, -32602);
                assertThat(upstreamCalls).hasValue(2);

                ObjectNode retry2 = original.deepCopy();
                retry2.put("requestState", local2);
                retry2.putObject("inputResponses")
                        .putObject("roots-2")
                        .putArray("roots")
                        .addObject()
                        .put("uri", "file:///tmp/allowed-root");
                HttpResponse<String> completed = nettyA.post("/mcp", auth.bearer(), rpc(retry2), headers());
                assertThat(completed.statusCode()).isEqualTo(200);
                JsonNode done = JSON.readTree(completed.body()).path("result");
                assertThat(done.path("resultType").asText()).isEqualTo("complete");
                assertThat(done.path("content").path(0).path("text").asText()).isEqualTo("resumed-ok");
                assertThat(completed.body()).doesNotContain(UPSTREAM_STATE, local1, local2, backend.url());
                assertThat(upstreamCalls).hasValue(3);

                HttpResponse<String> secondReplay = nettyB.post("/mcp", auth.bearer(), rpc(retry2), headers());
                assertRpcCode(secondReplay, -32602);
                assertThat(upstreamCalls).hasValue(3);
            }
        }
    }

    private static Router router(
            AtomicReference<GatewayRecord> current,
            HttpClient http,
            AuthService auth,
            DirectProxyMrtrCoordinator coordinator) {
        return router(current, http, auth, coordinator, PluginPipeline.disabled());
    }

    private static Router router(
            AtomicReference<GatewayRecord> current,
            HttpClient http,
            AuthService auth,
            DirectProxyMrtrCoordinator coordinator,
            PluginPipeline pipeline) {
        RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(),
                new Class<?>[] {RegistryStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getGatewayPreviewMetadata" ->
                        Optional.ofNullable(current.get()).map(GatewayPreviewMetadata::from);
                    case "getGateway" -> Optional.ofNullable(current.get());
                    default ->
                        throw new AssertionError("MRTR must not look up cached Tool catalog: " + method.getName());
                });
        TaskStore unavailable = (TaskStore) Proxy.newProxyInstance(
                TaskStore.class.getClassLoader(), new Class<?>[] {TaskStore.class}, (proxy, method, args) -> {
                    if ("available".equals(method.getName())) return false;
                    throw new AssertionError("MRTR must not access asynchronous Task records");
                });
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        McpUpstreamClient upstream = UpstreamTestAccess.mcpClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                registry,
                upstream,
                unavailable,
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                pipeline,
                true,
                false,
                coordinator);
        Router router = new Router();
        router.post("/mcp", new McpGatewayHandler(service, auth, true));
        return router;
    }

    private static Auth auth() throws Exception {
        JdbcDataSource ds = database("mrtr_auth");
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("mrtr-netty-admin", null, null, "hash", true, List.of());
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth =
                new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(ds), identities, sessions);
        long epoch = Instant.now().getEpochSecond();
        String token = sessions.issue(jwt, admin.id(), null, admin.version(), epoch, epoch + 3600)
                .token();
        return new Auth(auth, token);
    }

    private static JdbcDataSource database(String prefix) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        return ds;
    }

    private static GatewayRecord gateway(String url) {
        return new GatewayRecord(
                "direct-1",
                "direct",
                url,
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1L,
                1L,
                5L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
    }

    private static String rpc(ObjectNode params) {
        ObjectNode request = params.deepCopy();
        ObjectNode meta = request.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", PROTOCOL);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("roots");
        ObjectNode rpc =
                JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
        rpc.set("params", request);
        return rpc.toString();
    }

    private static Map<String, List<String>> headers() {
        return Map.of(
                "Accept", List.of("application/json, text/event-stream"),
                "Mcp-Method", List.of("tools/call"),
                "Mcp-Name", List.of("interactive"),
                "MCP-Protocol-Version", List.of(PROTOCOL),
                "X-Context-Forge-Gateway-Id", List.of("direct-1"));
    }

    private static void assertRpcCode(HttpResponse<String> response, int code) throws Exception {
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(code);
    }

    private record Auth(AuthService service, String bearer) {}

    private static final class Upstream implements AutoCloseable {
        private final AtomicReference<JsonNode> lastArguments = new AtomicReference<>();
        private final HttpServer server;

        private Upstream(AtomicInteger calls) throws Exception {
            this(calls, false);
        }

        private Upstream(AtomicInteger calls, boolean multiRound) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", exchange -> {
                try {
                    JsonNode rpc = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
                    switch (rpc.path("method").asText()) {
                        case "tools/list" -> {
                            result.put("ttlMs", 0).put("cacheScope", "private");
                            result.putArray("tools")
                                    .addObject()
                                    .put("name", "interactive")
                                    .set("inputSchema", JSON.createObjectNode().put("type", "object"));
                        }
                        case "tools/call" -> {
                            calls.incrementAndGet();
                            JsonNode params = rpc.path("params");
                            lastArguments.set(params.path("arguments").deepCopy());
                            if (params.has("requestState")) {
                                String state = params.path("requestState").asText();
                                boolean roundOne = UPSTREAM_STATE.equals(state);
                                boolean roundTwo = multiRound && (UPSTREAM_STATE + "-round-2").equals(state);
                                String requestId = roundOne ? "roots-1" : "roots-2";
                                if ((!roundOne && !roundTwo)
                                        || !"file:///tmp/allowed-root"
                                                .equals(params.path("inputResponses")
                                                        .path(requestId)
                                                        .path("roots")
                                                        .path(0)
                                                        .path("uri")
                                                        .asText())) {
                                    throw new IllegalStateException("Private state was not restored accurately");
                                }
                                if (multiRound && roundOne) {
                                    result.put("resultType", "input_required")
                                            .put("requestState", UPSTREAM_STATE + "-round-2");
                                    result.putObject("inputRequests")
                                            .putObject("roots-2")
                                            .put("method", "roots/list");
                                } else {
                                    result.putArray("content")
                                            .addObject()
                                            .put("type", "text")
                                            .put("text", "resumed-ok");
                                }
                            } else {
                                result.put("resultType", "input_required").put("requestState", UPSTREAM_STATE);
                                result.putObject("inputRequests")
                                        .putObject("roots-1")
                                        .put("method", "roots/list");
                            }
                        }
                        default -> throw new IllegalStateException("Unexpected upstream method");
                    }
                    ObjectNode envelope = JSON.createObjectNode().put("jsonrpc", "2.0");
                    envelope.set("id", rpc.path("id").deepCopy());
                    if ("tools/call".equals(rpc.path("method").asText())
                            && rpc.path("params").has("requestState")
                            && rpc.path("params").path("arguments").path("fail").asBoolean(false)) {
                        envelope.putObject("error")
                                .put("code", -32001)
                                .put("message", "private-remote-error:" + UPSTREAM_STATE);
                    } else {
                        envelope.set("result", result);
                    }
                    byte[] payload = envelope.toString().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                } catch (Exception failure) {
                    byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(500, payload.length);
                    exchange.getResponseBody().write(payload);
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        private String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
