package icu.funkye.clever.tasks;

import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdbcTaskStoreLeaseTest {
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
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            // DB_CLOSE_DELAY=-1 deliberately keeps the in-memory database alive across pooled connections;
            // reset this test-owned table so independent test methods never inherit a previous fixture.
            s.execute("DROP TABLE IF EXISTS clever_provider_task_binding");
            s.execute("DROP TABLE IF EXISTS clever_task_binding");
            s.execute("""
                    CREATE TABLE clever_task_binding (
                      id VARCHAR(36) PRIMARY KEY, provider_type VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway',
                      gateway_id VARCHAR(36) NOT NULL, upstream_task_id_enc TEXT NOT NULL,
                      creator_subject VARCHAR(512), creator_workload_id VARCHAR(64),
                      source_method VARCHAR(128) NOT NULL, source_name VARCHAR(1024),
                      source_entity_id VARCHAR(36), source_entity_version BIGINT,
                      required_permission VARCHAR(128) NOT NULL, visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64), owner_id VARCHAR(64), server_id VARCHAR(36), created_at BIGINT NOT NULL,
                      expires_at BIGINT, updated_at BIGINT NOT NULL, poll_interval_ms BIGINT, next_poll_at BIGINT,
                      status_fingerprint VARCHAR(1024), poll_lease_owner VARCHAR(128), poll_lease_until BIGINT)
                    """);
            s.execute("""
                    CREATE TABLE clever_provider_task_binding (
                      id VARCHAR(36) PRIMARY KEY, provider_type VARCHAR(32) NOT NULL, provider_id VARCHAR(512) NOT NULL,
                      provider_task_id_enc TEXT NOT NULL, creator_subject VARCHAR(512), creator_workload_id VARCHAR(64),
                      source_method VARCHAR(128) NOT NULL, source_name VARCHAR(1024), source_entity_id VARCHAR(128),
                      source_entity_version BIGINT, required_permission VARCHAR(128) NOT NULL, visibility VARCHAR(16) NOT NULL, team_id VARCHAR(64),
                      owner_id VARCHAR(64), server_id VARCHAR(36), created_at BIGINT NOT NULL, expires_at BIGINT,
                      updated_at BIGINT NOT NULL, poll_interval_ms BIGINT, next_poll_at BIGINT,
                      status_fingerprint VARCHAR(128), poll_lease_owner VARCHAR(128), poll_lease_until BIGINT)
                    """);
        }
        store.create(new TaskBinding("task-1", "gateway-1", "upstream-1", "user-1", "tools/call", "demo",
                "tool-1", "tools.execute", Visibility.PUBLIC, null, null, null,
                100, null, 100, 500L, 100L, null, null, null));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void providerNeutralStoragePersistsGrpcAndReadsLegacyFallback() throws Exception {
        TaskBinding existing = store.get("task-1").orElseThrow();
        assertThat(existing.providerType()).isEqualTo(TaskBinding.PROVIDER_MCP_GATEWAY);
        assertThat(existing.providerId()).isEqualTo("gateway-1");
        assertThat(existing.providerTaskId()).isEqualTo("upstream-1");
        assertThat(existing.creatorWorkloadId()).isNull();

        TaskBinding grpc = new TaskBinding("task-2", TaskBinding.PROVIDER_GRPC, "grpc-service-1", "stream-1",
                "user-1", "agent-a", "tools/call", "streaming-demo", "grpc-service-1", 7L, "grpc.invoke",
                Visibility.PRIVATE, null, "user-1", null, 100, null, 100, null, null, null, null, null);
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
        String sql = """
                INSERT INTO clever_task_binding
                (id,provider_type,gateway_id,upstream_task_id_enc,source_method,required_permission,visibility,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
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
                "expired-provider", "gateway-1", "upstream-expired", "user-1",
                "tools/call", "demo", "tool-1", "tools.execute", Visibility.PUBLIC,
                null, null, null, 100L, 150L, 100L, null, null, null, null, null));
        store.create(new TaskBinding(
                "live-provider", "gateway-1", "upstream-live", "user-1",
                "tools/call", "demo", "tool-1", "tools.execute", Visibility.PUBLIC,
                null, null, null, 100L, 500L, 100L, null, null, null, null, null));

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
    void pollLeaseAllowsOnlyOneReplicaAtATime() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();
        assertThat(store.acquirePollLease("task-1", "replica-b", 5_000L, 101L)).isFalse();

        store.completePoll("task-1", "replica-a", 500L, 200L, 150L);

        assertThat(store.acquirePollLease("task-1", "replica-b", 6_000L, 200L)).isTrue();
    }

    @Test
    void terminalFingerprintStopsPollingWithoutDeletingBinding() throws Exception {
        assertThat(store.acquirePollLease("task-1", "replica-a", 5_000L, 100L)).isTrue();

        store.updateStatusFingerprint("task-1", "T:completed", 200L);
        store.completePoll("task-1", "replica-a", 500L, null, 201L);

        assertThat(store.acquirePollLease("task-1", "replica-b", 10_000L, 9_000L)).isFalse();

        TaskBinding terminal = store.get("task-1").orElseThrow();
        assertThat(terminal.statusFingerprint()).isEqualTo("T:completed");
        assertThat(terminal.nextPollAt()).isNull();
        assertThat(terminal.pollLeaseOwner()).isNull();
        assertThat(terminal.pollLeaseUntil()).isNull();
        assertThat(terminal.providerTaskId()).isEqualTo("upstream-1");
    }
}
