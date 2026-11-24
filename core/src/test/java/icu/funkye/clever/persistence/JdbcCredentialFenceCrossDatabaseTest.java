package icu.funkye.clever.persistence;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcCredentialFenceCrossDatabaseTest {
    @Test
    void mysql() throws Exception {
        String url = env("CLEVER_TEST_MYSQL_URL");
        assumeTrue(url != null, "real MySQL not configured");
        exercise(
                new DriverManagerDataSource(url, env("CLEVER_TEST_MYSQL_USER"), env("CLEVER_TEST_MYSQL_PASSWORD")),
                StandardDatabaseDialect.MYSQL);
    }

    @Test
    void postgres() throws Exception {
        String url = env("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(url != null, "real PostgreSQL not configured");
        exercise(
                new DriverManagerDataSource(
                        url, env("CLEVER_TEST_POSTGRES_USER"), env("CLEVER_TEST_POSTGRES_PASSWORD")),
                StandardDatabaseDialect.POSTGRESQL);
    }

    private static void exercise(DataSource ds, DatabaseDialect dialect) throws Exception {
        // The disposable acceptance database is shared: migrate with the complete
        // production module registry so an unrelated existing module is not mistaken as missing.
        new JdbcSchemaMigrator(ds, dialect).migrate();
        String userId = UUID.randomUUID().toString();
        String oldHash = hash("correct-password-123");
        String nextHash = hash("replacement-password-456");
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('" + userId + "','fence-" + userId.substring(0, 8) + "',NULL,NULL,'" + oldHash
                            + "',TRUE,FALSE,1,1,0)");
        }
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(ds);
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(ds);

        // Publication wins the user-row lock first: a following credential rotation must revoke that session.
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("before-" + userId, userId, 10, 5000, 0), 0))
                .isTrue();
        assertThat(credentials.changePasswordAndRevokeSessions(userId, 0, oldHash, nextHash, 2_000, 2))
                .isTrue();
        assertThat(sessions.find("before-" + userId))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(2L);

        // Password verification observed version 1, but rotation to version 2 commits before JTI publication:
        // the stale login must be fenced and cannot create a surviving post-reset session.
        String thirdHash = hash("third-password-789");
        assertThat(credentials.changePasswordAndRevokeSessions(userId, 1, nextHash, thirdHash, 3_000, 3))
                .isTrue();
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("stale-" + userId, userId, 20, 5000, 0), 1))
                .isFalse();
        assertThat(sessions.find("stale-" + userId)).isEmpty();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='" + userId + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(thirdHash);
            assertThat(rs.getLong(2)).isEqualTo(2L);
        }
        verifyA2ACredentialLifecycle(ds);
    }

    /**
     * Runs in the existing real PostgreSQL/MySQL credential-fence matrix.
     * The candidate lifecycle is guarded at HTTP management boundaries; here
     * we prove encrypted SQL writes and row-version CAS cannot resurrect secrets.
     */
    private static void verifyA2ACredentialLifecycle(DataSource ds) throws Exception {
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcA2AAgentStore agents = new JdbcA2AAgentStore(ds, cipher);
        ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
        String id = UUID.randomUUID().toString();
        String initialSecret = "bearer-" + id;
        JsonNode initialConfig = json.createObjectNode().put("token", initialSecret);
        A2AAgentRecord seed = new A2AAgentRecord(
                id,
                "a2a-auth-" + id,
                "https://example.test/a2a/" + id,
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "bearer",
                initialConfig,
                List.of(),
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        A2AAgentRecord created = agents.createAndEnqueueNotification(seed);
        String originalCiphertext = encryptedA2AConfig(ds, id);
        assertThat(originalCiphertext)
                .startsWith(cipher.currentEnvelopePrefix())
                .doesNotContain(initialSecret);
        assertThat(created.authConfig().path("token").asText()).isEqualTo(initialSecret);
        assertThat(outboxEventsForAgent(ds, id)).isEqualTo(1L);

        // A description-only mutation retains the credential and increments the row version.
        A2AAgentRecord retained = agents.updateAndEnqueueNotification(
                copyAuth(created, "bearer", created.authConfig(), "metadata-only"), created.version());
        assertThat(retained.authConfig().path("token").asText()).isEqualTo(initialSecret);
        assertThat(retained.version()).isEqualTo(created.version() + 1);
        assertThat(encryptedA2AConfig(ds, id)).startsWith(cipher.currentEnvelopePrefix());
        assertThat(outboxEventsForAgent(ds, id)).isEqualTo(2L);

        String replacementSecret = "api-key-" + id;
        JsonNode keyConfig = json.createObjectNode().put("header", "X-API-Key").put("value", replacementSecret);
        A2AAgentRecord rotated = agents.updateAndEnqueueNotification(
                copyAuth(retained, "api_key", keyConfig, "rotated"), retained.version());
        String rotatedCiphertext = encryptedA2AConfig(ds, id);
        assertThat(rotatedCiphertext)
                .startsWith(cipher.currentEnvelopePrefix())
                .isNotEqualTo(originalCiphertext)
                .doesNotContain(initialSecret)
                .doesNotContain(replacementSecret);
        assertThat(cipher.decrypt(rotatedCiphertext))
                .contains(replacementSecret)
                .doesNotContain(initialSecret);
        assertThat(rotated.authConfig()).isEqualTo(keyConfig);
        assertThat(outboxEventsForAgent(ds, id)).isEqualTo(3L);

        // A competing writer with the old version must not restore old credentials.
        assertThatThrownBy(() -> agents.updateAndEnqueueNotification(
                        copyAuth(retained, "bearer", initialConfig, "stale"), retained.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");
        assertThat(encryptedA2AConfig(ds, id)).isEqualTo(rotatedCiphertext);
        assertThat(outboxEventsForAgent(ds, id)).isEqualTo(3L);

        A2AAgentRecord cleared =
                agents.updateAndEnqueueNotification(copyAuth(rotated, "none", null, "cleared"), rotated.version());
        assertThat(cleared.authConfig()).isNull();
        assertThat(encryptedA2AConfig(ds, id)).isNull();
        assertThat(outboxEventsForAgent(ds, id)).isEqualTo(4L);
        assertThatThrownBy(() -> agents.updateAndEnqueueNotification(
                        copyAuth(rotated, "api_key", keyConfig, "stale-after-clear"), rotated.version()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");
        assertThat(encryptedA2AConfig(ds, id)).isNull();
        assertThat(outboxEventsForAgent(ds, id)).isEqualTo(4L);

        // A legacy no-auth row with an ignored encrypted payload remains readable
        // and can be sanitized on its next update without a schema migration.
        String legacyId = UUID.randomUUID().toString();
        A2AAgentRecord legacy = agents.create(new A2AAgentRecord(
                legacyId,
                "legacy-a2a-" + legacyId,
                "https://example.test/a2a/legacy",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "none",
                json.createObjectNode().put("value", "legacy-secret-" + legacyId),
                List.of(),
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L));
        assertThat(legacy.authConfig()).isNotNull();
        assertThat(encryptedA2AConfig(ds, legacyId)).isNotNull();
        A2AAgentRecord sanitized =
                agents.updateAndEnqueueNotification(copyAuth(legacy, "none", null, "sanitized"), legacy.version());
        assertThat(sanitized.authConfig()).isNull();
        assertThat(encryptedA2AConfig(ds, legacyId)).isNull();
    }

    private static A2AAgentRecord copyAuth(
            A2AAgentRecord previous, String authType, JsonNode config, String description) {
        return new A2AAgentRecord(
                previous.id(),
                previous.name(),
                previous.endpointUrl(),
                previous.agentType(),
                previous.protocolVersion(),
                description,
                previous.passthroughHeaders(),
                authType,
                config,
                previous.tags(),
                previous.timeoutMs(),
                previous.enabled(),
                previous.visibility(),
                previous.teamId(),
                previous.ownerId(),
                previous.createdAt(),
                previous.updatedAt() + 1,
                previous.version());
    }

    private static String encryptedA2AConfig(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT auth_config_enc FROM clever_a2a_agent WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static long outboxEventsForAgent(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT COUNT(*) FROM clever_notification_outbox WHERE entity_id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try {
            return PasswordHasher.hash(chars);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
    }

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String user, String pass) throws SQLException {
            return DriverManager.getConnection(url, user, pass);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
