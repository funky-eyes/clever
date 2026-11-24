package icu.funkye.clever.subscriptions;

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
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real Netty HTTP/1 SSE admission and event delivery with two independent
 * JDBC Task and Journal instances sharing a database. No fake TCP ingress
 * or bypass of JWT authentication and MCP method-header validation.
 */
class DirectProxyTaskSubscriptionNettyE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String VERSION = "2026-07-28";
    private static final String JWT_SECRET = "direct-proxy-subscription-e2e-jwt-secret-minimum-32-characters";

    @Test
    @Timeout(30)
    void realHttp1DeliversOpaqueDirectTaskEventFromIndependentJdbcPublisher() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:direct_task_sse_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();

        byte[] encryptionKey = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(encryptionKey)));
        JdbcTaskStore writerTasks = new JdbcTaskStore(ds, cipher);
        JdbcTaskStore readerTasks = new JdbcTaskStore(ds, cipher);
        JdbcNotificationJournal writerJournal = new JdbcNotificationJournal(ds, cipher);
        JdbcNotificationJournal readerJournal = new JdbcNotificationJournal(ds, cipher);

        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("direct-subscription-e2e-admin", null, null, "hash", true, List.of());
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth =
                new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(ds), identities, sessions);
        long epoch = Instant.now().getEpochSecond();
        String bearer = sessions.issue(jwt, admin.id(), null, admin.version(), epoch, epoch + 3600)
                .token();

        GatewayRecord gateway = new GatewayRecord(
                "direct-1",
                "direct",
                "http://127.0.0.1:1/mcp",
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
        AtomicReference<GatewayRecord> authoritative = new AtomicReference<>(gateway);
        RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(),
                new Class<?>[] {RegistryStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getGatewayPreviewMetadata" ->
                        Optional.ofNullable(authoritative.get())
                                .filter(value -> value.id().equals(args[0]))
                                .map(GatewayPreviewMetadata::from);
                    case "getGateway" ->
                        Optional.ofNullable(authoritative.get())
                                .filter(value -> value.id().equals(args[0]));
                    default ->
                        throw new AssertionError(
                                "Direct Task SSE must not enumerate cached Gateway/Tool records: " + method.getName());
                });

        String localId = "direct-task-1";
        String privateUpstreamId = "private-upstream-task-1";
        long now = System.currentTimeMillis();
        Instant observed = Instant.now();
        writerTasks.create(new TaskBinding(
                localId,
                TaskBinding.PROVIDER_MCP_GATEWAY,
                gateway.id(),
                privateUpstreamId,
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
                now,
                now + 600_000L,
                now,
                600_000L,
                now + 600_000L,
                null,
                null,
                null));
        assertThat(readerTasks.get(localId)).isPresent();
        assertThat(readerTasks.get(localId).orElseThrow().upstreamTaskId()).isEqualTo(privateUpstreamId);

        RegistryMcpGatewayService mcp = new RegistryMcpGatewayService(
                registry,
                null,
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
        try (SubscriptionService subscriptions = new SubscriptionService(
                auth, true, registry, null, readerTasks, null, readerJournal, CleverConfig.fromSystem())) {
            Router router = new Router();
            router.post("/mcp", new McpGatewayHandler(mcp, auth, true, subscriptions, null));
            try (NettyHttp1TestServer netty = new NettyHttp1TestServer(router)) {
                ObjectNode params = JSON.createObjectNode();
                params.putObject("notifications").putArray("taskIds").add(localId);
                ObjectNode meta = params.putObject("_meta");
                meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
                meta.putObject("io.modelcontextprotocol/clientCapabilities")
                        .putObject("extensions")
                        .putObject("io.modelcontextprotocol/tasks");
                ObjectNode rpc = JSON.createObjectNode()
                        .put("jsonrpc", "2.0")
                        .put("id", "subscription-1")
                        .put("method", "subscriptions/listen");
                rpc.set("params", params);

                Map<String, List<String>> headers = Map.of(
                        "Accept", List.of("application/json, text/event-stream"),
                        "Mcp-Method", List.of("subscriptions/listen"),
                        "MCP-Protocol-Version", List.of(VERSION),
                        "X-Context-Forge-Gateway-Id", List.of(gateway.id()));
                HttpResponse<java.io.InputStream> response = netty.postStream("/mcp", bearer, rpc.toString(), headers);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("content-type").orElse(""))
                        .startsWith("text/event-stream");

                try (BufferedReader reader =
                        new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String acknowledged = reader.readLine();
                    assertThat(acknowledged).startsWith("data: ");
                    assertThat(JSON.readTree(acknowledged.substring(6))
                                    .path("method")
                                    .asText())
                            .isEqualTo("notifications/subscriptions/acknowledged");
                    assertThat(reader.readLine()).isEmpty();

                    ObjectNode snapshot = JSON.createObjectNode()
                            .put("resultType", "complete")
                            .put("taskId", localId)
                            .put("status", "working")
                            .put("createdAt", observed.toString())
                            .put("lastUpdatedAt", observed.toString())
                            .put("ttlMs", 600_000L);
                    writerJournal.publish(new NotificationEventDraft(
                            NotificationEventType.TASK_UPDATED,
                            "tools.execute",
                            Visibility.PUBLIC,
                            null,
                            null,
                            admin.id(),
                            gateway.id(),
                            localId,
                            null,
                            Set.of(),
                            snapshot,
                            System.currentTimeMillis()));

                    String updated = reader.readLine();
                    assertThat(updated).startsWith("data: ");
                    JsonNode emitted = JSON.readTree(updated.substring(6));
                    assertThat(emitted.path("method").asText()).isEqualTo("notifications/tasks");
                    assertThat(emitted.path("params").path("taskId").asText()).isEqualTo(localId);
                    assertThat(emitted.path("params").path("status").asText()).isEqualTo("working");
                    assertThat(emitted.path("params")
                                    .path("_meta")
                                    .path(SubscriptionService.SUBSCRIPTION_ID_META_KEY)
                                    .asText())
                            .isEqualTo("subscription-1");
                    assertThat(updated).doesNotContain(privateUpstreamId);
                }
            }
        }
    }
}
