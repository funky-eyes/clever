package icu.funkye.clever.servers;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcServerStoreNotificationOutboxTest {
    private HikariDataSource dataSource;
    private JdbcServerStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:server-notification-outbox;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        store = new JdbcServerStore(dataSource, SecretCipher.fromBase64(Optional.empty()));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void serverScopeMutationQueuesAllVisibleListInvalidationsInSameTransaction() throws Exception {
        ServerRecord created = store.create(server(true, "initial", 0L));
        ServerRecord disabled = new ServerRecord(
                created.id(),
                created.name(),
                created.description(),
                created.icon(),
                created.tags(),
                false,
                created.visibility(),
                created.teamId(),
                created.ownerId(),
                created.toolIds(),
                created.resourceIds(),
                created.promptIds(),
                created.a2aAgentIds(),
                created.grpcServiceIds(),
                created.createdAt(),
                2L,
                created.version());

        ServerRecord updated = store.update(disabled);
        assertThat(updated.enabled()).isFalse();

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT event_type,server_ids_json FROM clever_notification_outbox ORDER BY id")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("server_ids_json")).contains("server-1");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("RESOURCES_LIST_CHANGED");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("PROMPTS_LIST_CHANGED");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void metadataOnlyServerUpdateDoesNotCreateCatalogInvalidation() throws Exception {
        ServerRecord created = store.create(server(true, "initial", 0L));
        ServerRecord renamed = new ServerRecord(
                created.id(),
                "renamed",
                created.description(),
                created.icon(),
                created.tags(),
                created.enabled(),
                created.visibility(),
                created.teamId(),
                created.ownerId(),
                created.toolIds(),
                created.resourceIds(),
                created.promptIds(),
                created.a2aAgentIds(),
                created.grpcServiceIds(),
                created.createdAt(),
                2L,
                created.version());

        store.update(renamed);
        assertThat(outboxCount()).isZero();
    }

    @Test
    void outboxFailureRollsBackServerMutation() throws Exception {
        ServerRecord created = store.create(server(true, "initial", 0L));
        ServerRecord disabled = new ServerRecord(
                created.id(),
                created.name(),
                created.description(),
                created.icon(),
                created.tags(),
                false,
                created.visibility(),
                created.teamId(),
                created.ownerId(),
                created.toolIds(),
                created.resourceIds(),
                created.promptIds(),
                created.a2aAgentIds(),
                created.grpcServiceIds(),
                created.createdAt(),
                2L,
                created.version());
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        assertThatThrownBy(() -> store.update(disabled)).isInstanceOf(Exception.class);
        ServerRecord unchanged = store.get(created.id()).orElseThrow();
        assertThat(unchanged.enabled()).isTrue();
        assertThat(unchanged.version()).isEqualTo(created.version());
    }

    private int outboxCount() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_notification_outbox")) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static ServerRecord server(boolean enabled, String name, long version) {
        return new ServerRecord(
                "server-1",
                name,
                null,
                null,
                List.of(),
                enabled,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                1L,
                1L,
                version);
    }
}
