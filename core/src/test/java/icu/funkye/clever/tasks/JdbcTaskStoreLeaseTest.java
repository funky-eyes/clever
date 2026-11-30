package icu.funkye.clever.tasks;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcTaskStoreLeaseTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HikariDataSource dataSource;
    private JdbcTaskStore store;
    private SecretCipher cipher;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:task-lease;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
        store = new JdbcTaskStore(dataSource, cipher);
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            // DB_CLOSE_DELAY=-1 deliberately keeps the in-memory database alive across pooled connections;
            // reset this test-owned table so independent test methods never inherit a previous fixture.
            s.execute("DROP TABLE IF EXISTS clever_provider_task_binding");
            s.execute("DROP TABLE IF EXISTS clever_task_binding");
            s.execute(
                    """
                    CREATE TABLE clever_task_binding (
                      id VARCHAR(36) PRIMARY KEY, provider_type VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway',
                      gateway_id VARCHAR(36) NOT NULL, upstream_task_id_enc TEXT NOT NULL,
                      creator_subject VARCHAR(512), creator_workload_id VARCHAR(64),
                      source_method VARCHAR(128) NOT NULL, source_name VARCHAR(1024),
                      source_entity_id VARCHAR(36), source_entity_version BIGINT,
                      required_permission VARCHAR(128) NOT NULL, visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64), owner_id VARCHAR(64), server_id VARCHAR(36), created_at BIGINT NOT NULL,
                      expires_at BIGINT, updated_at BIGINT NOT NULL, upstream_updated_at BIGINT,
                      upstream_updated_at_seconds BIGINT, upstream_updated_at_nanos INTEGER,
                      poll_interval_ms BIGINT, next_poll_at BIGINT,
                      status_fingerprint VARCHAR(1024), poll_lease_owner VARCHAR(128), poll_lease_until BIGINT)
                    """);
            s.execute(
                    """
                    CREATE TABLE clever_provider_task_binding (
                      id VARCHAR(36) PRIMARY KEY, provider_type VARCHAR(32) NOT NULL, provider_id VARCHAR(512) NOT NULL,
                      provider_task_id_enc TEXT NOT NULL, creator_subject VARCHAR(512), creator_workload_id VARCHAR(64),
                      source_method VARCHAR(128) NOT NULL, source_name VARCHAR(1024), source_entity_id VARCHAR(128),
                      source_entity_version BIGINT, required_permission VARCHAR(128) NOT NULL, visibility VARCHAR(16) NOT NULL, team_id VARCHAR(64),
                      owner_id VARCHAR(64), server_id VARCHAR(36), created_at BIGINT NOT NULL, expires_at BIGINT,
                      updated_at BIGINT NOT NULL, upstream_updated_at BIGINT,
                      upstream_updated_at_seconds BIGINT, upstream_updated_at_nanos INTEGER,
                      poll_interval_ms BIGINT, next_poll_at BIGINT,
                      status_fingerprint VARCHAR(128), poll_lease_owner VARCHAR(128), poll_lease_until BIGINT)
                    """);
        }
        store.create(new TaskBinding(
                "task-1",
                "gateway-1",
                "upstream-1",
                "user-1",
                "tools/call",
                "demo",
                "tool-1",
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                100,
                null,
                100,
                500L,
                100L,
                null,
                null,
                null));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void directProxyTaskHandoffAcrossJdbcReplicasEnforcesWorkloadAndGatewayVersion() throws Exception {
        AtomicInteger upstreamGet = new AtomicInteger();
        AtomicInteger upstreamCancel = new AtomicInteger();
        AtomicReference<String> upstreamHandle = new AtomicReference<>();
        String created = Instant.now().toString();
        String updated = Instant.parse(created).plusSeconds(1).toString();
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/mcp", exchange -> {
            try {
                JsonNode rpc = JSON.readTree(exchange.getRequestBody().readAllBytes());
                String method = rpc.path("method").asText();
                ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", rpc.get("id").deepCopy());
                ObjectNode result = response.putObject("result").put("resultType", "complete");
                if ("tasks/get".equals(method)) {
                    upstreamGet.incrementAndGet();
                    upstreamHandle.set(rpc.path("params").path("taskId").asText());
                    result.put("taskId", "private-upstream-task-1")
                            .put("status", "working")
                            .put("createdAt", created)
                            .put("lastUpdatedAt", updated)
                            .put("ttlMs", 600_000L)
                            .put("pollIntervalMs", 500L);
                } else if ("tasks/cancel".equals(method)) {
                    upstreamCancel.incrementAndGet();
                    upstreamHandle.set(rpc.path("params").path("taskId").asText());
                } else {
                    throw new IllegalStateException("Unexpected method: " + method);
                }
                byte[] payload = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } catch (Exception error) {
                byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, payload.length);
                exchange.getResponseBody().write(payload);
            } finally {
                exchange.close();
            }
        });
        httpServer.start();
        try {
            String endpoint = "http://127.0.0.1:" + httpServer.getAddress().getPort() + "/mcp";
            GatewayRecord gateway = new GatewayRecord(
                    "direct-gateway",
                    "direct-gateway",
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
                    7L,
                    0,
                    0,
                    0,
                    GatewayMode.DIRECT_PROXY);
            AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway);
            RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                    RegistryStore.class.getClassLoader(),
                    new Class<?>[] {RegistryStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getGateway" ->
                            current.get().id().equals(args[0]) ? Optional.of(current.get()) : Optional.empty();
                        case "getGatewayPreviewMetadata" ->
                            current.get().id().equals(args[0])
                                    ? Optional.of(GatewayPreviewMetadata.from(current.get()))
                                    : Optional.empty();
                        default -> throw new AssertionError("Unexpected registry method: " + method.getName());
                    });
            JdbcTaskStore replicaA = new JdbcTaskStore(dataSource, cipher);
            // Fresh JDBC and crypto instances simulate a distinct process with the same shared encryption key.
            byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
            SecretCipher secondCipher =
                    SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
            JdbcTaskStore replicaB = new JdbcTaskStore(dataSource, secondCipher);
            UpstreamTargetPolicy targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            HttpClient http = HttpClient.newHttpClient();
            GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, targetPolicy);
            McpUpstreamClient upstream = UpstreamTestAccess.mcpClient(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, targetPolicy, oauth);
            TaskProxyService serviceA = new TaskProxyService(registry, replicaA, null);
            TaskProxyService serviceB = new TaskProxyService(registry, replicaB, upstream);

            Principal creator = new Principal(
                    "user-1",
                    CredentialType.SESSION,
                    Set.of("tools.execute"),
                    Map.of(),
                    null,
                    false,
                    null,
                    new WorkloadIdentity("agent-a", WorkloadKind.AGENT, "agent-a", null));
            GatewayRequest selected = new GatewayRequest(
                            "POST",
                            "/mcp",
                            null,
                            Map.of("X-Context-Forge-Gateway-Id", List.of(gateway.id())),
                            new byte[0],
                            null)
                    .withPrincipal(creator);
            ObjectNode capability = JSON.createObjectNode();
            capability
                    .putObject("_meta")
                    .putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("extensions")
                    .putObject(TaskCapability.EXTENSION_ID);
            ObjectNode remoteTask = JSON.createObjectNode()
                    .put("resultType", "task")
                    .put("taskId", "private-upstream-task-1")
                    .put("status", "working")
                    .put("createdAt", created)
                    .put("lastUpdatedAt", created)
                    .put("ttlMs", 600_000L);

            JsonNode result =
                    serviceA.bindDirectGatewayToolTask(gateway, "long-running", remoteTask, capability, selected);
            String localId = result.path("taskId").asText();
            assertThat(localId).isNotBlank().isNotEqualTo("private-upstream-task-1");
            TaskBinding shared = replicaB.get(localId).orElseThrow();
            assertThat(shared.creatorSubject()).isEqualTo("user-1");
            assertThat(shared.creatorWorkloadId()).isEqualTo("agent-a");
            assertThat(shared.sourceEntityVersion()).isEqualTo(7L);
            assertThat(shared.upstreamTaskId()).isEqualTo("private-upstream-task-1");
            try (Connection conn = dataSource.getConnection();
                    PreparedStatement ps = conn.prepareStatement(
                            "SELECT provider_task_id_enc FROM clever_provider_task_binding WHERE id=?")) {
                ps.setString(1, localId);
                try (var rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).doesNotContain("private-upstream-task-1");
                }
            }

            ObjectNode params = JSON.createObjectNode().put("taskId", localId);
            params.set("_meta", capability.path("_meta").deepCopy());
            assertThat(serviceB.get(params, selected, null).path("taskId").asText())
                    .isEqualTo(localId);
            assertThat(upstreamHandle).hasValue("private-upstream-task-1");
            assertThat(upstreamGet).hasValue(1);
            assertThat(serviceB.cancel(params, selected, null)
                            .path("resultType")
                            .asText())
                    .isEqualTo("complete");
            assertThat(upstreamCancel).hasValue(1);

            // Restrict the *same* workload ID to named Servers after creation.
            // A Task scoped to the root Gateway must no longer be callable.
            Principal narrowed = new Principal(
                    "user-1",
                    CredentialType.SESSION,
                    Set.of("tools.execute"),
                    Map.of(),
                    null,
                    false,
                    null,
                    new WorkloadIdentity("agent-a", WorkloadKind.AGENT, "agent-a", Set.of("server-1")));
            assertThatThrownBy(() -> serviceB.get(params, selected.withPrincipal(narrowed), null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Task not found");
            assertThat(upstreamGet).hasValue(1);

            // A different user with the same workload ID still cannot claim
            // a Task created by user-1 on another service replica.
            Principal anotherUser = new Principal(
                    "user-2",
                    CredentialType.SESSION,
                    Set.of("tools.execute"),
                    Map.of(),
                    null,
                    false,
                    null,
                    new WorkloadIdentity("agent-a", WorkloadKind.AGENT, "agent-a", null));
            assertThatThrownBy(() -> serviceB.get(params, selected.withPrincipal(anotherUser), null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Task not found");
            assertThat(upstreamGet).hasValue(1);

            GatewayRequest wrongSelector =
                    selected.withHeaders(Map.of("X-Context-Forge-Gateway-Id", List.of("another-gateway")));
            assertThatThrownBy(() -> serviceB.get(params, wrongSelector, null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Task not found");

            current.set(new GatewayRecord(
                    gateway.id(),
                    gateway.name(),
                    gateway.url(),
                    gateway.transport(),
                    gateway.authType(),
                    gateway.oauthConfig(),
                    true,
                    gateway.visibility(),
                    gateway.teamId(),
                    gateway.ownerId(),
                    gateway.addHeaders(),
                    gateway.removeHeaders(),
                    gateway.createdAt(),
                    gateway.updatedAt() + 1,
                    gateway.version() + 1,
                    0,
                    0,
                    0,
                    GatewayMode.DIRECT_PROXY));
            assertThatThrownBy(() -> serviceB.get(params, selected, null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Task not found");
            assertThat(upstreamGet).hasValue(1);

            assertThat(replicaA.delete(localId)).isTrue();
            assertThat(replicaB.get(localId)).isEmpty();
        } finally {
            httpServer.stop(0);
        }
    }

    @Test
    void providerNeutralStoragePersistsGrpcAndReadsLegacyFallback() throws Exception {
        TaskBinding existing = store.get("task-1").orElseThrow();
        assertThat(existing.providerType()).isEqualTo(TaskBinding.PROVIDER_MCP_GATEWAY);
        assertThat(existing.providerId()).isEqualTo("gateway-1");
        assertThat(existing.providerTaskId()).isEqualTo("upstream-1");
        assertThat(existing.creatorWorkloadId()).isNull();

        TaskBinding grpc = new TaskBinding(
                "task-2",
                TaskBinding.PROVIDER_GRPC,
                "grpc-service-1",
                "stream-1",
                "user-1",
                "agent-a",
                "tools/call",
                "streaming-demo",
                "grpc-service-1",
                7L,
                "grpc.invoke",
                Visibility.PRIVATE,
                null,
                "user-1",
                null,
                100,
                null,
                100,
                null,
                null,
                null,
                null,
                null);
        TaskBinding persistedGrpc = store.create(grpc);
        assertThat(persistedGrpc.providerType()).isEqualTo(TaskBinding.PROVIDER_GRPC);
        assertThat(persistedGrpc.providerId()).isEqualTo("grpc-service-1");
        assertThat(persistedGrpc.providerTaskId()).isEqualTo("stream-1");
        assertThat(persistedGrpc.creatorWorkloadId()).isEqualTo("agent-a");
        assertThat(persistedGrpc.sourceEntityVersion()).isEqualTo(7L);

        insertLegacyTask("legacy-task", "legacy-gateway", "legacy-upstream");
        TaskBinding legacy = store.get("legacy-task").orElseThrow();
        assertThat(legacy.providerType()).isEqualTo(TaskBinding.PROVIDER_MCP_GATEWAY);
        assertThat(legacy.providerId()).isEqualTo("legacy-gateway");
        assertThat(legacy.providerTaskId()).isEqualTo("legacy-upstream");
    }

    private void insertLegacyTask(String id, String gatewayId, String upstreamTaskId) throws Exception {
        String sql =
                """
                INSERT INTO clever_task_binding
                (id,provider_type,gateway_id,upstream_task_id_enc,source_method,required_permission,visibility,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, TaskBinding.PROVIDER_MCP_GATEWAY);
            ps.setString(3, gatewayId);
            ps.setString(4, cipher.encrypt(upstreamTaskId));
            ps.setString(5, "tools/call");
            ps.setString(6, "tools.execute");
            ps.setString(7, Visibility.PUBLIC.wireValue());
            ps.setLong(8, 1L);
            ps.setLong(9, 1L);
            ps.executeUpdate();
        }
    }

    @Test
    void deleteExpiredRemovesOnlyElapsedFiniteTtlBindings() throws Exception {
        store.create(new TaskBinding(
                "expired-provider",
                "gateway-1",
                "upstream-expired",
                "user-1",
                "tools/call",
                "demo",
                "tool-1",
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                100L,
                150L,
                100L,
                null,
                null,
                null,
                null,
                null));
        store.create(new TaskBinding(
                "live-provider",
                "gateway-1",
                "upstream-live",
                "user-1",
                "tools/call",
                "demo",
                "tool-1",
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                100L,
                500L,
                100L,
                null,
                null,
                null,
                null,
                null));

        assertThat(store.deleteExpired(200L, 1)).isEqualTo(1);
        assertThat(store.get("expired-provider")).isEmpty();
        assertThat(store.get("live-provider")).isPresent();
        assertThat(store.get("task-1")).isPresent(); // unlimited ttl remains durable
    }

    @Test
    void failedPollReleasesOnlyOwnedLeaseAndSchedulesRetry() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000, 100)).isTrue();

        store.failPoll("task-1", "replica-b", 600L, 200L);
        TaskBinding stillOwned = store.get("task-1").orElseThrow();
        assertThat(stillOwned.pollLeaseOwner()).isEqualTo("replica-a");

        store.failPoll("task-1", "replica-a", 700L, 250L);
        TaskBinding released = store.get("task-1").orElseThrow();
        assertThat(released.pollLeaseOwner()).isNull();
        assertThat(released.pollLeaseUntil()).isNull();
        assertThat(released.nextPollAt()).isEqualTo(700L);
        assertThat(released.updatedAt()).isEqualTo(250L);
    }

    @Test
    void canonicalProviderRowPreventsConditionalMutationFallbackToLegacyDuplicate() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement insert = c.prepareStatement(
                        """
                     INSERT INTO clever_task_binding
                     (id,provider_type,gateway_id,upstream_task_id_enc,source_method,required_permission,visibility,
                      created_at,updated_at,next_poll_at,poll_lease_owner,poll_lease_until)
                     VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                     """)) {
            insert.setString(1, "task-1");
            insert.setString(2, TaskBinding.PROVIDER_MCP_GATEWAY);
            insert.setString(3, "legacy-gateway");
            insert.setString(4, cipher.encrypt("legacy-upstream"));
            insert.setString(5, "tools/call");
            insert.setString(6, "tools.execute");
            insert.setString(7, "public");
            insert.setLong(8, 100L);
            insert.setLong(9, 100L);
            insert.setLong(10, 100L);
            insert.setString(11, "legacy-owner");
            insert.setLong(12, 5_000L);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }

        // Canonical provider row is not due, so acquire must return false rather than leasing the legacy duplicate.
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_provider_task_binding SET next_poll_at=? WHERE id=?")) {
            ps.setLong(1, 1_000L);
            ps.setString(2, "task-1");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThat(store.acquirePollLease("task-1", "replica-a", 6_000L, 200L)).isFalse();

        // A wrong owner on the canonical provider row must not release/schedule the legacy duplicate either.
        store.completePoll("task-1", "legacy-owner", 300L, 210L);
        store.failPoll("task-1", "legacy-owner", 400L, 220L);

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT poll_lease_owner,poll_lease_until,next_poll_at"
                        + " FROM clever_task_binding WHERE id=?")) {
            ps.setString(1, "task-1");
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("legacy-owner");
                assertThat(rs.getLong(2)).isEqualTo(5_000L);
                assertThat(rs.getLong(3)).isEqualTo(100L);
            }
        }
    }

    @Test
    void pollLeaseAllowsOnlyOneReplicaAtATime() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();
        assertThat(store.acquirePollLease("task-1", "replica-b", 5_000L, 101L)).isFalse();

        store.completePoll("task-1", "replica-a", 200L, 150L);

        assertThat(store.acquirePollLease("task-1", "replica-b", 6_000L, 200L)).isTrue();
    }

    @Test
    void upstreamTaskVersionPreservesSubmillisecondOrdering() throws Exception {
        Instant newer = Instant.parse("2026-08-26T00:00:01.000900Z");
        Instant older = Instant.parse("2026-08-26T00:00:01.000100Z");

        assertThat(store.updateRuntimeHintsIfNewer("task-1", newer, 5_000L, 400L, 110L, null))
                .isTrue();
        assertThat(store.updateRuntimeHintsIfNewer("task-1", older, 2_000L, 50L, 120L, null))
                .isFalse();

        assertThat(store.runtimeObservationIsStale("task-1", older)).isTrue();
        assertThat(store.runtimeObservationIsStale("task-1", newer)).isFalse();

        TaskBinding retained = store.get("task-1").orElseThrow();
        assertThat(retained.expiresAt()).isEqualTo(5_000L);
        assertThat(retained.pollIntervalMs()).isEqualTo(400L);
    }

    @Test
    void legacyMillisAdvanceStillFencesFullPrecisionRefresh() throws Exception {
        Instant precise = Instant.parse("2026-08-26T00:00:01.000900Z");
        assertThat(store.updateRuntimeHintsIfNewer("task-1", precise, 5_000L, 400L, 110L, null))
                .isTrue();

        // Simulate an older binary in a rolling upgrade: it can only advance the compatibility millisecond column
        // and runtime hints, leaving the full-precision tuple unchanged.
        long legacyMillis = precise.plusMillis(10L).toEpochMilli();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_provider_task_binding"
                        + " SET upstream_updated_at=?,expires_at=?,poll_interval_ms=? WHERE id=?")) {
            ps.setLong(1, legacyMillis);
            ps.setLong(2, 9_000L);
            ps.setLong(3, 900L);
            ps.setString(4, "task-1");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        Instant betweenPreciseAndLegacy = precise.plusMillis(5L);
        assertThat(store.updateRuntimeHintsIfNewer("task-1", betweenPreciseAndLegacy, 2_000L, 50L, 120L, null))
                .isFalse();
        assertThat(store.runtimeObservationIsStale("task-1", betweenPreciseAndLegacy))
                .isTrue();

        TaskBinding retained = store.get("task-1").orElseThrow();
        assertThat(retained.expiresAt()).isEqualTo(9_000L);
        assertThat(retained.pollIntervalMs()).isEqualTo(900L);
    }

    @Test
    void durableTaskEventDetectsOnlyStrictlyOlderUpstreamVersion() throws Exception {
        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 5_000L, 400L, 110L, null))
                .isTrue();

        assertThat(store.runtimeObservationIsStale("task-1", 1_999L)).isTrue();
        assertThat(store.runtimeObservationIsStale("task-1", 2_000L)).isFalse();
        assertThat(store.runtimeObservationIsStale("task-1", 2_001L)).isFalse();
        assertThat(store.runtimeObservationIsStale("missing", 1L)).isFalse();
    }

    @Test
    void upstreamTaskVersionRejectsStrictlyOlderRuntimeHints() throws Exception {
        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 5_000L, 400L, 110L, null))
                .isTrue();
        assertThat(store.updateRuntimeHintsIfNewer("task-1", 1_500L, 2_000L, 50L, 120L, null))
                .isFalse();

        TaskBinding retained = store.get("task-1").orElseThrow();
        assertThat(retained.expiresAt()).isEqualTo(5_000L);
        assertThat(retained.pollIntervalMs()).isEqualTo(400L);
    }

    @Test
    void explicitVersionWatermarkFencesOlderInFlightPollWithoutChangingHints() throws Exception {
        Instant older = Instant.parse("2026-08-26T00:00:01Z");
        Instant newer = Instant.parse("2026-08-26T00:00:02Z");
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        assertThat(store.updateRuntimeHintsIfNewer("task-1", newer, 9_000L, 50L, 120L, null))
                .isFalse();
        assertThat(store.advanceRuntimeVersionIfNewer("task-1", newer, false, 121L))
                .isTrue();

        TaskBinding watermarked = store.get("task-1").orElseThrow();
        assertThat(watermarked.expiresAt()).isNull();
        assertThat(watermarked.pollIntervalMs()).isEqualTo(500L);
        assertThat(watermarked.pollLeaseOwner()).isEqualTo("replica-a");

        assertThat(store.updateRuntimeHintsIfNewer("task-1", older, 2_000L, 25L, 130L, "replica-a"))
                .isFalse();
        assertThat(store.runtimeObservationIsStale("task-1", older)).isTrue();
    }

    @Test
    void taskFingerprintCannotCommitAgainstSupersededUpstreamVersion() throws Exception {
        Instant older = Instant.parse("2026-08-26T00:00:01Z");
        Instant newer = Instant.parse("2026-08-26T00:00:02Z");
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();
        assertThat(store.updateRuntimeHintsIfNewer("task-1", older, null, 500L, 120L, "replica-a"))
                .isTrue();

        assertThat(store.advanceRuntimeVersionIfNewer("task-1", newer, false, 130L))
                .isTrue();

        assertThat(store.updateStatusFingerprint("task-1", "replica-a", older, "T:stale-terminal", 140L))
                .isFalse();
        assertThat(store.updateStatusFingerprint("task-1", "replica-a", newer, "A:current", 141L))
                .isTrue();

        TaskBinding current = store.get("task-1").orElseThrow();
        assertThat(current.statusFingerprint()).isEqualTo("A:current");
    }

    @Test
    void nonterminalVersionWatermarkCannotAdvancePastPersistedTerminalFingerprint() throws Exception {
        Instant newer = Instant.parse("2026-08-26T00:00:02Z");
        store.updateStatusFingerprint("task-1", "T:completed", 110L);

        assertThat(store.advanceRuntimeVersionIfNewer("task-1", newer, false, 120L))
                .isFalse();
        assertThat(store.advanceRuntimeVersionIfNewer("task-1", newer, true, 121L))
                .isTrue();
    }

    @Test
    void leasedObservationLeavesNextPollSchedulingToCompletion() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, null, null, 120L, "replica-a"))
                .isTrue();
        TaskBinding observed = store.get("task-1").orElseThrow();
        assertThat(observed.pollIntervalMs()).isNull();
        assertThat(observed.nextPollAt()).isNull();

        store.completePoll("task-1", "replica-a", 650L, 150L);
        TaskBinding completed = store.get("task-1").orElseThrow();
        assertThat(completed.nextPollAt()).isEqualTo(650L);
    }

    @Test
    void explicitObservationCanStillTightenPendingPollDeadline() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_provider_task_binding SET next_poll_at=? WHERE id=?")) {
            ps.setLong(1, 1_000L);
            ps.setString(2, "task-1");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, null, 50L, 120L, null))
                .isTrue();

        TaskBinding refreshed = store.get("task-1").orElseThrow();
        assertThat(refreshed.pollIntervalMs()).isEqualTo(50L);
        assertThat(refreshed.nextPollAt()).isEqualTo(170L);
    }

    @Test
    void explicitRuntimeRefreshCannotMutateWhileBackgroundLeaseIsActive() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 5_000L, 50L, 120L, null))
                .isFalse();
        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 5_000L, 50L, 120L, "replica-a"))
                .isTrue();

        TaskBinding retained = store.get("task-1").orElseThrow();
        assertThat(retained.expiresAt()).isEqualTo(5_000L);
        assertThat(retained.pollIntervalMs()).isEqualTo(50L);
        assertThat(retained.pollLeaseOwner()).isEqualTo("replica-a");
    }

    @Test
    void acquiringLeaseClearsDueDeadlineUntilCompletion() throws Exception {
        assertThat(store.get("task-1").orElseThrow().nextPollAt()).isEqualTo(100L);

        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        TaskBinding leased = store.get("task-1").orElseThrow();
        assertThat(leased.nextPollAt()).isNull();
        assertThat(leased.pollLeaseOwner()).isEqualTo("replica-a");
    }

    @Test
    void shorterRuntimeHintCannotBeDelayedByStaleLeaseCompletion() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        store.updateRuntimeHints("task-1", null, 900L, 120L);
        store.updateRuntimeHints("task-1", null, 50L, 130L);
        store.completePoll("task-1", "replica-a", 1_050L, 150L);

        TaskBinding completed = store.get("task-1").orElseThrow();
        assertThat(completed.pollIntervalMs()).isEqualTo(50L);
        assertThat(completed.nextPollAt()).isEqualTo(180L);
        assertThat(completed.pollLeaseOwner()).isNull();
    }

    @Test
    void longerRuntimeHintCannotPushCurrentLeaseDeadlineBack() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        store.updateRuntimeHints("task-1", null, 50L, 120L);
        store.updateRuntimeHints("task-1", null, 900L, 130L);
        store.completePoll("task-1", "replica-a", 1_050L, 150L);

        TaskBinding completed = store.get("task-1").orElseThrow();
        assertThat(completed.pollIntervalMs()).isEqualTo(900L);
        assertThat(completed.nextPollAt()).isEqualTo(170L);
    }

    @Test
    void missingRuntimePollHintKeepsFallbackCadenceEligible() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        store.updateRuntimeHints("task-1", null, null, 130L);
        store.completePoll("task-1", "replica-a", 650L, 150L);

        TaskBinding completed = store.get("task-1").orElseThrow();
        assertThat(completed.pollIntervalMs()).isNull();
        assertThat(completed.nextPollAt()).isEqualTo(130L);
    }

    @Test
    void completingLeaseDoesNotOverwriteNewerRuntimeHints() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        store.updateRuntimeHints("task-1", null, 900L, 120L);
        store.completePoll("task-1", "replica-a", 300L, 150L);

        TaskBinding completed = store.get("task-1").orElseThrow();
        assertThat(completed.pollIntervalMs()).isEqualTo(900L);
        assertThat(completed.nextPollAt()).isEqualTo(300L);
        assertThat(completed.pollLeaseOwner()).isNull();
        assertThat(completed.pollLeaseUntil()).isNull();
    }

    @Test
    void terminalFingerprintStopsPollingWithoutDeletingBinding() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        store.updateStatusFingerprint("task-1", "T:completed", 200L);
        store.completePoll("task-1", "replica-a", null, 201L);

        assertThat(store.acquirePollLease("task-1", "replica-b", 10_000L, 9_000L))
                .isFalse();

        TaskBinding terminal = store.get("task-1").orElseThrow();
        assertThat(terminal.statusFingerprint()).isEqualTo("T:completed");
        assertThat(terminal.nextPollAt()).isNull();
        assertThat(terminal.pollLeaseOwner()).isNull();
        assertThat(terminal.pollLeaseUntil()).isNull();
        assertThat(terminal.providerTaskId()).isEqualTo("upstream-1");
    }

    @Test
    void expiredLeaseOwnerCannotMutateTaskLifecycleBeforeSteal() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 150L, 100L)).isTrue();

        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 5_000L, 50L, 200L, "replica-a"))
                .isFalse();
        assertThat(store.updateStatusFingerprint("task-1", "replica-a", "T:expired-owner", 200L))
                .isFalse();

        store.completePoll("task-1", "replica-a", 900L, 200L);
        store.failPoll("task-1", "replica-a", 900L, 200L);

        TaskBinding expiredOwner = store.get("task-1").orElseThrow();
        assertThat(expiredOwner.pollLeaseOwner()).isEqualTo("replica-a");
        assertThat(expiredOwner.pollLeaseUntil()).isEqualTo(150L);
        assertThat(expiredOwner.nextPollAt()).isNull();
        assertThat(expiredOwner.statusFingerprint()).isNull();
        assertThat(expiredOwner.pollIntervalMs()).isEqualTo(500L);

        assertThat(store.acquirePollLease("task-1", "replica-b", 500L, 200L)).isTrue();
        assertThat(store.get("task-1").orElseThrow().pollLeaseOwner()).isEqualTo("replica-b");
    }

    @Test
    void staleLeaseOwnerCannotOverwriteTaskFingerprintAfterSteal() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 150L, 100L)).isTrue();
        assertThat(store.acquirePollLease("task-1", "replica-b", 500L, 200L)).isTrue();

        assertThat(store.updateStatusFingerprint("task-1", "replica-a", "T:stale-terminal", 210L))
                .isFalse();
        assertThat(store.updateStatusFingerprint("task-1", "replica-b", "A:current-active", 220L))
                .isTrue();

        TaskBinding current = store.get("task-1").orElseThrow();
        assertThat(current.statusFingerprint()).isEqualTo("A:current-active");
        assertThat(current.pollLeaseOwner()).isEqualTo("replica-b");
    }

    @Test
    void malformedLeaseOwnerWithoutDeadlineFailsClosed() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_provider_task_binding"
                        + " SET expires_at=?,poll_lease_owner=?,poll_lease_until=NULL,next_poll_at=? WHERE id=?")) {
            ps.setLong(1, 150L);
            ps.setString(2, "replica-corrupt");
            ps.setLong(3, 100L);
            ps.setString(4, "task-1");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        assertThat(store.deleteExpiredIfUnleased("task-1", 200L)).isFalse();
        assertThat(store.deleteExpired(200L, 1)).isZero();
        assertThat(store.acquirePollLease("task-1", "replica-b", 500L, 200L)).isFalse();
        assertThat(store.get("task-1")).isPresent();
    }

    @Test
    void authorizedExpiryDeleteCannotRemoveTaskUnderActivePollLease() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 500L, 100L)).isTrue();
        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 150L, 500L, 120L, "replica-a"))
                .isTrue();

        assertThat(store.deleteExpiredIfUnleased("task-1", 200L)).isFalse();
        assertThat(store.get("task-1")).isPresent();

        store.completePoll("task-1", "replica-a", 300L, 201L);
        assertThat(store.deleteExpiredIfUnleased("task-1", 202L)).isTrue();
        assertThat(store.get("task-1")).isEmpty();
    }

    @Test
    void cleanupDoesNotDeleteExpiredTaskWhilePollLeaseIsActive() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 500L, 100L)).isTrue();
        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 150L, 500L, 120L, "replica-a"))
                .isTrue();

        assertThat(store.deleteExpired(200L, 1)).isZero();
        assertThat(store.get("task-1")).isPresent();

        store.completePoll("task-1", "replica-a", 300L, 201L);
        assertThat(store.deleteExpired(202L, 1)).isEqualTo(1);
        assertThat(store.get("task-1")).isEmpty();
    }

    @Test
    void cleanupCanDeleteAfterPollLeaseExpires() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 150L, 100L)).isTrue();
        assertThat(store.updateRuntimeHintsIfNewer("task-1", 2_000L, 120L, 500L, 110L, "replica-a"))
                .isTrue();

        assertThat(store.deleteExpired(200L, 1)).isEqualTo(1);
        assertThat(store.get("task-1")).isEmpty();
    }

    @Test
    void cleanupFailsWhenDriverReportsBatchElementFailure() throws Exception {
        store.updateRuntimeHints("task-1", 150L, 500L, 110L);
        JdbcTaskStore cleanupStore = new JdbcTaskStore(new BatchFailureDeleteDataSource(dataSource), cipher);

        assertThatThrownBy(() -> cleanupStore.deleteExpired(200L, 1))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("batch delete failed");
        assertThat(store.get("task-1")).isPresent();
    }

    @Test
    void cleanupRechecksExpiryAfterCandidateSelection() throws Exception {
        store.updateRuntimeHints("task-1", 150L, 500L, 110L);
        BlockingDeleteDataSource blocking = new BlockingDeleteDataSource(dataSource);
        JdbcTaskStore cleanupStore = new JdbcTaskStore(blocking, cipher);
        FutureTask<Integer> cleanup = new FutureTask<>(() -> cleanupStore.deleteExpired(200L, 1));
        Thread cleanupThread = new Thread(cleanup, "task-cleanup-race-test");
        cleanupThread.start();

        try {
            assertThat(blocking.awaitDeletePrepared()).isTrue();
            // Simulate a concurrent tasks/get learning a newer TTL after cleanup selected the row.
            store.updateRuntimeHints("task-1", 500L, 500L, 201L);
        } finally {
            blocking.allowDelete();
        }

        assertThat(cleanup.get(5, TimeUnit.SECONDS)).isZero();
        cleanupThread.join(5_000L);
        TaskBinding retained = store.get("task-1").orElseThrow();
        assertThat(retained.expiresAt()).isEqualTo(500L);
    }

    private static final class BatchFailureDeleteDataSource implements DataSource {
        private static final String CLEANUP_DELETE =
                "DELETE FROM clever_provider_task_binding WHERE id=? AND expires_at IS NOT NULL AND expires_at<=?"
                        + " AND (poll_lease_owner IS NULL"
                        + " OR (poll_lease_until IS NOT NULL AND poll_lease_until<?))";

        private final DataSource delegate;

        private BatchFailureDeleteDataSource(DataSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrap(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrap(delegate.getConnection(username, password));
        }

        private Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(
                    JdbcTaskStoreLeaseTest.class.getClassLoader(),
                    new Class<?>[] {Connection.class},
                    (connectionProxy, method, args) -> {
                        try {
                            Object value = method.invoke(connection, args);
                            if ("prepareStatement".equals(method.getName())
                                    && args != null
                                    && args.length > 0
                                    && CLEANUP_DELETE.equals(args[0])
                                    && value instanceof PreparedStatement prepared) {
                                return Proxy.newProxyInstance(
                                        JdbcTaskStoreLeaseTest.class.getClassLoader(),
                                        new Class<?>[] {PreparedStatement.class},
                                        (statementProxy, statementMethod, statementArgs) -> {
                                            if ("executeBatch".equals(statementMethod.getName())) {
                                                return new int[] {Statement.EXECUTE_FAILED};
                                            }
                                            try {
                                                return statementMethod.invoke(prepared, statementArgs);
                                            } catch (InvocationTargetException e) {
                                                throw e.getCause();
                                            }
                                        });
                            }
                            return value;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }

    private static final class BlockingDeleteDataSource implements DataSource {
        private static final String CLEANUP_DELETE =
                "DELETE FROM clever_provider_task_binding WHERE id=? AND expires_at IS NOT NULL AND expires_at<=?"
                        + " AND (poll_lease_owner IS NULL"
                        + " OR (poll_lease_until IS NOT NULL AND poll_lease_until<?))";

        private final DataSource delegate;
        private final CountDownLatch deletePrepared = new CountDownLatch(1);
        private final CountDownLatch allowDelete = new CountDownLatch(1);

        private BlockingDeleteDataSource(DataSource delegate) {
            this.delegate = delegate;
        }

        boolean awaitDeletePrepared() throws InterruptedException {
            return deletePrepared.await(5, TimeUnit.SECONDS);
        }

        void allowDelete() {
            allowDelete.countDown();
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrap(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrap(delegate.getConnection(username, password));
        }

        private Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(
                    JdbcTaskStoreLeaseTest.class.getClassLoader(),
                    new Class<?>[] {Connection.class},
                    (proxy, method, args) -> {
                        if ("prepareStatement".equals(method.getName())
                                && args != null
                                && args.length > 0
                                && CLEANUP_DELETE.equals(args[0])) {
                            deletePrepared.countDown();
                            try {
                                if (!allowDelete.await(5, TimeUnit.SECONDS)) {
                                    throw new SQLException("Timed out waiting to release cleanup DELETE");
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new SQLException("Interrupted while waiting to release cleanup DELETE", e);
                            }
                        }
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }
}
