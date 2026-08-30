from pathlib import Path


def read(path): return Path(path).read_text()
def write(path, content): Path(path).write_text(content)
def replace(path, old, new):
    s = read(path)
    if s.count(old) != 1:
        raise SystemExit(f"anchor mismatch {path}: count={s.count(old)} {old[:120]!r}")
    write(path, s.replace(old, new))

# Invalid create-session input is a client error, never an uncaught exception/500.
replace('core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java',
'''        ObjectNode body = parseObject(request);
        String resourceUri = requiredText(body, "resourceUri");
        String serverId = requiredText(body, "serverId");
        String hostSessionId = requiredHeader(request, HOST_SESSION_HEADER);

        ServerAccess access = currentServer(principal, serverId);''',
'''        ObjectNode body;
        String resourceUri;
        String serverId;
        String hostSessionId;
        try {
            body = parseObject(request);
            resourceUri = requiredText(body, "resourceUri");
            serverId = requiredText(body, "serverId");
            hostSessionId = requiredHeader(request, HOST_SESSION_HEADER);
        } catch (IllegalArgumentException e) {
            return ApiSecurity.error(400, e.getMessage());
        }

        ServerAccess access = currentServer(principal, serverId);''')

p = Path('core/src/test/java/icu/funkye/clever/mcpapps/AppBridgeApiE2ETest.java')
s = p.read_text()
# Import RouteMatch and McpServiceException for entry-route and scoped-association regressions.
s = s.replace('import icu.funkye.clever.routing.GatewayResponse;\n',
'''import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.mcp.McpServiceException;
''')
# Factory retains the live ServerRecord so scoped execution can enforce association changes.
s = s.replace('''        api = new AppBridgeApi(TestAuthFactory.unauthenticatedOnly(), servers, policy, sessions, server -> { scoped.boundServerId = server.id(); return scoped; }, () -> now);''',
'''        api = new AppBridgeApi(TestAuthFactory.unauthenticatedOnly(), servers, policy, sessions, server -> {
            scoped.bind(server);
            return scoped;
        }, () -> now);''')
