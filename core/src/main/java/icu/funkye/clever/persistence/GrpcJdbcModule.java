package icu.funkye.clever.persistence;

import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Portable JDBC extension module for gRPC service registrations. */
public final class GrpcJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "grpc"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(GrpcServiceStore.class, new JdbcGrpcServiceStore(context.dataSource(), context.secretCipher()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "gRPC service registrations", GrpcJdbcModule::createTables));
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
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
}
