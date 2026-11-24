package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.DirectProxyMrtrBinding;
import icu.funkye.clever.persistence.jdbc.JdbcDirectProxyMrtrStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Native SQL acceptance for the encrypted, single-use MRTR store.
 *
 * <p>Each case removes all of its own rows. The same disposable acceptance DB
 * is shared with other tests, some of which assert exact encrypted-row counts.</p>
 */
class JdbcDirectMrtrCrossDatabaseTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String ARG_FINGERPRINT = "A:" + "a".repeat(64);

    @Test
    void postgresEncryptedContinuationIsSingleUse() throws Exception {
        testRealDatabase("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlEncryptedContinuationIsSingleUse() throws Exception {
        testRealDatabase("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    @Test
    @Timeout(40)
    void postgresTwoIndependentReplicasCannotBothClaimTheSameContinuation() throws Exception {
        raceRealDatabase("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    @Timeout(40)
    void mysqlTwoIndependentReplicasCannotBothClaimTheSameContinuation() throws Exception {
        raceRealDatabase("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    /**
     * The H2 concurrency test does not prove how a real engine locks the
     * consumed_at CAS UPDATE. Both independent connection pools must see one
     * successful claim, including after the loser reopens its JDBC store.
     */
    private static void raceRealDatabase(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        String user = env("CLEVER_TEST_" + engine + "_USER");
        String password = env("CLEVER_TEST_" + engine + "_PASSWORD");
        DataSource database = new JdbcTestDataSource(url, user, password);
        new JdbcSchemaMigrator(database, dialect).migrate();
        String id = UUID.randomUUID().toString();
        String subject = "mrtr-race-" + id;
        long now = System.currentTimeMillis();
        String encodedKey = Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        SecretCipher keyA = SecretCipher.fromBase64(Optional.of(encodedKey));
        SecretCipher keyB = SecretCipher.fromBase64(Optional.of(encodedKey));
        // These stores do not share connections, Java objects or cipher objects.
        JdbcDirectProxyMrtrStore replicaA =
                new JdbcDirectProxyMrtrStore(new JdbcTestDataSource(url, user, password), keyA);
        JdbcDirectProxyMrtrStore replicaB =
                new JdbcDirectProxyMrtrStore(new JdbcTestDataSource(url, user, password), keyB);
        Principal owner = new Principal(subject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
        ObjectNode requests = JSON.createObjectNode();
        requests.putObject("roots-1").put("method", "roots/list");
        try {
            replicaA.create(new DirectProxyMrtrBinding(
                    id,
                    "gateway-1",
                    7L,
                    "tool-alpha",
                    ARG_FINGERPRINT,
                    subject,
                    CredentialType.SESSION,
                    null,
                    "upstream-race-secret-" + id,
                    requests,
                    now,
                    now + 60_000L));

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch begin = new CountDownLatch(1);
            Callable<Boolean> claimA = () -> {
                ready.countDown();
                if (!begin.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Replica B never reached the claim barrier");
                }
                return replicaA.consumeOnce(id, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 1)
                        .isPresent();
            };
            Callable<Boolean> claimB = () -> {
                ready.countDown();
                if (!begin.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Replica A never reached the claim barrier");
                }
                return replicaB.consumeOnce(id, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 1)
                        .isPresent();
            };
            List<Boolean> outcomes;
            try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
                Future<Boolean> a = workers.submit(claimA);
                Future<Boolean> b = workers.submit(claimB);
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                begin.countDown();
                outcomes = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            }
            assertThat(outcomes).as("atomic SQL CAS on real " + engine).containsExactlyInAnyOrder(true, false);

            // Simulate replacement/restart of both JVMs after a claim.
            JdbcDirectProxyMrtrStore restarted = new JdbcDirectProxyMrtrStore(
                    new JdbcTestDataSource(url, user, password), SecretCipher.fromBase64(Optional.of(encodedKey)));
            assertThat(restarted.consumeOnce(id, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 2))
                    .isEmpty();
            try (Connection connection = database.getConnection();
                    PreparedStatement select = connection.prepareStatement(
                            "SELECT consumed_at FROM clever_direct_mrtr_binding WHERE id=?")) {
                select.setString(1, id);
                try (ResultSet rs = select.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(now + 1);
                    assertThat(rs.next()).isFalse();
                }
            }
        } finally {
            // Scope fixture cleanup to our own UUID; other matrix tests use
            // exact encrypted-value inventory counts on this shared database.
            try (Connection connection = database.getConnection();
                    PreparedStatement delete =
                            connection.prepareStatement("DELETE FROM clever_direct_mrtr_binding WHERE id=?")) {
                delete.setString(1, id);
                delete.executeUpdate();
            }
        }
    }

    @Test
    @Timeout(40)
    void postgresWrongKeyReplicaCannotConsumeBeforeValidReplica() throws Exception {
        wrongKeyReplicaCannotConsume("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    @Timeout(40)
    void mysqlWrongKeyReplicaCannotConsumeBeforeValidReplica() throws Exception {
        wrongKeyReplicaCannotConsume("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    /**
     * The SQL claim and envelope decryption must form one transaction. A
     * misconfigured replica that cannot decrypt must roll back its attempted
     * claim; a correctly keyed replacement still gets the one permitted use.
     */
    private static void wrongKeyReplicaCannotConsume(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        String user = env("CLEVER_TEST_" + engine + "_USER");
        String password = env("CLEVER_TEST_" + engine + "_PASSWORD");
        DataSource db = new JdbcTestDataSource(url, user, password);
        new JdbcSchemaMigrator(db, dialect).migrate();

        String id = UUID.randomUUID().toString();
        String ownerSubject = "mrtr-key-rollback-" + id;
        String privateUpstreamState = "unexposed-upstream-" + id;
        String writerKey = Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        String incompatibleKey = Base64.getEncoder()
                .encodeToString("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII));
        JdbcDirectProxyMrtrStore writer = new JdbcDirectProxyMrtrStore(
                new JdbcTestDataSource(url, user, password), SecretCipher.fromBase64(Optional.of(writerKey)));
        JdbcDirectProxyMrtrStore misconfiguredReplica = new JdbcDirectProxyMrtrStore(
                new JdbcTestDataSource(url, user, password), SecretCipher.fromBase64(Optional.of(incompatibleKey)));
        JdbcDirectProxyMrtrStore correctlyKeyedReplica = new JdbcDirectProxyMrtrStore(
                new JdbcTestDataSource(url, user, password), SecretCipher.fromBase64(Optional.of(writerKey)));
        Principal principal =
                new Principal(ownerSubject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
        ObjectNode requests = JSON.createObjectNode();
        requests.putObject("roots-1").put("method", "roots/list");
        long now = System.currentTimeMillis();
        try {
            writer.create(new DirectProxyMrtrBinding(
                    id,
                    "gateway-1",
                    7L,
                    "tool-alpha",
                    ARG_FINGERPRINT,
                    ownerSubject,
                    CredentialType.SESSION,
                    null,
                    privateUpstreamState,
                    requests,
                    now,
                    now + 60_000L));

            assertThatThrownBy(() -> misconfiguredReplica.consumeOnce(
                            id, principal, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 1))
                    .isInstanceOf(IllegalStateException.class);
            try (Connection connection = db.getConnection();
                    PreparedStatement query = connection.prepareStatement(
                            "SELECT consumed_at FROM clever_direct_mrtr_binding WHERE id=?")) {
                query.setString(1, id);
                try (ResultSet rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getObject(1))
                            .as("decrypt failure must roll back CAS")
                            .isNull();
                    assertThat(rows.next()).isFalse();
                }
            }

            DirectProxyMrtrBinding resumed = correctlyKeyedReplica
                    .consumeOnce(id, principal, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 2)
                    .orElseThrow();
            assertThat(resumed.upstreamRequestState()).isEqualTo(privateUpstreamState);
            assertThat(resumed.inputRequests()).isEqualTo(requests);
            assertThat(writer.consumeOnce(id, principal, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 3))
                    .isEmpty();
            try (Connection connection = db.getConnection();
                    PreparedStatement query = connection.prepareStatement(
                            "SELECT consumed_at FROM clever_direct_mrtr_binding WHERE id=?")) {
                query.setString(1, id);
                try (ResultSet rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(now + 2);
                    assertThat(rows.next()).isFalse();
                }
            }
        } finally {
            try (Connection connection = db.getConnection();
                    PreparedStatement delete =
                            connection.prepareStatement("DELETE FROM clever_direct_mrtr_binding WHERE id=?")) {
                delete.setString(1, id);
                delete.executeUpdate();
            }
        }
    }

    @Test
    @Timeout(40)
    void postgresTamperedCiphertextCannotBurnOneUseContinuation() throws Exception {
        tamperedCiphertextMustRollback("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    @Timeout(40)
    void mysqlTamperedCiphertextCannotBurnOneUseContinuation() throws Exception {
        tamperedCiphertextMustRollback("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    /**
     * Verify AEAD integrity failure rolls back the SQL claim, on real engines.
     * Both encrypted columns are independently corrupted, then restored to
     * their exact original bytes; only a valid read may consume the token.
     */
    private static void tamperedCiphertextMustRollback(String engine, StandardDatabaseDialect dialect)
            throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        String user = env("CLEVER_TEST_" + engine + "_USER");
        String password = env("CLEVER_TEST_" + engine + "_PASSWORD");
        DataSource ds = new JdbcTestDataSource(url, user, password);
        new JdbcSchemaMigrator(ds, dialect).migrate();
        String key = Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        JdbcDirectProxyMrtrStore writer = new JdbcDirectProxyMrtrStore(
                new JdbcTestDataSource(url, user, password), SecretCipher.fromBase64(Optional.of(key)));
        JdbcDirectProxyMrtrStore replica = new JdbcDirectProxyMrtrStore(
                new JdbcTestDataSource(url, user, password), SecretCipher.fromBase64(Optional.of(key)));
        String id = UUID.randomUUID().toString();
        String subject = "tamper-owner-" + id;
        long now = System.currentTimeMillis();
        ObjectNode requests = JSON.createObjectNode();
        requests.putObject("roots-1").put("method", "roots/list");
        Principal owner = new Principal(subject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
        try {
            writer.create(new DirectProxyMrtrBinding(
                    id,
                    "gateway-1",
                    7L,
                    "tool-alpha",
                    ARG_FINGERPRINT,
                    subject,
                    CredentialType.SESSION,
                    null,
                    "never-expose-upstream-" + id,
                    requests,
                    now,
                    now + 60_000L));
            String upstream, input;
            try (Connection connection = ds.getConnection();
                    PreparedStatement select =
                            connection.prepareStatement("SELECT upstream_state_enc,input_requests_enc "
                                    + "FROM clever_direct_mrtr_binding WHERE id=?")) {
                select.setString(1, id);
                try (ResultSet rs = select.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    upstream = rs.getString(1);
                    input = rs.getString(2);
                    assertThat(rs.next()).isFalse();
                }
            }

            for (String column : new String[] {"upstream_state_enc", "input_requests_enc"}) {
                String original = column.equals("upstream_state_enc") ? upstream : input;
                int marker = original.lastIndexOf(':');
                assertThat(marker).isGreaterThan(2);
                // Flip the first base64 character of the AES-GCM nonce while
                // keeping the envelope and key ID well formed.
                char previous = original.charAt(marker + 1);
                String corrupted = original.substring(0, marker + 1)
                        + (previous == 'A' ? 'B' : 'A')
                        + original.substring(marker + 2);
                try (Connection connection = ds.getConnection();
                        PreparedStatement update = connection.prepareStatement(
                                "UPDATE clever_direct_mrtr_binding SET " + column + "=? WHERE id=?")) {
                    update.setString(1, corrupted);
                    update.setString(2, id);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                assertThatThrownBy(() ->
                                replica.consumeOnce(id, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 1))
                        .isInstanceOf(IllegalStateException.class);
                try (Connection connection = ds.getConnection();
                        PreparedStatement check = connection.prepareStatement(
                                "SELECT consumed_at FROM clever_direct_mrtr_binding WHERE id=?")) {
                    check.setString(1, id);
                    try (ResultSet rs = check.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getObject(1))
                                .as("failed decryption must roll back CAS")
                                .isNull();
                    }
                }
                try (Connection connection = ds.getConnection();
                        PreparedStatement restore = connection.prepareStatement(
                                "UPDATE clever_direct_mrtr_binding SET " + column + "=? WHERE id=?")) {
                    restore.setString(1, original);
                    restore.setString(2, id);
                    assertThat(restore.executeUpdate()).isEqualTo(1);
                }
            }
            assertThat(replica.consumeOnce(id, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 2)
                            .orElseThrow()
                            .upstreamRequestState())
                    .isEqualTo("never-expose-upstream-" + id);
            assertThat(writer.consumeOnce(id, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 3))
                    .isEmpty();
        } finally {
            try (Connection connection = ds.getConnection();
                    PreparedStatement delete =
                            connection.prepareStatement("DELETE FROM clever_direct_mrtr_binding WHERE id=?")) {
                delete.setString(1, id);
                delete.executeUpdate();
            }
        }
    }

    private static void testRealDatabase(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        DataSource ds = new JdbcTestDataSource(
                url, env("CLEVER_TEST_" + engine + "_USER"), env("CLEVER_TEST_" + engine + "_PASSWORD"));
        new JdbcSchemaMigrator(ds, dialect).migrate();

        String id = UUID.randomUUID().toString();
        String subject = "mrtr-test-user-" + id;
        String secret = "unexposed-request-state-" + id;
        long now = System.currentTimeMillis();
        String encoded = Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        SecretCipher a = SecretCipher.fromBase64(Optional.of(encoded));
        SecretCipher b = SecretCipher.fromBase64(Optional.of(encoded));
        JdbcDirectProxyMrtrStore writer = new JdbcDirectProxyMrtrStore(ds, a);
        JdbcDirectProxyMrtrStore reader = new JdbcDirectProxyMrtrStore(ds, b);
        ObjectNode requests = JSON.createObjectNode();
        requests.putObject("roots-1").put("method", "roots/list");
        DirectProxyMrtrBinding original = new DirectProxyMrtrBinding(
                id,
                "gateway-1",
                7,
                "tool-alpha",
                ARG_FINGERPRINT,
                subject,
                CredentialType.SESSION,
                null,
                secret,
                requests,
                now,
                now + 60_000);
        Principal owner = new Principal(subject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
        try {
            writer.create(original);
            assertThat(reader.consumeOnce(id, owner, "gateway-1", 8, "tool-alpha", ARG_FINGERPRINT, now + 1))
                    .isEmpty();
            assertThat(reader.consumeOnce(id, owner, "gateway-1", 7, "tool-alpha", "A:" + "b".repeat(64), now + 1))
                    .isEmpty();
            assertThat(reader.consumeOnce(id, owner, "gateway-2", 7, "tool-alpha", ARG_FINGERPRINT, now + 1))
                    .isEmpty();
            assertThat(reader.consumeOnce(
                            id,
                            new Principal(subject, CredentialType.API_TOKEN, Set.of("tools.execute"), Set.of(), false),
                            "gateway-1",
                            7,
                            "tool-alpha",
                            ARG_FINGERPRINT,
                            now + 1))
                    .isEmpty();

            try (Connection c = ds.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement("SELECT upstream_state_enc,input_requests_enc,consumed_at "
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
                            id, owner, "gateway-1", 7, "tool-alpha", ARG_FINGERPRINT, now + 1)
                    .orElseThrow();
            assertThat(consumed.upstreamRequestState()).isEqualTo(secret);
            assertThat(consumed.inputRequests()).isEqualTo(requests);
            assertThat(consumed.argumentsFingerprint()).isEqualTo(ARG_FINGERPRINT);
            assertThat(writer.consumeOnce(id, owner, "gateway-1", 7, "tool-alpha", ARG_FINGERPRINT, now + 2))
                    .isEmpty();

            try (Connection c = ds.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement("SELECT consumed_at FROM clever_direct_mrtr_binding WHERE id=?")) {
                ps.setString(1, id);
                try (ResultSet rows = ps.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong("consumed_at")).isEqualTo(now + 1);
                }
            }
        } finally {
            try (Connection c = ds.getConnection();
                    PreparedStatement cleanup =
                            c.prepareStatement("DELETE FROM clever_direct_mrtr_binding WHERE id=?")) {
                cleanup.setString(1, id);
                cleanup.executeUpdate();
            }
        }
    }

    private static String env(String key) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? null : value;
    }

    private record JdbcTestDataSource(String url, String user, String password) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, password);
        }

        @Override
        public Connection getConnection(String username, String secret) throws SQLException {
            return DriverManager.getConnection(url, username, secret);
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
        public <T> T unwrap(Class<T> type) throws SQLException {
            throw new SQLException("Not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> type) {
            return false;
        }
    }
}