# Add entry/auth/input/state-change tests before helper section.
anchor = '''    private String createSession() throws Exception {'''
extra = r'''    @Test
    void routerAuthenticationRejectsAnonymousRequestsBeforeBusinessLogicOrJdbc() throws Exception {
        Router router = new Router();
        api.register(router);
        RouteMatch match = router.lookup("POST", "/appbridge/sessions");
        GatewayRequest anonymous = new GatewayRequest("POST", "/appbridge/sessions", null,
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
        AppBridgeApi disabled = new AppBridgeApi(TestAuthFactory.unauthenticatedOnly(), servers, disabledPolicy,
                new AppBridgeSessionService(disabledPolicy, jdbc, Duration.ofMinutes(15)), server -> scoped, () -> now);
        assertThat(disabled.createAuthorized(request(Principal.bootstrap(), "/appbridge/sessions", "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}", Map.of())).status())
                .isEqualTo(404);

        assertThat(api.createAuthorized(request(Principal.bootstrap(), "/appbridge/sessions", "host-1",
                "{bad-json", Map.of())).status()).isEqualTo(400);
        assertThat(api.createAuthorized(request(Principal.bootstrap(), "/appbridge/sessions", null,
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}", Map.of())).status())
                .isEqualTo(400);

        Principal noRead = new Principal("u-no-read", CredentialType.API_TOKEN,
                Set.of("servers.use", "tools.execute"), Set.of(), false);
        assertThat(api.createAuthorized(request(noRead, "/appbridge/sessions", "host-1",
                "{not-even-json", Map.of())).status()).isEqualTo(403);
        assertThat(sessionCount()).isZero();
        assertThat(scoped.listCalls).isZero();
        assertThat(scoped.readCalls).isZero();
    }

    @Test
    void malformedRpcAndMissingParametersAreStableJsonRpcClientErrors() throws Exception {
        String appId = createSession();
        GatewayResponse malformed = api.rpcAuthorized(request(Principal.bootstrap(), rpcPath(appId), "host-1",
                "{broken", Map.of("id", appId)));
        assertThat(JSON.readTree(malformed.body()).path("error").path("code").asInt()).isEqualTo(-32600);

        GatewayResponse wrongVersion = api.rpcAuthorized(request(Principal.bootstrap(), rpcPath(appId), "host-1",
                "{\"jsonrpc\":\"1.0\",\"id\":\"x\",\"method\":\"ping\"}", Map.of("id", appId)));
        assertThat(JSON.readTree(wrongVersion.body()).path("error").path("code").asInt()).isEqualTo(-32600);

        GatewayResponse missingTool = api.rpcAuthorized(request(Principal.bootstrap(), rpcPath(appId), "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"tools/call\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(missingTool.body()).path("error").path("code").asInt()).isEqualTo(-32602);

        GatewayResponse missingUri = api.rpcAuthorized(request(Principal.bootstrap(), rpcPath(appId), "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"resources/read\",\"params\":{}}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(missingUri.body()).path("error").path("code").asInt()).isEqualTo(-32602);
    }

    @Test
    void currentVisibilityAndResourceAssociationAreReevaluatedAfterSessionCreation() throws Exception {
        Principal user = new Principal("user-1", CredentialType.API_TOKEN,
                Set.of("resources.read", "tools.execute", "servers.use"), Set.of(), false);
        String appId = createSession(user);

        servers.current = new ServerRecord("server-1", "app-server", null, null, List.of(), true,
                Visibility.PRIVATE, null, "different-owner", Set.of("tool-1"), Set.of("resource-1"), Set.of(), Set.of(),
                1, 2, 2);
        assertThat(api.rpcAuthorized(request(user, rpcPath(appId), "host-1", ping(), Map.of("id", appId))).status())
                .isEqualTo(404);

        servers.current = server(true);
        appId = createSession();
        servers.current = new ServerRecord("server-1", "app-server", null, null, List.of(), true,
                Visibility.PUBLIC, null, "bootstrap", Set.of("tool-1"), Set.of(), Set.of(), Set.of(),
                1, 3, 3);
        GatewayResponse resource = api.rpcAuthorized(request(Principal.bootstrap(), rpcPath(appId), "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":\"r\",\"method\":\"resources/read\",\"params\":{\"uri\":\"ui://widgets/main\"}}",
                Map.of("id", appId)));
        assertThat(JSON.readTree(resource.body()).path("error").path("code").asInt()).isEqualTo(-32601);
    }

    @Test
    void duplicateResourceDescriptorsAreRejectedBeforeSessionPersistence() throws Exception {
        scoped.duplicateResource = true;
        GatewayResponse response = api.createAuthorized(request(Principal.bootstrap(), "/appbridge/sessions", "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}", Map.of()));
        assertThat(response.status()).isEqualTo(404);
        assertThat(sessionCount()).isZero();
        assertThat(scoped.readCalls).isZero();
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
        GatewayResponse response = api.createAuthorized(request(principal, "/appbridge/sessions",
                "host-1", "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}", Map.of()));
        assertThat(response.status()).isEqualTo(201);
        return JSON.readTree(response.body()).path("appSessionId").asText();
    }

'''
if s.count(anchor) != 1: raise SystemExit('helper anchor mismatch')
s = s.replace(anchor, extra + anchor)
# Existing helper delegates to principal-aware helper.
old_helper = '''    private String createSession() throws Exception {
        servers.current = server(true);
        scoped.boundServerId = "server-1";
        GatewayResponse response = api.createAuthorized(request(Principal.bootstrap(), "/appbridge/sessions",
                "host-1", "{\\"resourceUri\\":\\"ui://widgets/main\\",\\"serverId\\":\\"server-1\\"}", Map.of()));
        assertThat(response.status()).isEqualTo(201);
        return JSON.readTree(response.body()).path("appSessionId").asText();
    }
'''
if s.count(old_helper) != 1: raise SystemExit('existing createSession anchor mismatch')
s = s.replace(old_helper, '''    private String createSession() throws Exception {
        return createSession(Principal.bootstrap());
    }
''')
# Scoped fake now enforces the current live server resource association.
s = s.replace('''        String boundServerId = "server-1";
        @Override public ArrayNode listResources(GatewayRequest request) {''',
'''        String boundServerId = "server-1";
        ServerRecord boundServer;
        boolean duplicateResource;
        void bind(ServerRecord server) { this.boundServer = server; this.boundServerId = server.id(); }
        @Override public ArrayNode listResources(GatewayRequest request) {''')
s = s.replace('''            descriptor.set("extensionMetadata", ui);
            return JSON.createArrayNode().add(descriptor);''',
'''            descriptor.set("extensionMetadata", ui);
            ArrayNode result = JSON.createArrayNode().add(descriptor);
            if (duplicateResource) result.add(descriptor.deepCopy());
            return result;''')
s = s.replace('''        @Override public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            readCalls++;
            return JSON.createObjectNode().put("uri", uri).put("text", "<html>ok</html>");
        }''',
'''        @Override public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws McpServiceException {
            readCalls++;
            if (boundServer == null || !boundServer.resourceIds().contains("resource-1")) {
                throw new McpServiceException(-32601, "Unknown resource for bound server");
            }
            return JSON.createObjectNode().put("uri", uri).put("text", "<html>ok</html>");
        }''')
p.write_text(s)
print('hardened AppBridge input handling and full-chain regressions')
