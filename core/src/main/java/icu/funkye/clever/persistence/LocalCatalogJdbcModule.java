package icu.funkye.clever.persistence;

import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCatalogStore;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** JDBC extension module for locally authored Tool/Resource/Prompt configuration. */
public final class LocalCatalogJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "local_catalog";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(LocalCatalogStore.class, new JdbcLocalCatalogStore(context.dataSource(), context.secretCipher()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "local catalog base tables", LocalCatalogJdbcModule::createTables),
                new JdbcMigration(
                        2, "ContextForge REST passthrough fields", LocalCatalogJdbcModule::addRestPassthroughFields),
                new JdbcMigration(
                        3, "OpenAPI REST request mapping fields", LocalCatalogJdbcModule::addOpenApiRequestFields),
                new JdbcMigration(
                        4,
                        "extension metadata for MCP Apps and protocol extensions",
                        LocalCatalogJdbcModule::addExtensionMetadataFields));
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_local_tool (
                      id VARCHAR(36) PRIMARY KEY,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      display_name VARCHAR(512),
                      url VARCHAR(2048) NOT NULL,
                      request_type VARCHAR(16) NOT NULL,
                      description TEXT,
                      headers_enc TEXT,
                      input_schema TEXT NOT NULL,
                      output_schema TEXT,
                      annotations_json TEXT,
                      jsonpath_filter TEXT,
                      tags_json TEXT NOT NULL,
                      auth_type VARCHAR(64),
                      auth_config_enc TEXT,
                      rate_limit INTEGER,
                      timeout_ms BIGINT,
                      enabled BOOLEAN NOT NULL,
                      visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64),
                      owner_id VARCHAR(64),
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_local_resource (
                      id VARCHAR(36) PRIMARY KEY,
                      uri TEXT NOT NULL,
                      uri_hash CHAR(64) NOT NULL UNIQUE,
                      name VARCHAR(512),
                      description TEXT,
                      mime_type VARCHAR(255),
                      content TEXT,
                      tags_json TEXT NOT NULL,
                      enabled BOOLEAN NOT NULL,
                      visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64),
                      owner_id VARCHAR(64),
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_local_prompt (
                      id VARCHAR(36) PRIMARY KEY,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      display_name VARCHAR(512),
                      description TEXT,
                      template TEXT NOT NULL,
                      arguments_json TEXT NOT NULL,
                      tags_json TEXT NOT NULL,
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

    private static void addRestPassthroughFields(Connection connection) throws java.sql.SQLException {
        addColumnIfMissing(connection, "clever_local_tool", "base_url", "VARCHAR(2048)");
        addColumnIfMissing(connection, "clever_local_tool", "path_template", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "query_mapping_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "header_mapping_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "expose_passthrough", "BOOLEAN NOT NULL DEFAULT TRUE");
        addColumnIfMissing(connection, "clever_local_tool", "allowlist_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "plugin_chain_pre_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "plugin_chain_post_json", "TEXT");
    }

    private static void addOpenApiRequestFields(Connection connection) throws java.sql.SQLException {
        addColumnIfMissing(connection, "clever_local_tool", "cookie_mapping_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "body_mode", "VARCHAR(32)");
        addColumnIfMissing(connection, "clever_local_tool", "body_argument", "VARCHAR(255)");
        addColumnIfMissing(connection, "clever_local_tool", "body_content_type", "VARCHAR(255)");
    }

    private static void addExtensionMetadataFields(Connection connection) throws java.sql.SQLException {
        addColumnIfMissing(connection, "clever_local_tool", "extension_metadata_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_resource", "extension_metadata_json", "TEXT");
    }

    private static void addColumnIfMissing(Connection connection, String table, String column, String ddl)
            throws java.sql.SQLException {
        if (columnExists(connection, table, column)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + ddl);
        } catch (java.sql.SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/LocalCatalogJdbcModule.java:141", e);
            // MySQL DDL auto-commits. If another replica won the migration race, re-check metadata before failing.
            if (!columnExists(connection, table, column)) throw e;
        }
    }

    private static boolean columnExists(Connection connection, String table, String column)
            throws java.sql.SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        for (String tableName : candidates(table)) {
            for (String columnName : candidates(column)) {
                try (ResultSet rs = metadata.getColumns(connection.getCatalog(), schema, tableName, columnName)) {
                    if (rs.next()) return true;
                }
            }
        }
        return false;
    }

    private static List<String> candidates(String identifier) {
        return List.of(identifier, identifier.toUpperCase(Locale.ROOT), identifier.toLowerCase(Locale.ROOT));
    }
}
