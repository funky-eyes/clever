package icu.funkye.clever.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;
import icu.funkye.clever.persistence.jdbc.JdbcNotificationJournal;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcA2ANotificationOutboxTest {
    private HikariDataSource dataSource;
    private JdbcA2AAgentStore store;
    private SecretCipher cipher;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:a2a-outbox;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL, List.of(new A2AJdbcModule())).migrate();
        cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        store = new JdbcA2AAgentStore(dataSource, cipher);
        assertThat(store.supportsTransactionalNotifications()).isTrue();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void createUpdateDeleteAreBoundToDurableToolInvalidations() throws Exception {
        A2AAgentRecord created =
                store.createAndEnqueueNotification(agent("agent-1", "before", Visibility.PUBLIC, null, null, 0L, 1L));
        assertSingleOutbox("PUBLIC", null, "agent-1", "before", "[]");

        clearOutbox();
        createPrivateServerAssociation(created.id());

        A2AAgentRecord update =
                agent(created.id(), "after", Visibility.PRIVATE, null, "owner-1", created.version(), 2L);
        A2AAgentRecord written = store.updateAndEnqueueNotification(update, created.version());
        assertThat(written.name()).isEqualTo("after");

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT visibility,owner_id,entity_key_enc,server_ids_json "
                        + "FROM clever_notification_outbox ORDER BY id")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("visibility")).isEqualToIgnoringCase("PUBLIC");
            assertThat(rs.getString("entity_key_enc")).isNull();
            assertThat(rs.getString("server_ids_json")).contains("server-1");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("visibility")).isEqualToIgnoringCase("PRIVATE");
            assertThat(rs.getString("owner_id")).isEqualTo("owner-1");
            assertThat(rs.getString("entity_key_enc")).isNull();
            assertThat(rs.getString("server_ids_json")).contains("server-1");
            assertThat(rs.next()).isFalse();
        }

        removeServerAssociation();
        clearOutbox();
        A2AAgentRecord beforeDelete = store.get(created.id()).orElseThrow();
        assertThat(store.deleteIfVersionAndEnqueueNotification(beforeDelete)).isTrue();
        assertThat(store.get(created.id())).isEmpty();
        assertSingleOutbox("PRIVATE", "owner-1", "agent-1", "after", "[]");
    }

    @Test
    void outboxFailureRollsBackAgentUpdate() throws Exception {
        A2AAgentRecord created = store.create(agent("agent-rollback", "before", Visibility.PUBLIC, null, null, 0L, 1L));
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        A2AAgentRecord update = agent(created.id(), "after", Visibility.PUBLIC, null, null, created.version(), 2L);
        assertThatThrownBy(() -> store.updateAndEnqueueNotification(update, created.version()))
                .isInstanceOf(Exception.class);

        A2AAgentRecord unchanged = store.get(created.id()).orElseThrow();
        assertThat(unchanged.name()).isEqualTo("before");
        assertThat(unchanged.version()).isEqualTo(created.version());
    }

    @Test
    void credentialRotationAndDisableEraseEncryptedA2AAuthOnH2() throws Exception {
        ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
        String bearerSecret = "h2-bearer-secret";
        JsonNode bearer = json.createObjectNode().put("token", bearerSecret);
        A2AAgentRecord initial = agent("agent-auth-h2", "auth-h2", Visibility.PUBLIC, null, null, 0L, 1L);
        A2AAgentRecord created = store.createAndEnqueueNotification(withAuth(initial, "bearer", bearer));
        String encrypted = readAuthCiphertext(created.id());
        assertThat(encrypted).startsWith(cipher.currentEnvelopePrefix()).doesNotContain(bearerSecret);
        assertThat(created.authConfig()).isEqualTo(bearer);

        JsonNode apiKey = json.createObjectNode().put("header", "X-API-Key").put("value", "replacement-key");
        A2AAgentRecord rotated =
                store.updateAndEnqueueNotification(withAuth(created, "api_key", apiKey), created.version());
        assertThat(rotated.authConfig()).isEqualTo(apiKey);
        assertThat(cipher.decrypt(readAuthCiphertext(created.id())))
                .contains("replacement-key")
                .doesNotContain(bearerSecret);
        assertThatThrownBy(() ->
                        store.updateAndEnqueueNotification(withAuth(created, "bearer", bearer), created.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");

        A2AAgentRecord disabled =
                store.updateAndEnqueueNotification(withAuth(rotated, "none", null), rotated.version());
        assertThat(disabled.authConfig()).isNull();
        assertThat(readAuthCiphertext(created.id())).isNull();
        assertThatThrownBy(() ->
                        store.updateAndEnqueueNotification(withAuth(rotated, "api_key", apiKey), rotated.version()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(readAuthCiphertext(created.id())).isNull();
    }

    @Test
    void replicasObserveCredentialRotationAndOrderedDurableA2AInvalidations() throws Exception {
        JdbcA2AAgentStore replicaTwo = new JdbcA2AAgentStore(dataSource, cipher);
        JdbcNotificationJournal journalOne = new JdbcNotificationJournal(dataSource, cipher);
        JdbcNotificationJournal journalTwo = new JdbcNotificationJournal(dataSource, cipher);
        ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
        JsonNode originalAuth = json.createObjectNode().put("token", "replica-one-token");
        A2AAgentRecord created = store.createAndEnqueueNotification(withAuth(
                agent("agent-two-replicas", "replicated-agent", Visibility.PUBLIC, null, null, 0L, 1L),
                "bearer",
                originalAuth));
        assertThat(journalTwo.readAfter(0L, 10)).isEmpty();
        assertThat(journalOne.dispatchPending(10)).isEqualTo(1);
        var createEvents = journalTwo.readAfter(0L, 10);
        assertThat(createEvents).hasSize(1);
        assertThat(createEvents.getFirst().entityId()).isEqualTo(created.id());
        assertThat(createEvents.getFirst().payload()).isNull();
        assertThat(createEvents.getFirst().entityKey()).isNull();
        long cursor = createEvents.getFirst().sequence();

        // Replica 2 reads the committed credential from the same durable JDBC
        // store; no node-local credential cache should preserve the old value.
        A2AAgentRecord secondView = replicaTwo.get(created.id()).orElseThrow();
        assertThat(secondView.authConfig()).isEqualTo(originalAuth);
        JsonNode rotatedConfig =
                json.createObjectNode().put("header", "X-API-Key").put("value", "replica-two-key");
        A2AAgentRecord rotated = replicaTwo.updateAndEnqueueNotification(
                withAuth(secondView, "api_key", rotatedConfig), secondView.version());
        assertThat(store.get(created.id()).orElseThrow().authConfig()).isEqualTo(rotatedConfig);
        assertThatThrownBy(() -> store.updateAndEnqueueNotification(
                        withAuth(created, "bearer", originalAuth), created.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");

        assertThat(journalTwo.dispatchPending(10)).isEqualTo(1);
        var rotateEvents = journalOne.readAfter(cursor, 10);
        assertThat(rotateEvents).hasSize(1);
        assertThat(rotateEvents.getFirst().sequence()).isGreaterThan(cursor);
        assertThat(rotateEvents.getFirst().entityId()).isEqualTo(created.id());
        assertThat(rotateEvents.getFirst().payload()).isNull();
        cursor = rotateEvents.getFirst().sequence();

        A2AAgentRecord cleared = store.updateAndEnqueueNotification(withAuth(rotated, "none", null), rotated.version());
        assertThat(replicaTwo.get(created.id()).orElseThrow().authConfig()).isNull();
        assertThat(readAuthCiphertext(created.id())).isNull();
        assertThat(journalOne.dispatchPending(10)).isEqualTo(1);
        var clearEvents = journalTwo.readAfter(cursor, 10);
        assertThat(clearEvents).hasSize(1);
        assertThat(clearEvents.getFirst().sequence()).isGreaterThan(cursor);
        assertThat(clearEvents.getFirst().entityId()).isEqualTo(created.id());
        assertThat(clearEvents.getFirst().payload()).isNull();

        assertThatThrownBy(() -> replicaTwo.updateAndEnqueueNotification(
                        withAuth(rotated, "api_key", rotatedConfig), rotated.version()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(replicaTwo.get(cleared.id()).orElseThrow().authConfig()).isNull();
        assertThat(journalTwo.dispatchPending(10)).isZero();
        assertThat(journalOne.readAfter(clearEvents.getFirst().sequence(), 10)).isEmpty();
    }

    private static A2AAgentRecord withAuth(A2AAgentRecord source, String type, JsonNode config) {
        return new A2AAgentRecord(
                source.id(),
                source.name(),
                source.endpointUrl(),
                source.agentType(),
                source.protocolVersion(),
                source.description(),
                source.passthroughHeaders(),
                type,
                config,
                source.tags(),
                source.timeoutMs(),
                source.enabled(),
                source.visibility(),
                source.teamId(),
                source.ownerId(),
                source.createdAt(),
                source.updatedAt() + 1,
                source.version());
    }

    private String readAuthCiphertext(String id) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement ps =
                        connection.prepareStatement("SELECT auth_config_enc FROM clever_a2a_agent WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private void createPrivateServerAssociation(String agentId) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_server(id,name,tags_json,enabled,visibility,owner_id,created_at,updated_at,version) "
                            + "VALUES ('server-1','server','[]',TRUE,'PRIVATE','owner-1',1,1,0)");
            s.executeUpdate("INSERT INTO clever_server_entity(server_id,entity_type,entity_id) "
                    + "VALUES ('server-1','a2a','" + agentId + "')");
        }
    }

    private void removeServerAssociation() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM clever_server_entity WHERE server_id='server-1'");
            s.executeUpdate("DELETE FROM clever_server WHERE id='server-1'");
        }
    }

    private void assertSingleOutbox(
            String visibility, String ownerId, String entityId, String entityKey, String serverIds) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery("SELECT event_type,visibility,owner_id,entity_id,entity_key_enc,server_ids_json "
                                + "FROM clever_notification_outbox ORDER BY id")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("visibility")).isEqualToIgnoringCase(visibility);
            if (ownerId == null) assertThat(rs.getString("owner_id")).isNull();
            else assertThat(rs.getString("owner_id")).isEqualTo(ownerId);
            assertThat(rs.getString("entity_id")).isEqualTo(entityId);
            assertThat(entityKey).isNotBlank();
            assertThat(rs.getString("entity_key_enc")).isNull();
            assertThat(rs.getString("server_ids_json")).isEqualTo(serverIds);
            assertThat(rs.next()).isFalse();
        }
    }

    private void clearOutbox() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM clever_notification_outbox");
        }
    }

    private static A2AAgentRecord agent(
            String id,
            String name,
            Visibility visibility,
            String teamId,
            String ownerId,
            long version,
            long updatedAt) {
        return new A2AAgentRecord(
                id,
                name,
                "https://example.test/a2a/" + id,
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                null,
                null,
                List.of(),
                null,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                updatedAt,
                version);
    }
}
