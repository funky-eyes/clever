package icu.funkye.clever.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.localcatalog.LocalCatalogBatchStore;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCatalogStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLocalToolBatchNotificationOutboxTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private HikariDataSource dataSource;
    private JdbcLocalCatalogStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:local-tool-batch-outbox;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL, List.of(new LocalCatalogJdbcModule()))
                .migrate();
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        store = new JdbcLocalCatalogStore(dataSource, cipher);
        assertThat(store.supportsTransactionalBatchNotifications()).isTrue();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void atomicBatchCommitsAllToolsAndInvalidationsTogether() throws Exception {
        List<LocalToolRecord> committed = store.writeToolsAtomicallyAndEnqueueNotifications(List.of(
                LocalCatalogBatchStore.ToolWrite.create(tool("tool-a", "alpha")),
                LocalCatalogBatchStore.ToolWrite.create(tool("tool-b", "beta"))));

        assertThat(committed).extracting(LocalToolRecord::name).containsExactly("alpha", "beta");
        assertThat(store.getTool("tool-a")).isPresent();
        assertThat(store.getTool("tool-b")).isPresent();

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery("SELECT event_type,entity_id FROM clever_notification_outbox ORDER BY id")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("entity_id")).isEqualTo("tool-a");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("entity_id")).isEqualTo("tool-b");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void outboxFailureRollsBackWholeAtomicBatch() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        assertThatThrownBy(() -> store.writeToolsAtomicallyAndEnqueueNotifications(List.of(
                        LocalCatalogBatchStore.ToolWrite.create(tool("tool-a", "alpha")),
                        LocalCatalogBatchStore.ToolWrite.create(tool("tool-b", "beta")))))
                .isInstanceOf(Exception.class);

        assertThat(store.getTool("tool-a")).isEmpty();
        assertThat(store.getTool("tool-b")).isEmpty();
    }

    @Test
    void regularAtomicBatchRetainsLegacyNoOutboxSemantics() throws Exception {
        store.writeToolsAtomically(List.of(
                LocalCatalogBatchStore.ToolWrite.create(tool("tool-a", "alpha")),
                LocalCatalogBatchStore.ToolWrite.create(tool("tool-b", "beta"))));

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_notification_outbox")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    private static LocalToolRecord tool(String id, String name) {
        return new LocalToolRecord(
                id,
                name,
                null,
                "https://example.test/" + id,
                "GET",
                null,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                JSON.createArrayNode(),
                null,
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
    }
}
