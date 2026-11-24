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
import java.sql.Statement;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real PostgreSQL 16 and MySQL 8.4 upgrade-shape acceptance for the v23 MRTR
 * migration, preserving an existing v22 Direct Proxy Gateway and validating
 * encrypted, one-time resume from a separate connection after re-migration.
 *
 * <p>This creates a unique disposable schema/database per test. It does NOT
 * execute an archived v22 Clever binary or establish release rollback safety.</p>
 */
class JdbcDirectMrtrRealUpgradeCrossDatabaseTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String ARG_FINGERPRINT = "A:" + "a".repeat(64);

    @Test
    @Timeout(120)
    void postgresV22ToV23PreservesGatewayAndCrossInstanceOneUse() throws Exception {
        runUpgradeShape("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    @Timeout(120)
    void mysqlV22ToV23PreservesGatewayAndCrossInstanceOneUse() throws Exception {
        runUpgradeShape("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void runUpgradeShape(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        String user = env("CLEVER_TEST_" + engine + "_USER");
        String password = env("CLEVER_TEST_" + engine + "_PASSWORD");

        // The rollback of v23's table/history below MUST NOT touch the shared
        // Storage Matrix database or any other independent acceptance case.
        try (IsolatedSqlNamespace isolated = new IsolatedSqlNamespace(url, user, password, dialect)) {
            DataSource ds = isolated.dataSource();
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, dialect);
            migrator.migrate();

            String gatewayId = UUID.randomUUID().toString();
            try (Connection c = ds.getConnection();
                    PreparedStatement gateway = c.prepareStatement(
                            """
                         INSERT INTO clever_gateway
                         (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,
                          created_at,updated_at,version,gateway_mode)
                         VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                         """)) {
                gateway.setString(1, gatewayId);
                gateway.setString(2, "existing-registered-direct-proxy");
                gateway.setString(3, "https://upstream.example/mcp");
                gateway.setString(4, "streamable_http");
                gateway.setString(5, "open");
                gateway.setBoolean(6, true);
                gateway.setString(7, "private");
                gateway.setString(8, "[]");
                gateway.setLong(9, 1);
                gateway.setLong(10, 1);
                gateway.setLong(11, 17);
                gateway.setString(12, "direct_proxy");
                assertThat(gateway.executeUpdate()).isEqualTo(1);
            }

            // Mimic the absence of v23 on a stopped v22 installation. This
            // starts from an isolated current real-engine schema then undoes only
            // the additive v23 table and its two matching core history entries.
            // It intentionally does NOT claim a previous-binary upgrade run.
            try (Connection c = ds.getConnection();
                    Statement ddl = c.createStatement()) {
                ddl.executeUpdate("DROP TABLE clever_direct_mrtr_binding");
                assertThat(ddl.executeUpdate(
                                "DELETE FROM clever_schema_migration WHERE module_id='core' AND version=23"))
                        .isEqualTo(1);
                assertThat(ddl.executeUpdate("DELETE FROM clever_schema_version WHERE version=23"))
                        .isEqualTo(1);
            }
            migrator.migrate();
            // A restarted second node must see the same version and not run DDL twice.
            new JdbcSchemaMigrator(ds, dialect).migrate();

            try (Connection c = ds.getConnection();
                    PreparedStatement gateway = c.prepareStatement(
                            """
                         SELECT gateway_mode,version FROM clever_gateway WHERE id=?
                         """);
                    Statement history = c.createStatement()) {
                gateway.setString(1, gatewayId);
                try (ResultSet rs = gateway.executeQuery()) {
                    assertThat(rs.next())
                            .as("preserve Gateway after v23 on %s", dialect)
                            .isTrue();
                    assertThat(rs.getString(1)).isEqualTo("direct_proxy");
                    assertThat(rs.getLong(2)).isEqualTo(17);
                    assertThat(rs.next()).isFalse();
                }
                try (ResultSet rs = history.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration " + "WHERE module_id='core' AND version=23")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(1);
                }
                try (ResultSet rs =
                        history.executeQuery("SELECT COUNT(*) FROM clever_schema_version WHERE version=23")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(1);
                }
            }

            String localId = UUID.randomUUID().toString();
            String subject = "owner-" + UUID.randomUUID();
            long now = System.currentTimeMillis();
            String upstreamState = "private-upstream-resume-" + UUID.randomUUID();
            String key = Base64.getEncoder()
                    .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            JdbcDirectProxyMrtrStore beforeRestart =
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key)));
            ObjectNode pending = JSON.createObjectNode();
            pending.putObject("roots-1").put("method", "roots/list");
            beforeRestart.create(new DirectProxyMrtrBinding(
                    localId,
                    gatewayId,
                    17L,
                    "tool-alpha",
                    ARG_FINGERPRINT,
                    subject,
                    CredentialType.SESSION,
                    null,
                    upstreamState,
                    pending,
                    now,
                    now + 60_000L));

            // A different store/cipher reconstructs the encrypted state after
            // the schema upgrade and initial node restart; no in-memory cache.
            JdbcDirectProxyMrtrStore afterRestart =
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key)));
            Principal owner = new Principal(subject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
            DirectProxyMrtrBinding restored = afterRestart
                    .consumeOnce(localId, owner, gatewayId, 17L, "tool-alpha", ARG_FINGERPRINT, now + 1)
                    .orElseThrow();
            assertThat(restored.upstreamRequestState()).isEqualTo(upstreamState);
            assertThat(restored.inputRequests()).isEqualTo(pending);
            assertThat(restored.gatewayVersion()).isEqualTo(17L);
            assertThat(beforeRestart.consumeOnce(
                            localId, owner, gatewayId, 17L, "tool-alpha", ARG_FINGERPRINT, now + 2))
                    .isEmpty();

            try (Connection c = ds.getConnection();
                    PreparedStatement check = c.prepareStatement(
                            """
                         SELECT upstream_state_enc,consumed_at
                         FROM clever_direct_mrtr_binding WHERE id=?
                         """)) {
                check.setString(1, localId);
                try (ResultSet rs = check.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).doesNotContain(upstreamState).startsWith("v2:");
                    assertThat(rs.getLong(2)).isEqualTo(now + 1);
                    assertThat(rs.next()).isFalse();
                }
            }
        }
    }

    @Test
    @Timeout(120)
    void postgresExpiredTokensAreRejectedAndCleanupIsBounded() throws Exception {
        verifyExpiryCleanup("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    @Timeout(120)
    void mysqlExpiredTokensAreRejectedAndCleanupIsBounded() throws Exception {
        verifyExpiryCleanup("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    /**
     * Run cleanup exclusively inside a disposable SQL namespace. A global
     * DELETE must never affect other concurrent acceptance tests sharing the
     * same physical PostgreSQL/MySQL service.
     */
    private static void verifyExpiryCleanup(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        try (IsolatedSqlNamespace isolated = new IsolatedSqlNamespace(
                url, env("CLEVER_TEST_" + engine + "_USER"), env("CLEVER_TEST_" + engine + "_PASSWORD"), dialect)) {
            DataSource db = isolated.dataSource();
            new JdbcSchemaMigrator(db, dialect).migrate();
            String key = Base64.getEncoder()
                    .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            JdbcDirectProxyMrtrStore a = new JdbcDirectProxyMrtrStore(db, SecretCipher.fromBase64(Optional.of(key)));
            JdbcDirectProxyMrtrStore b = new JdbcDirectProxyMrtrStore(db, SecretCipher.fromBase64(Optional.of(key)));
            String subject = "cleanup-owner-" + UUID.randomUUID();
            Principal principal =
                    new Principal(subject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
            ObjectNode pending = JSON.createObjectNode();
            pending.putObject("roots-1").put("method", "roots/list");
            long now = System.currentTimeMillis();
            String expiredOne = UUID.randomUUID().toString();
            String expiredTwo = UUID.randomUUID().toString();
            String live = UUID.randomUUID().toString();
            for (String id : new String[] {expiredOne, expiredTwo, live}) {
                long expiresAt = id.equals(live) ? now + 60_000L : now - 1L;
                a.create(new DirectProxyMrtrBinding(
                        id,
                        "gateway-1",
                        7L,
                        "tool-alpha",
                        ARG_FINGERPRINT,
                        subject,
                        CredentialType.SESSION,
                        null,
                        "private-upstream-" + id,
                        pending,
                        now - 30_000L,
                        expiresAt));
            }
            // Expired handles must not be claimable even when still persisted.
            assertThat(b.consumeOnce(expiredOne, principal, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now))
                    .isEmpty();
            assertThat(b.consumeOnce(expiredTwo, principal, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now))
                    .isEmpty();
            assertThat(a.deleteExpired(now, 1)).isEqualTo(1);
            assertThat(b.deleteExpired(now, 1)).isEqualTo(1);
            assertThat(a.deleteExpired(now, 1)).isZero();
            // Nothing unexpired may be removed by the cleanup batch.
            try (Connection c = db.getConnection();
                    Statement s = c.createStatement();
                    ResultSet rows = s.executeQuery("SELECT id FROM clever_direct_mrtr_binding")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(live);
                assertThat(rows.next()).isFalse();
            }
            assertThat(b.consumeOnce(live, principal, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now))
                    .isPresent();
            assertThat(a.consumeOnce(live, principal, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 1))
                    .isEmpty();
            assertThat(b.deleteExpired(now, 10)).isZero();
        }
    }

    @Test
    @Timeout(120)
    void postgresConcurrentExpiryMaintenancePreservesLiveTokens() throws Exception {
        verifyConcurrentExpiryCleanup("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    @Timeout(120)
    void mysqlConcurrentExpiryMaintenancePreservesLiveTokens() throws Exception {
        verifyConcurrentExpiryCleanup("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    /**
     * Replicas may trigger the same bounded maintenance cycle concurrently.
     * Each must report at most its configured deletion limit; after both have
     * finished, no live continuation may have been removed or consumed.
     */
    private static void verifyConcurrentExpiryCleanup(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, engine + " is not configured");
        try (IsolatedSqlNamespace isolated = new IsolatedSqlNamespace(
                url, env("CLEVER_TEST_" + engine + "_USER"), env("CLEVER_TEST_" + engine + "_PASSWORD"), dialect)) {
            DataSource ds = isolated.dataSource();
            new JdbcSchemaMigrator(ds, dialect).migrate();
            String key = Base64.getEncoder()
                    .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            JdbcDirectProxyMrtrStore replicaA =
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key)));
            JdbcDirectProxyMrtrStore replicaB =
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key)));
            String subject = "maintenance-" + UUID.randomUUID();
            long now = System.currentTimeMillis();
            ObjectNode requests = JSON.createObjectNode();
            requests.putObject("roots-1").put("method", "roots/list");
            String live = UUID.randomUUID().toString();
            for (int i = 0; i < 4; i++) {
                String id = UUID.randomUUID().toString();
                replicaA.create(new DirectProxyMrtrBinding(
                        id,
                        "gateway-1",
                        7L,
                        "tool-alpha",
                        ARG_FINGERPRINT,
                        subject,
                        CredentialType.SESSION,
                        null,
                        "expired-" + id,
                        requests,
                        now - 20_000L,
                        now - 1L));
            }
            replicaA.create(new DirectProxyMrtrBinding(
                    live,
                    "gateway-1",
                    7L,
                    "tool-alpha",
                    ARG_FINGERPRINT,
                    subject,
                    CredentialType.SESSION,
                    null,
                    "live-" + live,
                    requests,
                    now,
                    now + 60_000L));

            java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
            java.util.concurrent.CountDownLatch begin = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Integer> cleanupA = () -> {
                ready.countDown();
                if (!begin.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("Replica B missed cleanup barrier");
                return replicaA.deleteExpired(now, 1);
            };
            java.util.concurrent.Callable<Integer> cleanupB = () -> {
                ready.countDown();
                if (!begin.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("Replica A missed cleanup barrier");
                return replicaB.deleteExpired(now, 1);
            };
            int a, b;
            try (java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                java.util.concurrent.Future<Integer> fa = executor.submit(cleanupA);
                java.util.concurrent.Future<Integer> fb = executor.submit(cleanupB);
                assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                begin.countDown();
                a = fa.get(15, java.util.concurrent.TimeUnit.SECONDS);
                b = fb.get(15, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertThat(a).isBetween(0, 1);
            assertThat(b).isBetween(0, 1);
            int remainingExpired = 4 - a - b;
            try (Connection c = ds.getConnection();
                    PreparedStatement select =
                            c.prepareStatement("SELECT COUNT(*) FROM clever_direct_mrtr_binding WHERE expires_at<=?")) {
                select.setLong(1, now);
                try (ResultSet rows = select.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(remainingExpired);
                }
            }
            for (int i = 0; i < remainingExpired; i++) {
                assertThat(replicaA.deleteExpired(now, 1)).isEqualTo(1);
            }
            assertThat(replicaB.deleteExpired(now, 1)).isZero();
            Principal owner = new Principal(subject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
            assertThat(replicaB.consumeOnce(live, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now))
                    .isPresent();
            assertThat(replicaA.consumeOnce(live, owner, "gateway-1", 7L, "tool-alpha", ARG_FINGERPRINT, now + 1))
                    .isEmpty();
            try (Connection c = ds.getConnection();
                    Statement select = c.createStatement();
                    ResultSet rows = select.executeQuery("SELECT id FROM clever_direct_mrtr_binding")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(live);
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
    }

    private static final class IsolatedSqlNamespace implements AutoCloseable {
        private final String url;
        private final String user;
        private final String password;
        private final StandardDatabaseDialect dialect;
        private final String name;

        private IsolatedSqlNamespace(String url, String user, String password, StandardDatabaseDialect dialect)
                throws SQLException {
            this.url = url;
            this.user = user;
            this.password = password;
            this.dialect = dialect;
            this.name = "clever_mrtr_upgrade_" + UUID.randomUUID().toString().replace("-", "");
            if (dialect != StandardDatabaseDialect.POSTGRESQL && dialect != StandardDatabaseDialect.MYSQL) {
                throw new IllegalArgumentException("Only disposable PostgreSQL/MySQL schemas are supported");
            }
            try (Connection connection = DriverManager.getConnection(url, user, password);
                    Statement ddl = connection.createStatement()) {
                ddl.execute(
                        dialect == StandardDatabaseDialect.POSTGRESQL
                                ? "CREATE SCHEMA " + name
                                : "CREATE DATABASE " + name);
            }
        }

        private DataSource dataSource() {
            return new DriverManagerDataSource(url, user, password, name, dialect);
        }

        @Override
        public void close() throws SQLException {
            try (Connection connection = DriverManager.getConnection(url, user, password);
                    Statement ddl = connection.createStatement()) {
                ddl.execute(
                        dialect == StandardDatabaseDialect.POSTGRESQL
                                ? "DROP SCHEMA " + name + " CASCADE"
                                : "DROP DATABASE " + name);
            }
        }
    }

    private record DriverManagerDataSource(
            String url, String user, String password, String namespace, StandardDatabaseDialect dialect)
            implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return getConnection(user, password);
        }

        @Override
        public Connection getConnection(String username, String secret) throws SQLException {
            Connection connection = DriverManager.getConnection(url, username, secret);
            try {
                if (dialect == StandardDatabaseDialect.POSTGRESQL) {
                    connection.setSchema(namespace);
                } else {
                    connection.setCatalog(namespace);
                }
                return connection;
            } catch (SQLException setupFailure) {
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    setupFailure.addSuppressed(closeFailure);
                }
                throw setupFailure;
            }
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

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
