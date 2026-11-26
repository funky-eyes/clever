package icu.funkye.clever.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Exercises cleanup and concurrent exchange leases on dedicated disposable databases. */
class JdbcOAuthExchangeCleanupCrossDatabaseTest {
    private static final String AUDIENCE = "a".repeat(64);

    @Test
    void h2() throws Exception {
        exercise(
                "jdbc:h2:mem:oauth-cleanup-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "sa",
                "",
                StandardDatabaseDialect.H2);
    }

    @Test
    void postgres() throws Exception {
        external("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        external("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void external(String engine, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "disposable database required");
        String url = System.getenv("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null && !url.isBlank(), "disposable database URL required");
        exercise(
                url,
                System.getenv("CLEVER_TEST_" + engine + "_USER"),
                System.getenv("CLEVER_TEST_" + engine + "_PASSWORD"),
                dialect);
    }

    private static HikariDataSource pool(String url, String user, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        return new HikariDataSource(config);
    }

    private static void exercise(String url, String user, String password, StandardDatabaseDialect dialect)
            throws Exception {
        try (var first = pool(url, user, password);
                var second = pool(url, user, password)) {
            // Match production migration discovery, including every loaded module.
            new JdbcSchemaMigrator(first, dialect).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var clock = java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC);
            var writer = new JdbcGatewayOAuthStore(first, cipher, clock);
            var cleaner = new JdbcGatewayOAuthStore(second, cipher, clock);
            String userId = UUID.randomUUID().toString();
            String gatewayId = UUID.randomUUID().toString();
            try {
                try (var c = first.getConnection()) {
                    try (var ps = c.prepareStatement(
                            "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,NULL,NULL,NULL,TRUE,FALSE,1,1,0)")) {
                        ps.setString(1, userId);
                        ps.setString(2, "oauth-" + userId);
                        ps.executeUpdate();
                    }
                    try (var ps = c.prepareStatement(
                            "INSERT INTO clever_gateway(id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,add_headers_enc,remove_headers_json,created_at,updated_at,version) VALUES (?,?,?,'STREAMABLEHTTP','oauth',NULL,TRUE,'private',NULL,?,NULL,'[]',1,1,0)")) {
                        ps.setString(1, gatewayId);
                        ps.setString(2, "oauth-" + gatewayId);
                        ps.setString(3, "https://example.invalid/mcp");
                        ps.setString(4, userId);
                        ps.executeUpdate();
                    }
                }
                String expired = key(1);
                String current = key(2);
                save(writer, gatewayId, userId, expired, "old", 999, 1000);
                save(writer, gatewayId, userId, current, "current", 999, 1001);
                assertThat(writer.tryAcquireExchangeLease(gatewayId, userId, AUDIENCE, key(3), "expired", 999, 1000))
                        .isTrue();
                assertThat(writer.tryAcquireExchangeLease(gatewayId, userId, AUDIENCE, key(4), "active", 999, 1001))
                        .isTrue();
                assertThat(cleaner.deleteExpiredExchangeTokens(1000)).isEqualTo(1);
                assertThat(writer.findExchangeToken(gatewayId, userId, AUDIENCE, expired))
                        .isEmpty();
                assertThat(writer.findExchangeToken(gatewayId, userId, AUDIENCE, current))
                        .isPresent();
                assertThat(lease(first.getConnection(), gatewayId, userId, key(3)))
                        .isEmpty();
                assertThat(lease(first.getConnection(), gatewayId, userId, key(4)))
                        .contains("active");

                try (var executor = Executors.newFixedThreadPool(2)) {
                    for (int i = 0; i < 10; i++) {
                        String renewalKey = key(10 + i);
                        assertThat(writer.tryAcquireExchangeLease(
                                        gatewayId, userId, AUDIENCE, renewalKey, "old", 999, 1000))
                                .isTrue();
                        race(executor, () -> cleaner.deleteExpiredExchangeTokens(1000), () -> {
                            assertThat(writer.tryAcquireExchangeLease(
                                            gatewayId, userId, AUDIENCE, renewalKey, "renewed", 1000, 1100))
                                    .isTrue();
                            return null;
                        });
                        assertThat(lease(first.getConnection(), gatewayId, userId, renewalKey))
                                .contains("renewed");
                        assertThat(cleaner.tryAcquireExchangeLease(
                                        gatewayId, userId, AUDIENCE, renewalKey, "other", 1001, 1100))
                                .isFalse();
                        assertThat(writer.saveExchangeTokenIfLease(
                                        token(gatewayId, userId, renewalKey, "renewed-token", 1001, 1200), "renewed"))
                                .isTrue();

                        String saveKey = key(30 + i);
                        save(writer, gatewayId, userId, saveKey, "old-token", 999, 1000);
                        assertThat(writer.tryAcquireExchangeLease(
                                        gatewayId, userId, AUDIENCE, saveKey, "writer", 1000, 1100))
                                .isTrue();
                        race(executor, () -> cleaner.deleteExpiredExchangeTokens(1000), () -> {
                            assertThat(writer.saveExchangeTokenIfLease(
                                            token(gatewayId, userId, saveKey, "new-token", 1001, 1200), "writer"))
                                    .isTrue();
                            return null;
                        });
                        assertThat(writer.findExchangeToken(gatewayId, userId, AUDIENCE, saveKey))
                                .get()
                                .extracting(GatewayOAuthExchangeToken::accessToken)
                                .isEqualTo("new-token");
                    }
                }
            } finally {
                try (var c = first.getConnection()) {
                    try (var ps = c.prepareStatement("DELETE FROM clever_gateway WHERE id=?")) {
                        ps.setString(1, gatewayId);
                        ps.executeUpdate();
                    }
                    try (var ps = c.prepareStatement("DELETE FROM clever_user WHERE id=?")) {
                        ps.setString(1, userId);
                        ps.executeUpdate();
                    }
                }
            }
        }
    }

    private static String key(int value) {
        return String.format("%064x", value);
    }

    private static GatewayOAuthExchangeToken token(
            String gateway, String user, String key, String value, long now, long expiry) {
        return new GatewayOAuthExchangeToken(gateway, user, AUDIENCE, key, value, expiry, now, now);
    }

    private static void save(
            JdbcGatewayOAuthStore store, String gateway, String user, String key, String value, long now, long expiry)
            throws Exception {
        assertThat(store.tryAcquireExchangeLease(gateway, user, AUDIENCE, key, "seed", now, now + 200))
                .isTrue();
        assertThat(store.saveExchangeTokenIfLease(token(gateway, user, key, value, now, expiry), "seed"))
                .isTrue();
    }

    private static Optional<String> lease(Connection connection, String gateway, String user, String key)
            throws Exception {
        try (connection;
                var ps = connection.prepareStatement(
                        "SELECT lease_id FROM clever_oauth_exchange_lease WHERE gateway_id=? AND user_id=? AND audience_hash=? AND exchange_key_hash=?")) {
            ps.setString(1, gateway);
            ps.setString(2, user);
            ps.setString(3, AUDIENCE);
            ps.setString(4, key);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    private static void race(java.util.concurrent.ExecutorService executor, Callable<?> left, Callable<?> right)
            throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        Future<?> a = executor.submit(() -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
            return left.call();
        });
        Future<?> b = executor.submit(() -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
            return right.call();
        });
        try {
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            a.get(20, TimeUnit.SECONDS);
            b.get(20, TimeUnit.SECONDS);
        } finally {
            start.countDown();
        }
    }
}
