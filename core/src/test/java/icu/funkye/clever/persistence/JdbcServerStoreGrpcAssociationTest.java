package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcServerStoreGrpcAssociationTest {
    @Test
    void roundTripsGrpcAssociationsThroughGenericServerEntityTable() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:server-grpc;DB_CLOSE_DELAY=-1");
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute(
                    """
                    CREATE TABLE clever_server(
                      id VARCHAR(64) PRIMARY KEY,name VARCHAR(255) NOT NULL,description VARCHAR(1024),icon VARCHAR(1024),
                      tags_json CLOB NOT NULL,enabled BOOLEAN NOT NULL,visibility VARCHAR(32) NOT NULL,
                      team_id VARCHAR(64),owner_id VARCHAR(64),created_at BIGINT NOT NULL,updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL)
                    """);
            s.execute(
                    "CREATE TABLE clever_server_incarnation(server_id VARCHAR(64) PRIMARY KEY,incarnation VARCHAR(36) NOT NULL, FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE)");
            s.execute(
                    """
                    CREATE TABLE clever_server_entity(
                      server_id VARCHAR(64) NOT NULL,entity_type VARCHAR(32) NOT NULL,entity_id VARCHAR(128) NOT NULL,
                      PRIMARY KEY(server_id,entity_type,entity_id))
                    """);
            s.execute(
                    """
                    CREATE TABLE clever_grpc_service(
                      id VARCHAR(64) PRIMARY KEY,enabled BOOLEAN NOT NULL,version BIGINT NOT NULL,
                      visibility VARCHAR(32) NOT NULL,team_id VARCHAR(64),owner_id VARCHAR(64))
                    """);
            s.execute(
                    """
                    INSERT INTO clever_grpc_service(id,enabled,version,visibility,team_id,owner_id) VALUES
                      ('grpc-a',TRUE,1,'private',NULL,'owner'),
                      ('grpc-b',TRUE,1,'private',NULL,'owner'),
                      ('grpc-c',TRUE,1,'private',NULL,'owner')
                    """);
        }
        JdbcServerStore store = new JdbcServerStore(dataSource);
        ServerRecord initial = new ServerRecord(
                "s1",
                "server",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("grpc-a", "grpc-b"),
                1,
                1,
                0);
        ServerRecord created = store.create(initial);
        assertThat(created.grpcServiceIds()).containsExactlyInAnyOrder("grpc-a", "grpc-b");

        ServerRecord updated = new ServerRecord(
                created.id(),
                created.name(),
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("grpc-c"),
                created.createdAt(),
                2,
                created.version());
        ServerRecord saved = store.update(updated);
        assertThat(saved.grpcServiceIds()).containsExactly("grpc-c");
        assertThat(store.get("s1").orElseThrow().grpcServiceIds()).containsExactly("grpc-c");
    }
}
