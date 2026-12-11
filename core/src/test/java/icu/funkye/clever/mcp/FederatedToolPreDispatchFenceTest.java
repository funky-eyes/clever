package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.llm.LlmGuardrailBindings;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An in-flight Tool may be revoked while a pre-invoke plugin executes. The
 * last-mile authorization fence must prevent even one upstream HTTP request.
 */
class FederatedToolPreDispatchFenceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void disabledToolIsNeverDispatchedAfterPreInvokePlugin() throws Exception {
        verifyMutation(
                false,
                state -> {
                    ToolRecord old = state.tool().get();
                    state.tool()
                            .set(new ToolRecord(
                                    old.id(),
                                    old.gatewayId(),
                                    old.name(),
                                    old.description(),
                                    old.inputSchema(),
                                    old.outputSchema(),
                                    old.annotations(),
                                    old.meta(),
                                    old.descriptor(),
                                    false,
                                    old.visibility(),
                                    old.teamId(),
                                    old.ownerId(),
                                    old.createdAt(),
                                    old.updatedAt() + 1,
                                    old.version() + 1));
                },
                false);
    }

    @Test
    void gatewayScopeChangeIsNeverDispatchedAfterPreInvokePlugin() throws Exception {
        verifyMutation(
                false,
                state -> {
                    GatewayRecord old = state.gateway().get();
                    state.gateway()
                            .set(new GatewayRecord(
                                    old.id(),
                                    old.name(),
                                    old.url(),
                                    old.transport(),
                                    old.authType(),
                                    old.oauthConfig(),
                                    old.enabled(),
                                    Visibility.PRIVATE,
                                    null,
                                    "another-owner",
                                    old.addHeaders(),
                                    old.removeHeaders(),
                                    old.createdAt(),
                                    old.updatedAt() + 1,
                                    old.version() + 1,
                                    old.toolCount(),
                                    old.promptCount(),
                                    old.resourceCount(),
                                    GatewayMode.CATALOG));
                },
                false);
    }

    @Test
    void revokedVirtualServerAssociationIsNeverDispatchedAfterPreInvokePlugin() throws Exception {
        verifyMutation(
                true,
                state -> {
                    ServerRecord old = state.server().get();
                    state.server()
                            .set(new ServerRecord(
                                    old.id(),
                                    old.name(),
                                    old.description(),
                                    old.icon(),
                                    old.tags(),
                                    old.enabled(),
                                    old.visibility(),
                                    old.teamId(),
                                    old.ownerId(),
                                    Set.of(),
                                    old.resourceIds(),
                                    old.promptIds(),
                                    old.a2aAgentIds(),
                                    old.grpcServiceIds(),
                                    old.createdAt(),
                                    old.updatedAt() + 1,
                                    old.version() + 1));
                },
                false);
    }

    @Test
    void unchangedRegisteredToolStillReachesUpstreamExactlyOnce() throws Exception {
        verifyMutation(false, state -> {}, true);
    }

    @Test
    void preciseInputSchemaRejectsInvalidValuesBeforeHttpDispatch() throws Exception {
        verifyMutation(false, state -> {}, true, true);
    }

    @Test
    void virtualServerGuardChecksFinalPluginArgumentsBeforeAnyUpstreamRequest() throws Exception {
        verifyMutation(
                true,
                state -> {},
                false,
                false,
                LlmGuardrailBindings.parse(
                        """
                {"definitions":[{"id":"v","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"plugin-added-protected-text"}]}}],
                 "bindings":[{"guardrail_id":"v","scope":"virtual_server","scope_id":"s1"}]}
                """));
    }

    private static void verifyMutation(boolean scoped, Consumer<State> mutation, boolean shouldSucceed)
            throws Exception {
        verifyMutation(scoped, mutation, shouldSucceed, false);
    }

    private static void verifyMutation(boolean scoped, Consumer<State> mutation, boolean shouldSucceed, boolean precise)
            throws Exception {
        verifyMutation(scoped, mutation, shouldSucceed, precise, null);
    }

    private static void verifyMutation(
            boolean scoped,
            Consumer<State> mutation,
            boolean shouldSucceed,
            boolean precise,
            LlmGuardrailBindings guardrails)
            throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                upstreamCalls.incrementAndGet();
                JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                ObjectNode envelope = JSON.createObjectNode().put("jsonrpc", "2.0");
                envelope.set("id", request.get("id").deepCopy());
                envelope.putObject("result").put("resultType", "complete").putArray("content");
                byte[] body = envelope.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            GatewayRecord gateway = new GatewayRecord(
                    "g1",
                    "gateway",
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
                    2L,
                    1,
                    0,
                    0);
            ToolRecord tool = new ToolRecord(
                    "t1",
                    gateway.id(),
                    "echo",
                    null,
                    precise
                            ? JsonMapper.builderWithJackson2Defaults()
                                    .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                                    .build()
                                    .readTree(
                                            "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"number\",\"minimum\":1.00000000000000000001}}}")
                            : JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    3L);
            ServerRecord assigned = new ServerRecord(
                    "s1",
                    "server",
                    null,
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of(tool.id()),
                    Set.of(),
                    Set.of(),
                    1L,
                    1L,
                    5L);
            State state = new State(
                    new AtomicReference<>(gateway), new AtomicReference<>(tool), new AtomicReference<>(assigned));
            RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                    RegistryStore.class.getClassLoader(),
                    new Class<?>[] {RegistryStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "listGateways" -> List.of(state.gateway().get());
                        case "getGateway" -> Optional.of(state.gateway().get());
                        case "getGatewayPreviewMetadata" ->
                            Optional.of(
                                    GatewayPreviewMetadata.from(state.gateway().get()));
                        case "findToolsByName" ->
                            tool.name().equals(args[0]) ? List.of(state.tool().get()) : List.of();
                        case "getTool" -> Optional.of(state.tool().get());
                        default -> throw new AssertionError("Unexpected registry operation: " + method.getName());
                    });
            if (precise) {
                JdbcDataSource source = new JdbcDataSource();
                source.setURL("jdbc:h2:mem:numeric-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
                new JdbcSchemaMigrator(source, StandardDatabaseDialect.H2).migrate();
                JdbcRegistryStore jdbc = new JdbcRegistryStore(source, SecretCipher.fromBase64(Optional.empty()));
                jdbc.createGateway(gateway);
                jdbc.replaceSnapshot(gateway.id(), List.of(tool), List.of(), List.of());
                registry = jdbc;
            }
            ServerStore serverStore = (ServerStore) Proxy.newProxyInstance(
                    ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (proxy, method, args) -> {
                        if ("get".equals(method.getName()))
                            return Optional.of(state.server().get());
                        throw new AssertionError("Unexpected Server operation: " + method.getName());
                    });
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, targets);
            McpUpstreamClient upstream = UpstreamTestAccess.mcpClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    targets,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled());
            CleverPlugin plug = new CleverPlugin() {
                @Override
                public String name() {
                    return "revoke-during-preview-window";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                @Override
                public PluginDecision onToolPreInvoke(ToolPreInvokeContext ctx) {
                    mutation.accept(state);
                    if (guardrails != null)
                        return PluginDecision.allow(
                                JSON.createObjectNode().put("query", "plugin-added-protected-text"));
                    return PluginDecision.allow(ctx.arguments());
                }
            };
            try (PluginPipeline pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(plug)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                        registry,
                        upstream,
                        unavailableTasks(),
                        scoped ? serverStore : null,
                        scoped ? assigned : null,
                        null,
                        null,
                        null,
                        null,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline,
                        false,
                        false,
                        null,
                        null,
                        guardrails == null ? LlmGuardrailBindings.parse(null) : guardrails);
                ObjectNode params = JSON.createObjectNode().put("name", "echo");
                params.putObject("arguments");
                GatewayRequest request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null)
                        .withPrincipal(Principal.bootstrap());
                if (precise) {
                    McpGatewayHandler handler = new McpGatewayHandler(service);
                    var headers = Map.of(
                            "content-type",
                            List.of("application/json"),
                            "accept",
                            List.of("application/json, text/event-stream"),
                            "mcp-protocol-version",
                            List.of("2026-07-28"),
                            "mcp-method",
                            List.of("tools/call"),
                            "mcp-name",
                            List.of("echo"));
                    String prefix =
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\",\"io.modelcontextprotocol/clientCapabilities\":{}},\"arguments\":{\"value\":";
                    var low = handler.handle(new GatewayRequest(
                            "POST", "/mcp", "", headers, (prefix + "1}}}").getBytes(StandardCharsets.UTF_8), null));
                    assertThat(JSON.readTree(low.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32602);
                    assertThat(upstreamCalls).hasValue(0);
                    var extreme = handler.handle(new GatewayRequest(
                            "POST",
                            "/mcp",
                            "",
                            headers,
                            (prefix + "1e100000000}}}").getBytes(StandardCharsets.UTF_8),
                            null));
                    assertThat(JSON.readTree(extreme.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32602);
                    assertThat(upstreamCalls).hasValue(0);
                    var valid = handler.handle(new GatewayRequest(
                            "POST",
                            "/mcp",
                            "",
                            headers,
                            (prefix + "1.00000000000000000001}}}").getBytes(StandardCharsets.UTF_8),
                            null));
                    assertThat(JSON.readTree(valid.body()).has("result")).isTrue();
                    assertThat(upstreamCalls).hasValue(1);
                    return;
                }
                if (guardrails != null) {
                    assertThatThrownBy(() -> service.callTool(tool.name(), params, request))
                            .isInstanceOfSatisfying(McpServiceException.class, error -> {
                                assertThat(error.code()).isEqualTo(-32003);
                                assertThat(error.data().path("phase").asString())
                                        .isEqualTo("input");
                            });
                    assertThat(upstreamCalls).hasValue(0);
                } else if (shouldSucceed) {
                    assertThat(service.callTool(tool.name(), params, request)
                                    .path("resultType")
                                    .asText())
                            .isEqualTo("complete");
                    assertThat(upstreamCalls).hasValue(1);
                } else {
                    assertThatThrownBy(() -> service.callTool(tool.name(), params, request))
                            .isInstanceOf(McpServiceException.class)
                            .hasMessageContaining("registration changed during invocation");
                    assertThat(upstreamCalls).hasValue(0);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private record State(
            AtomicReference<GatewayRecord> gateway,
            AtomicReference<ToolRecord> tool,
            AtomicReference<ServerRecord> server) {}

    private static TaskStore unavailableTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding record) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long until, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long poll, long now) {}

            @Override
            public void completePoll(String id, String owner, Long next, long now) {}

            @Override
            public void failPoll(String id, String owner, Long next, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }
}
