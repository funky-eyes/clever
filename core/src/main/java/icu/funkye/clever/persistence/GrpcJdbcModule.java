package icu.funkye.clever.persistence;

import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.grpc.GrpcStreamTaskStateStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStateStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Portable JDBC extension module for gRPC service registrations and reflection snapshots. */
public final class GrpcJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "grpc";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(GrpcServiceStore.class, new JdbcGrpcServiceStore(context.dataSource(), context.secretCipher()));
        stores.add(
                GrpcStreamTaskStateStore.class,
                new JdbcGrpcStreamTaskStateStore(context.dataSource(), context.secretCipher()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "gRPC service registrations", GrpcJdbcModule::createServiceTable),
                new JdbcMigration(
                        2, "gRPC reflection snapshots", connection -> createDiscoveryTable(connection, dialect)),
                new JdbcMigration(
                        3, "bounded gRPC stream task state", connection -> createStreamTaskTable(connection, dialect)));
    }

    private static void createServiceTable(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_grpc_service (
                      id VARCHAR(36) PRIMARY KEY,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      target VARCHAR(2048) NOT NULL,
                      description TEXT,
                      reflection_enabled BOOLEAN NOT NULL,
                      tls_enabled BOOLEAN NOT NULL,
                      tls_cert_path VARCHAR(2048),
                      tls_key_path VARCHAR(2048),
                      grpc_metadata_enc TEXT,
                      tags_json TEXT NOT NULL,
                      timeout_ms BIGINT NOT NULL,
                      max_message_bytes BIGINT NOT NULL,
                      enabled BOOLEAN NOT NULL,
                      visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64),
                      owner_id VARCHAR(64),
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
        }
    }

    private static void createStreamTaskTable(Connection connection, DatabaseDialect dialect)
            throws java.sql.SQLException {
        String largeText = dialect.largeTextType();
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_grpc_stream_task (
                      task_id VARCHAR(36) PRIMARY KEY,
                      status VARCHAR(16) NOT NULL,
                      received_messages INTEGER NOT NULL,
                      result_json_enc %s,
                      grpc_status VARCHAR(32),
                      worker_owner VARCHAR(128),
                      worker_lease_until BIGINT,
                      updated_at BIGINT NOT NULL,
                      FOREIGN KEY(task_id) REFERENCES clever_provider_task_binding(id) ON DELETE CASCADE
                    )
                    """
                            .formatted(largeText));
        }
    }

    private static void createDiscoveryTable(Connection connection, DatabaseDialect dialect)
            throws java.sql.SQLException {
        String largeText = dialect.largeTextType();
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_grpc_discovery (
                      service_id VARCHAR(36) PRIMARY KEY,
                      config_version BIGINT NOT NULL,
                      reachable BOOLEAN NOT NULL,
                      service_count INTEGER NOT NULL,
                      method_count INTEGER NOT NULL,
                      descriptor_set_b64 %s,
                      methods_json %s NOT NULL,
                      last_reflection BIGINT NOT NULL,
                      FOREIGN KEY(service_id) REFERENCES clever_grpc_service(id) ON DELETE CASCADE
                    )
                    """
                            .formatted(largeText, largeText));
        }
    }
}
