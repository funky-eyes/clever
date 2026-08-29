package icu.funkye.clever.tasks;

import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdbcTaskStoreLeaseTest {
    private HikariDataSource dataSource;
    private JdbcTaskStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:task-lease;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        store = new JdbcTaskStore(dataSource,
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key))));
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            // DB_CLOSE_DELAY=-1 deliberately keeps the in-memory database alive across pooled connections;
            // reset this test-owned table so independent test methods never inherit a previous fixture.
            s.execute("DROP TABLE IF EXISTS clever_task_binding");
            s.execute("""
                    CREATE TABLE clever_task_binding (
                      id VARCHAR(36) PRIMARY KEY, provider_type VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway',
                      gateway_id VARCHAR(36) NOT NULL, upstream_task_id_enc TEXT NOT NULL,
                      creator_subject VARCHAR(512), source_method VARCHAR(128) NOT NULL, source_name VARCHAR(1024),
                      source_entity_id VARCHAR(36), required_permission VARCHAR(128) NOT NULL, visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64), owner_id VARCHAR(64), server_id VARCHAR(36), created_at BIGINT NOT NULL,
                      expires_at BIGINT, updated_at BIGINT NOT NULL, poll_interval_ms BIGINT, next_poll_at BIGINT,
                      status_fingerprint VARCHAR(1024), poll_lease_owner VARCHAR(128), poll_lease_until BIGINT)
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
    void providerIdentityDefaultsToMcpAndLegacyStorageRejectsGrpcTasks() throws Exception {
        TaskBinding existing = store.get("task-1").orElseThrow();
        assertThat(existing.providerType()).isEqualTo(TaskBinding.PROVIDER_MCP_GATEWAY);
        assertThat(existing.providerId()).isEqualTo("gateway-1");
        assertThat(existing.providerTaskId()).isEqualTo("upstream-1");

        TaskBinding grpc = new TaskBinding("task-2", TaskBinding.PROVIDER_GRPC, "grpc-service-1", "stream-1",
                "user-1", "tools/call", "streaming-demo", "grpc-service-1", "grpc.invoke",
                Visibility.PRIVATE, null, "user-1", null, 100, null, 100, null, null, null, null, null);
        assertThatThrownBy(() -> store.create(grpc))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only support mcp_gateway tasks");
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
}
