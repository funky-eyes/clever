package icu.funkye.clever.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class McpAppsJdbcRegistryLookupTest {
    private static final String URI = "ui://weather/dashboard";

    @Test
    void inactiveAwareUriLookupUsesHashButPreservesExactUriAndGatewayStateSemantics() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:mcp-app-registry-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        config.setUsername("sa");
        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            createSchema(dataSource);
            String hash = StableKeyHash.sha256(URI);
            insertGateway(dataSource, "gateway-active", true);
            insertGateway(dataSource, "gateway-disabled", false);
            insertResource(dataSource, "resource-inactive", "gateway-active", URI, hash, false);
            insertResource(dataSource, "resource-disabled-gateway", "gateway-disabled", URI, hash, true);
            // Defense in depth for a future hash-function/schema regression: indexed lookup must still compare the
            // original URI before returning a row.
            insertResource(dataSource, "resource-hash-collision", "gateway-active", "ui://other/widget", hash, true);

            JdbcRegistryStore store = new JdbcRegistryStore(dataSource, secretCipher());

            assertThat(store.findResourcesByUri(URI)).isEmpty();
            List<ResourceRecord> includingInactive = store.findResourcesByUri(URI, true);
            assertThat(includingInactive)
                    .extracting(ResourceRecord::id)
                    .containsExactly("resource-disabled-gateway", "resource-inactive");
            assertThat(includingInactive).allMatch(resource -> resource.uri().equals(URI));
        }
    }

    private static void createSchema(HikariDataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE clever_gateway (
                      id VARCHAR(64) PRIMARY KEY,
                      enabled BOOLEAN NOT NULL
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE clever_resource (
                      id VARCHAR(64) PRIMARY KEY,
                      gateway_id VARCHAR(64) NOT NULL,
                      uri VARCHAR(2048) NOT NULL,
                      uri_hash VARCHAR(64) NOT NULL,
                      name VARCHAR(255) NULL,
                      description CLOB NULL,
                      mime_type VARCHAR(255) NULL,
                      meta CLOB NULL,
                      descriptor_json CLOB NULL,
                      enabled BOOLEAN NOT NULL,
                      visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64) NULL,
                      owner_id VARCHAR(255) NULL,
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
            statement.execute("CREATE INDEX idx_resource_uri_hash ON clever_resource(uri_hash)");
        }
    }

    private static void insertGateway(HikariDataSource dataSource, String id, boolean enabled) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement("INSERT INTO clever_gateway(id,enabled) VALUES (?,?)")) {
            statement.setString(1, id);
            statement.setBoolean(2, enabled);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static void insertResource(
            HikariDataSource dataSource, String id, String gatewayId, String uri, String uriHash, boolean enabled)
            throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                     INSERT INTO clever_resource
                     (id,gateway_id,uri,uri_hash,name,description,mime_type,meta,enabled,visibility,
                      team_id,owner_id,created_at,updated_at,version)
                     VALUES (?,?,?,?,NULL,NULL,NULL,NULL,?,'public',NULL,'bootstrap',1,1,0)
                     """)) {
            statement.setString(1, id);
            statement.setString(2, gatewayId);
            statement.setString(3, uri);
            statement.setString(4, uriHash);
            statement.setBoolean(5, enabled);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static SecretCipher secretCipher() {
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
    }
}
