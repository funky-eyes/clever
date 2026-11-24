package icu.funkye.clever.snapshot;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundedA2ARevocationTest {
    @Test
    void independentReadersStopUsingRevokedAgentAfterFiveSecondsEvenWhenOneRefreshFails() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:bounded-a2a-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var agents = new JdbcA2AAgentStore(ds, cipher);
        agents.create(new A2AAgentRecord(
                "agent",
                "planner",
                "https://example.invalid/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "bearer",
                JsonMapper.builderWithJackson2Defaults()
                        .build()
                        .createObjectNode()
                        .put("token", "old"),
                List.of(),
                2000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                1));
        var caps = new JdbcToolDiscoverySnapshotData.Capabilities(false, true, false);
        var loader = new JdbcCompositeSnapshotLoader(ds, cipher, caps);
        var nanos = new AtomicLong();
        var millis = new AtomicLong(1_000_000);
        var failSecondRefresh = new java.util.concurrent.atomic.AtomicBoolean();
        try (var first = new BoundedSnapshot<>(
                        loader::load, Duration.ofSeconds(1), Duration.ofSeconds(5), nanos::get, millis::get);
                var second = new BoundedSnapshot<>(
                        () -> {
                            if (failSecondRefresh.get()) throw new IllegalStateException("test database unavailable");
                            return loader.load();
                        },
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(5),
                        nanos::get,
                        millis::get)) {
            first.refresh();
            second.refresh();
            assertThat(first.get().catalog().discovery().agentById("agent")).isPresent();
            assertThat(second.get().catalog().discovery().agentById("agent")).isPresent();
            try (var connection = ds.getConnection();
                    var statement =
                            connection.prepareStatement("UPDATE clever_a2a_agent SET enabled=FALSE WHERE id=?")) {
                statement.setString(1, "agent");
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            failSecondRefresh.set(true);
            nanos.set(Duration.ofMillis(4_998).toNanos());
            millis.addAndGet(4_998);
            assertThat(second.get().catalog().discovery().agentById("agent")).isPresent();
            first.refresh();
            second.refresh();
            assertThat(first.get().catalog().discovery().agentById("agent")).isEmpty();
            nanos.set(Duration.ofSeconds(5).toNanos());
            millis.addAndGet(2);
            assertThatThrownBy(second::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(first.get().catalog().discovery().agentById("agent")).isEmpty();
        }
    }
}
