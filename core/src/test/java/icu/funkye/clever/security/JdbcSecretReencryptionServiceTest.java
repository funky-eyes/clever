package icu.funkye.clever.security;

import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import org.junit.jupiter.api.Test;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class JdbcSecretReencryptionServiceTest {
    private static final String OLD = Base64.getEncoder().encodeToString(bytes(1));
    private static final String NEW = Base64.getEncoder().encodeToString(bytes(33));

    @Test
    void rotatesLegacyAndPreviousKeyEnvelopesAcrossCompositeKeysAndBecomesIdempotent() throws Exception {
        DataSource ds = dataSource("secret-rotation");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        insertGateway(ds, "gateway-1", oldCipher.encrypt("oauth-old"), legacyV1(OLD, "headers-old"));
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_oauth_token
                (gateway_id,user_id,issuer,access_token_enc,refresh_token_enc,token_type,expires_at,scopes_json,
                 refresh_lease_id,refresh_lease_until,created_at,updated_at)
                VALUES ('gateway-1','user-1',NULL,?,?, 'Bearer',10000,'[]',NULL,NULL,1,1)
                """)) {
            ps.setString(1, oldCipher.encrypt("access-old"));
            ps.setString(2, rotated.encrypt("refresh-current"));
            ps.executeUpdate();
        }

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);
        assertThat(service.staleSecretCount()).isEqualTo(3);
        assertThat(service.inspect())
                .filteredOn(value -> value.staleCount() > 0)
                .extracting(value -> value.table() + "." + value.column())
                .containsExactlyInAnyOrder(
                        "clever_gateway.oauth_config_enc",
                        "clever_gateway.add_headers_enc",
                        "clever_oauth_token.access_token_enc");

        JdbcSecretReencryptionService.RotationReport report = service.reencryptBatch(100);
        assertThat(report.staleBefore()).isEqualTo(3);
        assertThat(report.scanned()).isEqualTo(3);
        assertThat(report.reencrypted()).isEqualTo(3);
        assertThat(report.conflicts()).isZero();
        assertThat(report.staleAfter()).isZero();
        assertThat(report.complete()).isTrue();
        assertThat(service.migrationComplete()).isTrue();
        assertThat(service.verifyDecryptable().encryptedValuesChecked()).isEqualTo(4);

        assertEncryptedValue(
                ds, rotated, "SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-1'", "oauth-old");
        assertEncryptedValue(
                ds, rotated, "SELECT add_headers_enc FROM clever_gateway WHERE id='gateway-1'", "headers-old");
        assertEncryptedValue(
                ds,
                rotated,
                "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id='gateway-1' AND user_id='user-1'",
                "access-old");
        assertEncryptedValue(
                ds,
                rotated,
                "SELECT refresh_token_enc FROM clever_oauth_token WHERE gateway_id='gateway-1' AND user_id='user-1'",
                "refresh-current");

        JdbcSecretReencryptionService.RotationReport second = service.reencryptBatch(100);
        assertThat(second.staleBefore()).isZero();
        assertThat(second.scanned()).isZero();
        assertThat(second.reencrypted()).isZero();
        assertThat(second.conflicts()).isZero();
        assertThat(second.staleAfter()).isZero();
    }

    @Test
    void encryptedInteractiveContinuationStateParticipatesInKeyRetirement() throws Exception {
        DataSource ds = dataSource("mrtr-secret-rotation");
        SecretCipher historical = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);

        String pending = "{\"roots-1\":{\"method\":\"roots/list\"}}";
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_direct_mrtr_binding
                (id,gateway_id,gateway_version,tool_name,arguments_fingerprint,
                 creator_subject,credential_type,upstream_state_enc,input_requests_enc,created_at,expires_at)
                VALUES ('mrtr-rotate','gateway-1',5,'tool',?, 'user-1','SESSION',?,?,1,10000)
                """)) {
            ps.setString(1, "A:" + "a".repeat(64));
            ps.setString(2, historical.encrypt("opaque-old-upstream-state"));
            ps.setString(3, historical.encrypt(pending));
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);
        assertThat(service.inspect())
                .filteredOn(value -> value.staleCount() > 0)
                .extracting(value -> value.table() + "." + value.column())
                .containsExactlyInAnyOrder(
                        "clever_direct_mrtr_binding.upstream_state_enc",
                        "clever_direct_mrtr_binding.input_requests_enc");
        assertThat(service.reencryptBatch(100).staleAfter()).isZero();

        assertEncryptedValue(
                ds,
                rotated,
                "SELECT upstream_state_enc FROM clever_direct_mrtr_binding WHERE id='mrtr-rotate'",
                "opaque-old-upstream-state");
        assertEncryptedValue(
                ds,
                rotated,
                "SELECT input_requests_enc FROM clever_direct_mrtr_binding WHERE id='mrtr-rotate'",
                pending);
        assertThat(service.verifyDecryptable().encryptedValuesChecked()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void rotatesPendingNotificationOutboxBeforeHistoricalKeyRetirement() throws Exception {
        DataSource ds = dataSource("secret-outbox-rotation");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);

        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,entity_id,entity_key_enc,server_ids_json,payload_enc,
                 created_at,dispatch_attempts,next_attempt_at,last_error)
                VALUES ('TOOLS_LIST_CHANGED','tools.read','private','tool-1',?,'[]',?,1,5,999999999999,'old-key')
                """)) {
            ps.setString(1, oldCipher.encrypt("tool-name"));
            ps.setString(2, oldCipher.encrypt("{\"changed\":true}"));
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);
        assertThat(service.inspect())
                .filteredOn(value -> value.staleCount() > 0)
                .extracting(value -> value.table() + "." + value.column())
                .containsExactlyInAnyOrder(
                        "clever_notification_outbox.entity_key_enc", "clever_notification_outbox.payload_enc");
        assertThat(service.staleSecretCount()).isEqualTo(2);

        JdbcSecretReencryptionService.RotationReport report = service.reencryptBatch(100);
        assertThat(report.staleBefore()).isEqualTo(2);
        assertThat(report.reencrypted()).isEqualTo(2);
        assertThat(report.staleAfter()).isZero();
        assertThat(service.migrationComplete()).isTrue();

        assertEncryptedValue(
                ds,
                rotated,
                "SELECT entity_key_enc FROM clever_notification_outbox WHERE entity_id='tool-1'",
                "tool-name");
        assertEncryptedValue(
                ds,
                rotated,
                "SELECT payload_enc FROM clever_notification_outbox WHERE entity_id='tool-1'",
                "{\"changed\":true}");
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT dispatch_attempts,next_attempt_at,last_error "
                        + "FROM clever_notification_outbox WHERE entity_id='tool-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("dispatch_attempts")).isEqualTo(5);
            assertThat(rs.getLong("next_attempt_at")).isZero();
            assertThat(rs.getString("last_error")).isNull();
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void undecryptableCiphertextRollsBackTheCurrentColumnBatch() throws Exception {
        DataSource ds = dataSource("secret-rollback");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        String first = oldCipher.encrypt("first-secret");
        insertGateway(ds, "gateway-a", first, null);
        insertGateway(ds, "gateway-b", "v2:ffffffffffff:not-a-valid-envelope", null);

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);
        assertThatThrownBy(() -> service.reencryptBatch(100))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No configured key can decrypt secret envelope key-id");

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-a'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(first);
            assertThat(rotated.needsReencrypt(rs.getString(1))).isTrue();
        }
    }

    @Test
    void migrationCompletionDoesNotHideCorruptCurrentKeyEnvelopeFromIntegrityAudit() throws Exception {
        DataSource ds = dataSource("secret-integrity");
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        insertGateway(ds, "gateway-1", rotated.currentEnvelopePrefix() + "!", null);

        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);
        assertThat(service.staleSecretCount()).isZero();
        assertThat(service.migrationComplete()).isTrue();
        assertThatThrownBy(service::verifyDecryptable)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to decrypt secret");
    }

    @Test
    void databaseWriteFenceSupportsRollingKeyringThenFencesLegacyWritersForRetirement() throws Exception {
        DataSource ds = dataSource("secret-write-fence");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        insertGateway(ds, "gateway-1", rotated.encrypt("current-secret"), null);
        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);

        var team = new icu.funkye.clever.persistence.jdbc.JdbcIdentityStore(ds)
                .createTeam("llm-rotation", null, null, List.of());
        var registry = new icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry(ds, oldCipher);
        registry.createProvider(
                new icu.funkye.clever.llm.LlmRegistry.Provider(
                        "provider", team.id(), "shared", "https://example.org", "openai", true, true, 0),
                "provider-key");
        registry.createProvider(
                new icu.funkye.clever.llm.LlmRegistry.Provider(
                        "provider-pool",
                        icu.funkye.clever.llm.LlmRegistry.PLATFORM,
                        "pool",
                        "https://example.org",
                        "openai",
                        true,
                        true,
                        0),
                "primary-pool-key");
        var accounts = new icu.funkye.clever.persistence.jdbc.JdbcLlmProviderAccountStore(ds, oldCipher);
        accounts.replaceSecondary("provider-pool", 0, 0, true, true, "secondary-pool-key");

        SecretMaintenance.WriteFenceResult wide = service.widenWriteFenceToConfiguredKeyring();
        assertThat(wide.mode()).isEqualTo("keyring");
        assertThat(wide.legacyV1Allowed()).isTrue();
        assertThat(wide.protectedColumns()).isEqualTo(23);
        assertThat(wide.retirementReady()).isFalse();
        setGatewaySecret(ds, "gateway-1", oldCipher.encrypt("historical-v2"));
        setGatewaySecret(ds, "gateway-1", legacyV1(OLD, "historical-v1"));

        assertThat(service.reencryptBatch(100).staleAfter()).isZero();
        SecretMaintenance.WriteFenceResult narrow = service.narrowWriteFenceToCurrent();
        assertThat(narrow.mode()).isEqualTo("current");
        assertThat(narrow.allowedKeyIds()).containsExactly(rotated.currentKeyId());
        assertThat(narrow.legacyV1Allowed()).isFalse();
        assertThat(narrow.protectedColumns()).isEqualTo(23);
        assertEncryptedValue(
                ds, rotated, "SELECT secret_enc FROM clever_llm_provider WHERE id='provider'", "provider-key");
        assertEncryptedValue(
                ds,
                rotated,
                "SELECT secret_enc FROM clever_llm_provider_account WHERE provider_id='provider-pool'",
                "secondary-pool-key");
        assertThat(narrow.retirementReady()).isTrue();

        assertThatThrownBy(() -> setGatewaySecret(ds, "gateway-1", oldCipher.encrypt("blocked-old-v2")))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> setGatewaySecret(ds, "gateway-1", legacyV1(OLD, "blocked-v1")))
                .isInstanceOf(SQLException.class);
        setGatewaySecret(ds, "gateway-1", rotated.encrypt("allowed-current"));
        assertEncryptedValue(
                ds, rotated, "SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-1'", "allowed-current");

        // Reapplying current-only is idempotent and never creates a DROP/ADD gap.
        assertThat(service.narrowWriteFenceToCurrent().retirementReady()).isTrue();
    }

    @Test
    void compareAndSwapDoesNotClobberAConcurrentCredentialWrite() throws Exception {
        DataSource ds = dataSource("secret-cas");
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        migrateAndInsertPrincipal(ds);
        insertGateway(ds, "gateway-1", oldCipher.encrypt("stale-plaintext"), null);
        AtomicBoolean injected = new AtomicBoolean();

        JdbcSecretReencryptionService service =
                new JdbcSecretReencryptionService(ds, rotated, (table, column, keys) -> {
                    if (!"clever_gateway".equals(table)
                            || !"oauth_config_enc".equals(column)
                            || !List.of("gateway-1").equals(keys)
                            || !injected.compareAndSet(false, true)) return;
                    try (Connection c = ds.getConnection();
                            PreparedStatement ps = c.prepareStatement(
                                    "UPDATE clever_gateway SET oauth_config_enc=? WHERE id='gateway-1'")) {
                        ps.setString(1, rotated.encrypt("concurrent-plaintext"));
                        assertThat(ps.executeUpdate()).isEqualTo(1);
                    }
                });

        JdbcSecretReencryptionService.RotationReport report = service.reencryptBatch(100);
        assertThat(injected).isTrue();
        assertThat(report.scanned()).isEqualTo(1);
        assertThat(report.reencrypted()).isZero();
        assertThat(report.conflicts()).isEqualTo(1);
        assertThat(report.staleAfter()).isZero();
        assertEncryptedValue(
                ds,
                rotated,
                "SELECT oauth_config_enc FROM clever_gateway WHERE id='gateway-1'",
                "concurrent-plaintext");
    }

    private static void migrateAndInsertPrincipal(DataSource ds) throws Exception {
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('user-1','user-1',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
    }

    private static void insertGateway(DataSource ds, String id, String oauth, String headers) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_gateway
                (id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,add_headers_enc,
                 remove_headers_json,created_at,updated_at,version)
                VALUES (?,?,?,'STREAMABLEHTTP','open',?,TRUE,'private',NULL,'user-1',?,'[]',1,1,0)
                """)) {
            ps.setString(1, id);
            ps.setString(2, id);
            ps.setString(3, "https://" + id + ".example/mcp");
            ps.setString(4, oauth);
            ps.setString(5, headers);
            ps.executeUpdate();
        }
    }

    private static void setGatewaySecret(DataSource ds, String id, String encoded) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE clever_gateway SET oauth_config_enc=? WHERE id=?")) {
            ps.setString(1, encoded);
            ps.setString(2, id);
            if (ps.executeUpdate() != 1) throw new SQLException("gateway secret update affected unexpected row count");
        }
    }

    private static void assertEncryptedValue(DataSource ds, SecretCipher cipher, String sql, String plaintext)
            throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            String encoded = rs.getString(1);
            assertThat(encoded).startsWith(cipher.currentEnvelopePrefix()).doesNotContain(plaintext);
            assertThat(cipher.decrypt(encoded)).isEqualTo(plaintext);
        }
    }

    private static DataSource dataSource(String name) {
        return new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    private static String legacyV1(String base64Key, String plaintext) throws Exception {
        byte[] key = Base64.getDecoder().decode(base64Key);
        byte[] nonce = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] envelope = new byte[nonce.length + encrypted.length];
        System.arraycopy(nonce, 0, envelope, 0, nonce.length);
        System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
    }

    private static byte[] bytes(int start) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) out[i] = (byte) (start + i);
        return out;
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return Logger.getGlobal();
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
