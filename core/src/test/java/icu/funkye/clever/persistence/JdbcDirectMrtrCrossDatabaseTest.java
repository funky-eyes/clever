package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.DirectProxyMrtrBinding;
import icu.funkye.clever.persistence.jdbc.JdbcDirectProxyMrtrStore;
import icu.funkye.clever.security.SecretCipher;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Native SQL acceptance for the encrypted, single-use MRTR store.
 *
 * <p>Each case removes all of its own rows. The same disposable acceptance DB
 * is shared with other tests, some of which assert exact encrypted-row counts.</p>
 */
class JdbcDirectMrtrCrossDatabaseTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ARG_FINGERPRINT = "A:" + "a".repeat(64);

    @Test
    void postgresEncryptedContinuationIsSingleUse() throws Exception {
        testRealDatabase("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlEncryptedContinuationIsSingleUse() throws Exception {
        testRealDatabase("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void testRealDatabase(String engine, StandardDatabaseDialect dialect)
            throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        DataSource ds = new JdbcTestDataSource(url, env("CLEVER_TEST_" + engine + "_USER"),
                env("CLEVER_TEST_" + engine + "_PASSWORD"));
        new JdbcSchemaMigrator(ds, dialect).migrate();

        String id = UUID.randomUUID().toString();
        String subject = "mrtr-test-user-" + id;
        String secret = "unexposed-request-state-" + id;
        long now = System.currentTimeMillis();
        String encoded = Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        SecretCipher a = SecretCipher.fromBase64(Optional.of(encoded));
        SecretCipher b = SecretCipher.fromBase64(Optional.of(encoded));
        JdbcDirectProxyMrtrStore writer = new JdbcDirectProxyMrtrStore(ds, a);
        JdbcDirectProxyMrtrStore reader = new JdbcDirectProxyMrtrStore(ds, b);
        ObjectNode requests = JSON.createObjectNode();
        requests.putObject("roots-1").put("method", "roots/list");
        DirectProxyMrtrBinding original = new DirectProxyMrtrBinding(
                id, "gateway-1", 7, "tool-alpha", ARG_FINGERPRINT, subject,
                CredentialType.SESSION, null, secret, requests, now, now + 60_000);
        Principal owner = new Principal(subject, CredentialType.SESSION,
                Set.of("tools.execute"), Set.of(), false);
        try {
            writer.create(original);
            assertThat(reader.consumeOnce(
                    id, owner, "gateway-1", 8, "tool-alpha", ARG_FINGERPRINT, now + 1)).isEmpty();
            assertThat(reader.consumeOnce(
                    id, owner, "gateway-1", 7, "tool-alpha",
                    "A:" + "b".repeat(64), now + 1)).isEmpty();
            assertThat(reader.consumeOnce(
                    id, owner, "gateway-2", 7, "tool-alpha", ARG_FINGERPRINT, now + 1)).isEmpty();
            assertThat(reader.consumeOnce(id,
                    new Principal(subject, CredentialType.API_TOKEN,
                            Set.of("tools.execute"), Set.of(), false),
                    "gateway-1", 7, "tool-alpha", ARG_FINGERPRINT, now + 1)).isEmpty();

            try (Connection c = ds.getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT upstream_state_enc,input_requests_enc,consumed_at "
                                 + "FROM clever_direct_mrtr_binding WHERE id=?")) {
                ps.setString(1, id);
                try (ResultSet rows = ps.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("upstream_state_enc"))
                            .startsWith(a.currentEnvelopePrefix())
                            .doesNotContain(secret, id);
                    assertThat(rows.getString("input_requests_enc"))
                            .startsWith(a.currentEnvelopePrefix())
                            .doesNotContain("roots-1", "roots/list");
                    assertThat(rows.getObject("consumed_at")).isNull();
                }
            }

            DirectProxyMrtrBinding consumed = reader.consumeOnce(
                    id, owner, "gateway-1", 7, "tool-alpha", ARG_FINGERPRINT, now + 1).orElseThrow();
            assertThat(consumed.upstreamRequestState()).isEqualTo(secret);
            assertThat(consumed.inputRequests()).isEqualTo(requests);
            assertThat(consumed.argumentsFingerprint()).isEqualTo(ARG_FINGERPRINT);
            assertThat(writer.consumeOnce(
                    id, owner, "gateway-1", 7, "tool-alpha", ARG_FINGERPRINT, now + 2)).isEmpty();

            try (Connection c = ds.getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT consumed_at FROM clever_direct_mrtr_binding WHERE id=?")) {
                ps.setString(1, id);
                try (ResultSet rows = ps.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong("consumed_at")).isEqualTo(now + 1);
                }
            }
        } finally {
            try (Connection c = ds.getConnection();
                 PreparedStatement cleanup = c.prepareStatement(
                         "DELETE FROM clever_direct_mrtr_binding WHERE id=?")) {
                cleanup.setString(1, id);
                cleanup.executeUpdate();
            }
        }
    }

    private static String env(String key) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? null : value;
    }

    private record JdbcTestDataSource(String url, String user, String password)
            implements DataSource {
        @Override public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, password);
        }
        @Override public Connection getConnection(String username, String secret) throws SQLException {
            return DriverManager.getConnection(url, username, secret);
        }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) {}
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
        @Override public <T> T unwrap(Class<T> type) throws SQLException {
            throw new SQLException("Not a wrapper");
        }
        @Override public boolean isWrapperFor(Class<?> type) { return false; }
    }
}
