package icu.funkye.clever.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcGrpcNotificationOutboxTest {
    private HikariDataSource dataSource;
    private JdbcGrpcServiceStore store;
    private SecretCipher cipher;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:grpc-outbox;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL, List.of(new GrpcJdbcModule())).migrate();
        cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        store = new JdbcGrpcServiceStore(dataSource, cipher);
        assertThat(store.supportsTransactionalNotifications()).isTrue();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void serviceCrudAndDiscoveryAreBoundToDurableToolInvalidations() throws Exception {
        GrpcServiceRecord created =
                store.createAndEnqueueNotification(service("grpc-1", "before", Visibility.PUBLIC, null, null, 0L, 1L));
        assertSingleOutbox("PUBLIC", null, "grpc-1", "before", "[]");

        clearOutbox();
        createPrivateServerAssociation(created.id());

        GrpcServiceRecord update =
                service(created.id(), "after", Visibility.PRIVATE, null, "owner-1", created.version(), 2L);
        GrpcServiceRecord written = store.updateAndEnqueueNotification(update, created.version());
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

        clearOutbox();
        GrpcDiscoverySnapshot snapshot =
                new GrpcDiscoverySnapshot(written.id(), written.version(), true, 0, List.of(), null, 3L);
        assertThat(store.saveDiscoveryAndEnqueueNotification(snapshot).reachable())
                .isTrue();
        assertSingleOutbox("PRIVATE", "owner-1", "grpc-1", "after", "[\"server-1\"]");

        removeServerAssociation();
        clearOutbox();
        GrpcServiceRecord beforeDelete = store.get(created.id()).orElseThrow();
        assertThat(store.deleteIfVersionAndEnqueueNotification(beforeDelete)).isTrue();
        assertThat(store.get(created.id())).isEmpty();
        assertSingleOutbox("PRIVATE", "owner-1", "grpc-1", "after", "[]");
    }

    @Test
    void outboxFailureRollsBackDiscoveryMutation() throws Exception {
        GrpcServiceRecord created =
                store.create(service("grpc-rollback", "grpc", Visibility.PUBLIC, null, null, 0L, 1L));
        GrpcDiscoverySnapshot snapshot =
                new GrpcDiscoverySnapshot(created.id(), created.version(), true, 0, List.of(), null, 2L);
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        assertThatThrownBy(() -> store.saveDiscoveryAndEnqueueNotification(snapshot))
                .isInstanceOf(Exception.class);
        assertThat(store.discovery(created.id())).isEmpty();
    }

    private void createPrivateServerAssociation(String serviceId) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_server(id,name,tags_json,enabled,visibility,owner_id,created_at,updated_at,version) "
                            + "VALUES ('server-1','server','[]',TRUE,'PRIVATE','owner-1',1,1,0)");
            s.executeUpdate("INSERT INTO clever_server_entity(server_id,entity_type,entity_id) "
                    + "VALUES ('server-1','grpc','" + serviceId + "')");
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

    private static GrpcServiceRecord service(
            String id,
            String name,
            Visibility visibility,
            String teamId,
            String ownerId,
            long version,
            long updatedAt) {
        return new GrpcServiceRecord(
                id,
                name,
                "example.test:443",
                null,
                true,
                false,
                null,
                null,
                null,
                List.of(),
                30_000L,
                4L * 1024 * 1024,
                true,
                visibility,
                teamId,
                ownerId,
                1L,
                updatedAt,
                version);
    }
}
