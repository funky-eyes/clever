package icu.funkye.clever.subscriptions;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcNotificationJournal;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.tasks.TaskBinding;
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

import java.io.BufferedReader;
import java.io.InputStreamReader;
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

/** Full Direct Proxy Task subscription: real Netty ingress -> JDBC lease -> real upstream tasks/get -> SSE. */
class DirectProxyTaskPollingNettyE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String VERSION = "2026-07-28";
    private static final String JWT_SECRET = "direct-proxy-poll-sse-jwt-secret-minimum-32-characters";

    @Test
    @Timeout(30)
    void realHttp1SubscriptionPollsEncryptedTaskAcrossJdbcInstances() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        AtomicReference<String> upstreamTaskId = new AtomicReference<>();
        Instant created = Instant.now().minusSeconds(5);
        Instant updated = created.plusSeconds(1);
        HttpServer remote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        remote.createContext("/mcp", exchange -> {
            try {
                JsonNode call = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (!"tasks/get".equals(call.path("method").asText())) {
                    throw new IllegalStateException("Only tasks/get should be used");
                }
                upstreamCalls.incrementAndGet();
                upstreamTaskId.set(call.path("params").path("taskId").asText());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", call.get("id").deepCopy());
                reply.putObject("result")
                        .put("resultType", "complete")
                        .put("taskId", "private-upstream-task-1")
                        .put("status", "working")
                        .put("createdAt", created.toString())
                        .put("lastUpdatedAt", updated.toString())
                        .put("ttlMs", 600_000L)
                        .put("pollIntervalMs", 600_000L);
                byte[] body = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception failure) {
                byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        remote.start();
        try (HttpClient http = HttpClient.newHttpClient()) {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:direct_task_poll_sse_"
                    + UUID.randomUUID().toString().replace("-", "")
                    + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
            byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
            SecretCipher cipherA =
                    SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
            SecretCipher cipherB =
                    SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
            JdbcTaskStore writerTasks = new JdbcTaskStore(ds, cipherA);
            JdbcTaskStore readerTasks = new JdbcTaskStore(ds, cipherB);

            JdbcIdentityStore identities = new JdbcIdentityStore(ds);
            identities.ensureBuiltInRoles();
            UserRecord admin = identities.createUser("direct-poll-sse-admin", null, null, "hash", true, List.of());
            UserRecord outsider = identities.createUser("unrelated-admin", null, null, "hash", true, List.of());
            LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
            SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
            AuthService auth =
                    new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(ds), identities, sessions);
            long epoch = Instant.now().getEpochSecond();
            String bearer = sessions.issue(jwt, admin.id(), null, admin.version(), epoch, epoch + 3600)
                    .token();

            String outsiderBearer = sessions.issue(jwt, outsider.id(), null, outsider.version(), epoch, epoch + 3600)
                    .token();
            var auditStore = new JdbcAuditTrailStore(ds);
            String endpoint = "http://127.0.0.1:" + remote.getAddress().getPort() + "/mcp";
            GatewayRecord gateway = new GatewayRecord(
                    "direct-1",
                    "direct",
                    endpoint,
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
            RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                    RegistryStore.class.getClassLoader(),
                    new Class<?>[] {RegistryStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getGatewayPreviewMetadata" ->
                            gateway.id().equals(args[0])
                                    ? Optional.of(GatewayPreviewMetadata.from(gateway))
                                    : Optional.empty();
                        case "getGateway" -> gateway.id().equals(args[0]) ? Optional.of(gateway) : Optional.empty();
                        default ->
                            throw new AssertionError(
                                    "Task SSE must not enumerate cached Tool/Gateway rows: " + method.getName());
                    });
            long now = System.currentTimeMillis();
            writerTasks.create(
                    new TaskBinding(
                            "local-task-1",
                            TaskBinding.PROVIDER_MCP_GATEWAY,
                            gateway.id(),
                            "private-upstream-task-1",
                            admin.id(),
                            null,
                            "tools/call",
                            "echo",
                            null,
                            gateway.version(),
                            "tools.execute",
                            Visibility.PUBLIC,
                            null,
                            null,
                            null,
                            // The original upstream createdAt is immutable Task identity.
                            // Do not substitute the later local JDBC insertion wall clock.
                            created.toEpochMilli(),
                            created.toEpochMilli() + 600_000L,
                            now,
                            1_000L,
                            now - 1_000L,
                            null,
                            null,
                            null),
                    created);
            TaskBinding persisted = readerTasks.get("local-task-1").orElseThrow();
            assertThat(persisted.createdAt()).isEqualTo(created.toEpochMilli());
            assertThat(persisted.upstreamTaskId()).isEqualTo("private-upstream-task-1");

            UpstreamTargetPolicy targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, targetPolicy);
            McpUpstreamClient upstream = UpstreamTestAccess.mcpClient(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, targetPolicy, oauth);
            RegistryMcpGatewayService mcp = new RegistryMcpGatewayService(
                    registry,
                    upstream,
                    readerTasks,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    PluginPipeline.disabled(),
                    true,
                    true);
            JdbcNotificationJournal readerJournal = new JdbcNotificationJournal(ds, cipherB);
            // Task state now enters the transactional outbox first. Start the
            // same background promoter used by the real application so this
            // socket test observes end-to-end journal delivery, not only the
            // earlier synchronous direct-publish code path.
            try (var queue = new DataPlaneAuditService(
                            new AuditTrailService(auditStore, identities), new DataPlaneAuditSettings(false));
                    NotificationOutboxDispatcher outbox = new NotificationOutboxDispatcher(
                            readerJournal, new NotificationOutboxDispatcherSettings(Duration.ofMillis(50), 16, 2));
                    SubscriptionService subscriptions = new SubscriptionService(
                            auth,
                            true,
                            registry,
                            null,
                            readerTasks,
                            upstream,
                            readerJournal,
                            CleverConfig.fromSystem())) {
                outbox.start();
                Router router = new Router();
                router.post(
                        "/mcp",
                        new SecurityAuditService(queue, true, false)
                                .authentication(
                                        SecurityAuditService.Operation.MCP,
                                        new McpGatewayHandler(mcp, auth, true, subscriptions, null)));
                try (NettyHttp1TestServer netty = new NettyHttp1TestServer(router)) {
                    ObjectNode params = JSON.createObjectNode();
                    params.putObject("notifications").putArray("taskIds").add("local-task-1");
                    ObjectNode meta = params.putObject("_meta");
                    meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
                    meta.putObject("io.modelcontextprotocol/clientCapabilities")
                            .putObject("extensions")
                            .putObject("io.modelcontextprotocol/tasks");
                    ObjectNode rpc = JSON.createObjectNode()
                            .put("jsonrpc", "2.0")
                            .put("id", "sub-poll")
                            .put("method", "subscriptions/listen");
                    rpc.set("params", params);
                    var get = rpc.deepCopy().put("method", "tasks/get");
                    ((ObjectNode) get.get("params")).remove("notifications");
                    ((ObjectNode) get.get("params")).put("taskId", "local-task-1");
                    var getHeaders = new java.util.HashMap<>(Map.of(
                            "Accept", List.of("application/json, text/event-stream"),
                            "Mcp-Method", List.of("tasks/get"),
                            "MCP-Protocol-Version", List.of(VERSION),
                            "X-Context-Forge-Gateway-Id", List.of(gateway.id())));
                    getHeaders.put("Mcp-Name", List.of("local-task-1"));
                    var wrongOwner = netty.post("/mcp", outsiderBearer, get.toString(), getHeaders);
                    ((ObjectNode) get.get("params")).put("taskId", "absent-task");
                    getHeaders.put("Mcp-Name", List.of("absent-task"));
                    var absent = netty.post("/mcp", outsiderBearer, get.toString(), getHeaders);
                    assertThat(wrongOwner.statusCode()).isEqualTo(absent.statusCode());
                    assertThat(wrongOwner.body()).isEqualTo(absent.body()).contains("Task not found");
                    assertThat(upstreamCalls).hasValue(0);

                    HttpResponse<java.io.InputStream> response = netty.postStream(
                            "/mcp",
                            bearer,
                            rpc.toString(),
                            Map.of(
                                    "Accept", List.of("application/json, text/event-stream"),
                                    "Mcp-Method", List.of("subscriptions/listen"),
                                    "MCP-Protocol-Version", List.of(VERSION),
                                    "X-Context-Forge-Gateway-Id", List.of(gateway.id())));
                    assertThat(response.statusCode()).isEqualTo(200);
                    try (BufferedReader reader =
                            new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                        String ack = reader.readLine();
                        assertThat(ack).startsWith("data: ");
                        assertThat(JSON.readTree(ack.substring(6))
                                        .path("method")
                                        .asText())
                                .isEqualTo("notifications/subscriptions/acknowledged");
                        assertThat(reader.readLine()).isEmpty();

                        String notification = reader.readLine();
                        // SSE heartbeats may legitimately race task polling on a
                        // loaded CI worker; ignore comments, not task messages.
                        for (int heartbeats = 0;
                                heartbeats < 3 && notification != null && notification.startsWith(":");
                                heartbeats++) {
                            assertThat(reader.readLine()).isEmpty();
                            notification = reader.readLine();
                        }
                        assertThat(notification).startsWith("data: ");
                        JsonNode event = JSON.readTree(notification.substring(6));
                        assertThat(event.path("method").asText()).isEqualTo("notifications/tasks");
                        assertThat(event.path("params").path("taskId").asText()).isEqualTo("local-task-1");
                        assertThat(event.path("params").path("status").asText()).isEqualTo("working");
                        assertThat(notification).doesNotContain("private-upstream-task-1");
                    }
                }
            }
            assertThat(auditStore.search(new AuditQuery(null, null, "security_event", null, null, null, null, 10, 0)))
                    .singleElement()
                    .satisfies(event -> {
                        assertThat(event.contextJson()).contains("access_denied");
                        assertThat(event.toString())
                                .doesNotContain(
                                        outsiderBearer, outsider.id(), "local-task-1", "private-upstream-task-1");
                    });
            assertThat(upstreamCalls).hasValue(1);
            assertThat(upstreamTaskId).hasValue("private-upstream-task-1");
            assertThat(writerTasks.get("local-task-1").orElseThrow().statusFingerprint())
                    .startsWith("A:");
        } finally {
            remote.stop(0);
        }
    }
}
