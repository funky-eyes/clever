package icu.funkye.clever.mcpapps;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeApiE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HikariDataSource dataSource;
    private MutableServerStore servers;
    private RecordingScopedService scoped;
    private AppBridgeApi api;
    private long now;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:appbridge-e2e-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        config.setUsername("sa");
        dataSource = new HikariDataSource(config);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "CREATE TABLE clever_appbridge_session (id VARCHAR(64) PRIMARY KEY, principal_subject VARCHAR(512) NOT NULL, workload_id VARCHAR(36) NULL, mcp_session_id VARCHAR(512) NOT NULL, server_id VARCHAR(36) NOT NULL, resource_uri VARCHAR(2048) NOT NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, lifecycle_state VARCHAR(32) NOT NULL DEFAULT 'created')");
            statement.execute("CREATE INDEX idx_clever_appbridge_expiry ON clever_appbridge_session(expires_at)");
        }
        now = 1_000_000L;
        McpAppsPolicy policy = new McpAppsPolicy(true);
        JdbcAppBridgeSessionStore jdbc = new JdbcAppBridgeSessionStore(dataSource);
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, jdbc, Duration.ofMinutes(15));
        servers = new MutableServerStore(server(true));
        scoped = new RecordingScopedService();
        api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                servers,
                policy,
                sessions,
                server -> {
                    scoped.bind(server);
                    return scoped;
                },
                () -> now);
    }

    @AfterEach
    void close() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void routesAreRegisteredBeforeAnyTransportFallback() {
        Router router = new Router();
        api.register(router);
        assertThat(router.lookup("POST", "/appbridge/sessions")).isNotNull();
        assertThat(router.lookup("POST", "/appbridge/sessions/session-1/rpc")).isNotNull();
    }

    @Test
    void sessionCreationValidatesScopedUiResourceAndPersistsJDBCBinding() throws Exception {
        GatewayResponse response = api.createAuthorized(request(
                Principal.bootstrap(),
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of()));
        assertThat(response.status()).isEqualTo(201);
        JsonNode json = JSON.readTree(response.body());
        String appId = json.path("appSessionId").asText();
        assertThat(appId).hasSize(43);
        assertThat(json.path("serverId").asText()).isEqualTo("server-1");
        assertThat(scoped.listCalls).isEqualTo(1);
        assertThat(scoped.readCalls).isEqualTo(1);

        GatewayResponse ping = api.rpcAuthorized(request(
                Principal.bootstrap(),
                "/appbridge/sessions/" + appId + "/rpc",
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"p1\",\"method\":\"ping\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(ping.status()).isEqualTo(200);
        assertThat(JSON.readTree(ping.body()).path("result").isObject()).isTrue();
    }

    @Test
    void wrongPrincipalWrongHostExpiryAndServerDisableAllInvalidateExistingSession() throws Exception {
        String appId = createSession();
        Principal other = new Principal(
                "other",
                CredentialType.API_TOKEN,
                Set.of("resources.read", "tools.execute", "servers.use"),
                Set.of(),
                false);
        assertThat(api.rpcAuthorized(request(other, rpcPath(appId), "host-1", ping(), Map.of("id", appId)))
                        .status())
                .isEqualTo(404);
        assertThat(api.rpcAuthorized(request(
                                Principal.bootstrap(), rpcPath(appId), "other-host", ping(), Map.of("id", appId)))
                        .status())
                .isEqualTo(404);

        now += Duration.ofMinutes(16).toMillis();
        assertThat(api.rpcAuthorized(
                                request(Principal.bootstrap(), rpcPath(appId), "host-1", ping(), Map.of("id", appId)))
                        .status())
                .isEqualTo(404);

        now = 1_000_000L;
        appId = createSession();
        servers.current = server(false);
        assertThat(api.rpcAuthorized(
                                request(Principal.bootstrap(), rpcPath(appId), "host-1", ping(), Map.of("id", appId)))
                        .status())
                .isEqualTo(404);
    }

    @Test
    void permissionRevocationHappensBeforeSessionLookupOrExecution() throws Exception {
        String appId = createSession();
        scoped.appToolCalls = 0;
        Principal revoked = new Principal(
                "bootstrap", CredentialType.API_TOKEN, Set.of("servers.use", "resources.read"), Set.of(), false);
        GatewayResponse denied = api.rpcAuthorized(request(
                revoked,
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"tools/call\",\"params\":{\"name\":\"helper\",\"arguments\":{}}}",
                Map.of("id", appId)));
        assertThat(denied.status()).isEqualTo(403);
        assertThat(scoped.appToolCalls).isZero();
    }

    @Test
    void appToolResourceNotificationAndTargetInjectionStayInsideBoundServer() throws Exception {
        String appId = createSession();
        GatewayResponse tool = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"t1\",\"method\":\"tools/call\",\"params\":{\"name\":\"helper\",\"serverId\":\"attacker-server\",\"arguments\":{\"x\":1}}}",
                Map.of("id", appId)));
        assertThat(tool.status()).isEqualTo(200);
        assertThat(JSON.readTree(tool.body()).path("result").path("called").asText())
                .isEqualTo("helper");
        assertThat(scoped.appToolCalls).isEqualTo(1);

        GatewayResponse resource = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"r1\",\"method\":\"resources/read\",\"params\":{\"uri\":\"ui://widgets/main\",\"serverId\":\"attacker-server\"}}",
                Map.of("id", appId)));
        assertThat(resource.status()).isEqualTo(200);
        assertThat(scoped.readCalls).isEqualTo(2);

        GatewayResponse notification = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{\"level\":\"info\"}}",
                Map.of("id", appId)));
        assertThat(notification.status()).isEqualTo(202);
        assertThat(notification.body()).isEmpty();

        GatewayResponse invalidNotification = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"notifications/message\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(invalidNotification.body())
                        .path("error")
                        .path("code")
                        .asInt())
                .isEqualTo(-32600);
        assertThat(scoped.boundServerId).isEqualTo("server-1");
    }

    @Test
    void appBridgeRetainsPreciseDecimalArguments() throws Exception {
        String appId = createSession();
        GatewayResponse response = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"tools/call\",\"params\":{\"name\":\"helper\",\"arguments\":{\"value\":1.00000000000000000001}}}",
                Map.of("id", appId)));
        assertThat(response.status()).isEqualTo(200);
        assertThat(scoped.appToolCalls).isEqualTo(1);
        assertThat(scoped.lastToolParams.path("arguments").path("value").decimalValue())
                .isEqualByComparingTo("1.00000000000000000001");
    }

    @Test
    void unsupportedMethodsAreRejectedWithoutExecutingAnything() throws Exception {
        String appId = createSession();
        GatewayResponse response = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"prompts/get\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32601);
        assertThat(scoped.appToolCalls).isZero();
    }

    @Test
    void routerAuthenticationRejectsAnonymousRequestsBeforeBusinessLogicOrJdbc() throws Exception {
        Router router = new Router();
        api.register(router);
        RouteMatch match = router.lookup("POST", "/appbridge/sessions");
        GatewayRequest anonymous = new GatewayRequest(
                "POST",
                "/appbridge/sessions",
                null,
                Map.of("Mcp-Session-Id", List.of("host-1")),
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}".getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 1234));
        GatewayResponse response = match.handler().handle(anonymous.withPathParams(match.pathParams()));
        assertThat(response.status()).isEqualTo(401);
        assertThat(sessionCount()).isZero();
        assertThat(scoped.listCalls).isZero();
        assertThat(scoped.readCalls).isZero();
    }

    @Test
    void disabledFeatureMalformedInputMissingHostAndMissingReadPermissionNeverCreateSessions() throws Exception {
        JdbcAppBridgeSessionStore jdbc = new JdbcAppBridgeSessionStore(dataSource);
        McpAppsPolicy disabledPolicy = new McpAppsPolicy(false);
        AppBridgeApi disabled = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                servers,
                disabledPolicy,
                new AppBridgeSessionService(disabledPolicy, jdbc, Duration.ofMinutes(15)),
                server -> scoped,
                () -> now);
        assertThat(disabled.createAuthorized(request(
                                Principal.bootstrap(),
                                "/appbridge/sessions",
                                "host-1",
                                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                                Map.of()))
                        .status())
                .isEqualTo(404);

        assertThat(api.createAuthorized(
                                request(Principal.bootstrap(), "/appbridge/sessions", "host-1", "{bad-json", Map.of()))
                        .status())
                .isEqualTo(400);
        assertThat(api.createAuthorized(request(
                                Principal.bootstrap(),
                                "/appbridge/sessions",
                                null,
                                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                                Map.of()))
                        .status())
                .isEqualTo(400);

        Principal noRead = new Principal(
                "u-no-read", CredentialType.API_TOKEN, Set.of("servers.use", "tools.execute"), Set.of(), false);
        assertThat(api.createAuthorized(request(noRead, "/appbridge/sessions", "host-1", "{not-even-json", Map.of()))
                        .status())
                .isEqualTo(403);
        assertThat(sessionCount()).isZero();
        assertThat(scoped.listCalls).isZero();
        assertThat(scoped.readCalls).isZero();
    }

    @Test
    void malformedRpcAndMissingParametersAreStableJsonRpcClientErrors() throws Exception {
        String appId = createSession();
        GatewayResponse malformed = api.rpcAuthorized(
                request(Principal.bootstrap(), rpcPath(appId), "host-1", "{broken", Map.of("id", appId)));
        assertThat(JSON.readTree(malformed.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);

        GatewayResponse wrongVersion = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"1.0\",\"id\":\"x\",\"method\":\"ping\"}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(wrongVersion.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);

        GatewayResponse missingTool = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"tools/call\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(missingTool.body()).path("error").path("code").asInt())
                .isEqualTo(-32602);

        GatewayResponse missingUri = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"resources/read\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(missingUri.body()).path("error").path("code").asInt())
                .isEqualTo(-32602);
    }

    @Test
    void currentVisibilityAndResourceAssociationAreReevaluatedAfterSessionCreation() throws Exception {
        Principal user = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of("resources.read", "tools.execute", "servers.use"),
                Set.of(),
                false);
        String appId = createSession(user);

        servers.current = new ServerRecord(
                "server-1",
                "app-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "different-owner",
                Set.of("tool-1"),
                Set.of("resource-1"),
                Set.of(),
                Set.of(),
                1,
                2,
                2);
        assertThat(api.rpcAuthorized(request(user, rpcPath(appId), "host-1", ping(), Map.of("id", appId)))
                        .status())
                .isEqualTo(404);

        servers.current = server(true);
        appId = createSession();
        servers.current = new ServerRecord(
                "server-1",
                "app-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                Set.of("tool-1"),
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                3,
                3);
        GatewayResponse resource = api.rpcAuthorized(request(
                Principal.bootstrap(),
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"r\",\"method\":\"resources/read\",\"params\":{\"uri\":\"ui://widgets/main\"}}",
                Map.of("id", appId)));
        assertThat(resource.status()).isEqualTo(404);
        assertThat(JSON.readTree(resource.body()).path("detail").asText()).contains("session");
    }

    @Test
    void duplicateResourceDescriptorsAreRejectedBeforeSessionPersistence() throws Exception {
        scoped.duplicateResource = true;
        GatewayResponse response = api.createAuthorized(request(
                Principal.bootstrap(),
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of()));
        assertThat(response.status()).isEqualTo(409);
        assertThat(sessionCount()).isZero();
        assertThat(scoped.readCalls).isZero();
    }

    @Test
    void malformedReadEnvelopeCannotCreateBridgeSession() throws Exception {
        scoped.malformedReadResult = true;
        GatewayResponse response = api.createAuthorized(request(
                Principal.bootstrap(),
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of()));
        assertThat(response.status()).isEqualTo(500);
        assertThat(sessionCount()).isZero();
        assertThat(scoped.readCalls).isEqualTo(1);
    }

    @Test
    void authoritativeReadMetadataCannotBypassSafeListDescriptor() throws Exception {
        scoped.unsafeReadMetadata = true;
        GatewayResponse response = api.createAuthorized(request(
                Principal.bootstrap(),
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of()));
        assertThat(response.status()).isEqualTo(500);
        assertThat(sessionCount()).isZero();
        assertThat(scoped.listCalls).isEqualTo(1);
        assertThat(scoped.readCalls).isEqualTo(1);
    }

    private long sessionCount() throws Exception {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery("SELECT COUNT(*) FROM clever_appbridge_session")) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private String createSession(Principal principal) throws Exception {
        servers.current = server(true);
        GatewayResponse response = api.createAuthorized(request(
                principal,
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of()));
        assertThat(response.status()).isEqualTo(201);
        String appId = JSON.readTree(response.body()).path("appSessionId").asText();
        completeHandshake(appId, principal);
        return appId;
    }

    private void completeHandshake(String appId, Principal principal) throws Exception {
        GatewayResponse initialize = api.rpcAuthorized(request(
                principal,
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"init\",\"method\":\"ui/initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2026-01-26\","
                        + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                        + "\"appCapabilities\":{}}}",
                Map.of("id", appId)));
        assertThat(initialize.status()).isEqualTo(200);
        assertThat(JSON.readTree(initialize.body()).has("result")).isTrue();
        GatewayResponse initialized = api.rpcAuthorized(request(
                principal,
                rpcPath(appId),
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(initialized.status()).isEqualTo(202);
    }

    private String createSession() throws Exception {
        return createSession(Principal.bootstrap());
    }

    private static String ping() {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"p\",\"method\":\"ping\",\"params\":{}}";
    }

    private static String rpcPath(String id) {
        return "/appbridge/sessions/" + id + "/rpc";
    }

    private static GatewayRequest request(
            Principal principal, String path, String hostSession, String body, Map<String, String> pathParams) {
        Map<String, List<String>> headers =
                hostSession == null ? Map.of() : Map.of("Mcp-Session-Id", List.of(hostSession));
        return new GatewayRequest(
                        "POST",
                        path,
                        null,
                        headers,
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234),
                        pathParams)
                .withPrincipal(principal);
    }

    private static ServerRecord server(boolean enabled) {
        return new ServerRecord(
                "server-1",
                "app-server",
                null,
                null,
                List.of(),
                enabled,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                Set.of("tool-1"),
                Set.of("resource-1"),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
    }

    private final class RecordingScopedService implements AppBridgeScopedMcpService {
        int listCalls;
        int readCalls;
        int appToolCalls;
        JsonNode lastToolParams;
        String boundServerId = "server-1";
        ServerRecord boundServer;
        boolean duplicateResource;
        boolean malformedReadResult;
        boolean unsafeReadMetadata;

        void bind(ServerRecord server) {
            this.boundServer = server;
            this.boundServerId = server.id();
        }

        @Override
        public ArrayNode listResources(GatewayRequest request) {
            listCalls++;
            ObjectNode ui = JSON.createObjectNode();
            ui.putObject(McpAppsPolicy.EXTENSION_ID)
                    .putObject("csp")
                    .putArray("resourceDomains")
                    .add("https://static.example.com");
            ObjectNode descriptor = JSON.createObjectNode()
                    .put("uri", "ui://widgets/main")
                    .put("mimeType", "text/html;profile=mcp-app");
            descriptor.set("extensionMetadata", ui);
            ArrayNode result = JSON.createArrayNode().add(descriptor);
            if (duplicateResource) result.add(descriptor.deepCopy());
            return result;
        }

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
            ArrayNode tools = JSON.createArrayNode();
            if (boundServer != null && boundServer.toolIds().contains("tool-1")) {
                tools.addObject().put("name", "helper").putObject("inputSchema").put("type", "object");
            }
            return tools;
        }

        @Override
        public void validateAppResourceAccess(String uri, GatewayRequest request) throws McpServiceException {
            if (boundServer == null || !boundServer.resourceIds().contains("resource-1")) {
                throw new McpServiceException(-32601, "Unknown resource for bound server");
            }
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws McpServiceException {
            readCalls++;
            if (boundServer == null || !boundServer.resourceIds().contains("resource-1")) {
                throw new McpServiceException(-32601, "Unknown resource for bound server");
            }
            if (malformedReadResult)
                return JSON.createObjectNode().put("uri", uri).put("text", "<html>bad</html>");
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents").addObject();
            content.put("uri", uri);
            content.put("mimeType", "text/html;profile=mcp-app");
            content.put("text", "<html>ok</html>");
            if (unsafeReadMetadata) {
                content.putObject("_meta")
                        .putObject("ui")
                        .putObject("csp")
                        .putArray("connectDomains")
                        .add("*");
            }
            return result;
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            appToolCalls++;
            lastToolParams = params.deepCopy();
            return JSON.createObjectNode().put("called", name);
        }
    }

    private static final class MutableServerStore implements ServerStore {
        private ServerRecord current;

        MutableServerStore(ServerRecord current) {
            this.current = current;
        }

        @Override
        public List<ServerRecord> list() {
            return List.of(current);
        }

        @Override
        public Optional<ServerRecord> get(String id) {
            return current != null && current.id().equals(id) ? Optional.of(current) : Optional.empty();
        }

        @Override
        public ServerRecord create(ServerRecord value) {
            current = value;
            return value;
        }

        @Override
        public ServerRecord update(ServerRecord value) {
            current = value;
            return value;
        }

        @Override
        public boolean delete(String id) {
            current = null;
            return true;
        }
    }
}
