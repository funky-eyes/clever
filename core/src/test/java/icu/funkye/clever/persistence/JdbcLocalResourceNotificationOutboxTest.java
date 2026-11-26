package icu.funkye.clever.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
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

class JdbcLocalResourceNotificationOutboxTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private HikariDataSource dataSource;
    private JdbcLocalCatalogStore store;
    private SecretCipher cipher;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:local-resource-outbox;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL, List.of(new LocalCatalogJdbcModule()))
                .migrate();
        cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        store = new JdbcLocalCatalogStore(dataSource, cipher);
        assertThat(store.supportsTransactionalResourceNotifications()).isTrue();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void singleResourceCreateUpdateDeleteAreBoundToDurableInvalidations() throws Exception {
        LocalResourceRecord created = store.createResourceAndEnqueueNotification(
                resource("resource-1", "demo://before", Visibility.PUBLIC, null, null, 0L, 1L));
        assertSingleOutbox("PUBLIC", null, "resource-1", "demo://before", "[]");

        clearOutbox();
        createPrivateServerAssociation(created.id());

        LocalResourceRecord update =
                resource(created.id(), "demo://after", Visibility.PRIVATE, null, "owner-1", created.version(), 2L);
        LocalResourceRecord written = store.updateResourceAndEnqueueNotification(update, created.version());
        assertThat(written.uri()).isEqualTo("demo://after");
        assertThat(written.visibility()).isEqualTo(Visibility.PRIVATE);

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
        LocalResourceRecord beforeDelete = store.getResource(created.id()).orElseThrow();
        assertThat(store.deleteResourceIfVersionAndEnqueueNotification(beforeDelete))
                .isTrue();
        assertThat(store.getResource(created.id())).isEmpty();
        assertSingleOutbox("PRIVATE", "owner-1", "resource-1", "demo://after", "[]");
    }

    @Test
    void outboxFailureRollsBackResourceUpdate() throws Exception {
        LocalResourceRecord created = store.createResource(
                resource("resource-rollback", "demo://before", Visibility.PUBLIC, null, null, 0L, 1L));
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        LocalResourceRecord update =
                resource(created.id(), "demo://after", Visibility.PUBLIC, null, null, created.version(), 2L);
        assertThatThrownBy(() -> store.updateResourceAndEnqueueNotification(update, created.version()))
                .isInstanceOf(Exception.class);

        LocalResourceRecord unchanged = store.getResource(created.id()).orElseThrow();
        assertThat(unchanged.uri()).isEqualTo("demo://before");
        assertThat(unchanged.version()).isEqualTo(created.version());
    }

    private void createPrivateServerAssociation(String resourceId) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_server(id,name,tags_json,enabled,visibility,owner_id,created_at,updated_at,version) "
                            + "VALUES ('server-1','server','[]',TRUE,'PRIVATE','owner-1',1,1,0)");
            s.executeUpdate("INSERT INTO clever_server_entity(server_id,entity_type,entity_id) "
                    + "VALUES ('server-1','resource','" + resourceId + "')");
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
            assertThat(rs.getString("event_type")).isEqualTo("RESOURCES_LIST_CHANGED");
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

    private static LocalResourceRecord resource(
            String id, String uri, Visibility visibility, String teamId, String ownerId, long version, long updatedAt) {
        return new LocalResourceRecord(
                id,
                uri,
                id,
                null,
                "text/plain",
                "body",
                null,
                JSON.createArrayNode(),
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                updatedAt,
                version);
    }
}
