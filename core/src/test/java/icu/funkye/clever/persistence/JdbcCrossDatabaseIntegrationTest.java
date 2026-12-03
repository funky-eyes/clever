package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.IdentityConflictException;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.TeamRecord;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;
import icu.funkye.clever.oauth.GatewayOAuthState;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.oauth.RegisteredOAuthClient;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.security.JdbcSecretReencryptionService;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Opt-in smoke tests against real database engines.
 *
 * <p>The configured databases must be disposable Clever test databases because this test runs schema migrations.
 * CI can enable them with CLEVER_TEST_POSTGRES_URL / CLEVER_TEST_MYSQL_URL and matching USER/PASSWORD variables.</p>
 */
class JdbcCrossDatabaseIntegrationTest {
    @Test
    void postgresConcurrentFreshSchemaMigrations() throws Exception {
        concurrentFreshMigrations("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlConcurrentFreshSchemaMigrations() throws Exception {
        concurrentFreshMigrations("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void concurrentFreshMigrations(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = System.getenv("CLEVER_TEST_" + engine + "_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "real database is not configured");
        String user = valueOrEmpty(System.getenv("CLEVER_TEST_" + engine + "_USER"));
        String password = valueOrEmpty(System.getenv("CLEVER_TEST_" + engine + "_PASSWORD"));
        // Each repetition begins on a fresh schema, with independent JDBC sessions
        // and production ServiceLoader module discovery.
        for (int repetition = 0; repetition < 3; repetition++) {
            try (IsolatedSqlNamespace isolated = new IsolatedSqlNamespace(url, user, password, dialect)) {
                DataSource dataSource = isolated.dataSource();
                var executor = java.util.concurrent.Executors.newFixedThreadPool(3);
                var ready = new java.util.concurrent.CountDownLatch(3);
                var start = new java.util.concurrent.CountDownLatch(1);
                try {
                    var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                    for (int i = 0; i < 3; i++) {
                        futures.add(executor.submit(() -> {
                            ready.countDown();
                            if (!start.await(15, java.util.concurrent.TimeUnit.SECONDS)) {
                                throw new IllegalStateException("migration start barrier timed out");
                            }
                            new JdbcSchemaMigrator(dataSource, dialect).migrate();
                            return null;
                        }));
                    }
                    assertThat(ready.await(15, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    start.countDown();
                    for (var future : futures) future.get(180, java.util.concurrent.TimeUnit.SECONDS);
                    assertThat(appliedMigrationCount(dataSource)).isGreaterThanOrEqualTo(4);
                    // A fresh session must acquire the lock after all workers returned.
                    new JdbcSchemaMigrator(dataSource, dialect).migrate();
                } finally {
                    start.countDown();
                    executor.shutdownNow();
                    assertThat(executor.awaitTermination(20, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                }
            }
        }
        // Simulate an extension mistakenly losing the session lock. The
        // migrator must fail and evict the underlying pooled JDBC session.
        try (IsolatedSqlNamespace isolated = new IsolatedSqlNamespace(url, user, password, dialect)) {
            var config = new com.zaxxer.hikari.HikariConfig();
            config.setDataSource(isolated.dataSource());
            config.setMaximumPoolSize(1);
            config.setMinimumIdle(0);
            try (var pool = new com.zaxxer.hikari.HikariDataSource(config)) {
                var oldSession = new java.util.concurrent.atomic.AtomicLong();
                JdbcMigrationModule module = new JdbcMigrationModule() {
                    @Override
                    public String id() {
                        return "lock-eviction-test";
                    }

                    @Override
                    public List<JdbcMigration> migrations(DatabaseDialect ignored) {
                        return List.of(new JdbcMigration(1, "force lock loss", connection -> {
                            try (Statement statement = connection.createStatement();
                                    ResultSet rs = statement.executeQuery(
                                            dialect == StandardDatabaseDialect.POSTGRESQL
                                                    ? "SELECT pg_backend_pid()"
                                                    : "SELECT CONNECTION_ID()")) {
                                if (!rs.next()) throw new SQLException("missing session id");
                                oldSession.set(rs.getLong(1));
                            }
                            try (Statement statement = connection.createStatement()) {
                                statement.execute(
                                        dialect == StandardDatabaseDialect.POSTGRESQL
                                                ? "SELECT pg_advisory_unlock(18942684123451980)"
                                                : "SELECT RELEASE_LOCK('clever.schema.migration.v1')");
                            }
                        }));
                    }
                };
                assertThatThrownBy(() -> new JdbcSchemaMigrator(pool, dialect, List.of(module)).migrate())
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("release the Clever schema migration lock");
                try (Connection connection = pool.getConnection();
                        Statement statement = connection.createStatement();
                        ResultSet rs = statement.executeQuery(
                                dialect == StandardDatabaseDialect.POSTGRESQL
                                        ? "SELECT pg_backend_pid()"
                                        : "SELECT CONNECTION_ID()")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isNotEqualTo(oldSession.get());
                }

                var shouldFail = new java.util.concurrent.atomic.AtomicBoolean(true);
                JdbcMigrationModule retry = new JdbcMigrationModule() {
                    @Override
                    public String id() {
                        return "lock-failure-retry-test";
                    }

                    @Override
                    public List<JdbcMigration> migrations(DatabaseDialect ignored) {
                        return List.of(new JdbcMigration(1, "injected migration failure", connection -> {
                            if (shouldFail.get()) throw new SQLException("injected migration failure");
                        }));
                    }
                };
                var failing = new JdbcSchemaMigrator(pool, dialect, List.of(module, retry));
                assertThatThrownBy(failing::migrate)
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("injected migration failure");
                // Probe from a different physical session: reacquiring on
                // the same pooled session would hide a leaked reentrant lock.
                try (Connection independent = isolated.dataSource().getConnection();
                        Statement statement = independent.createStatement();
                        ResultSet rs = statement.executeQuery(
                                dialect == StandardDatabaseDialect.POSTGRESQL
                                        ? "SELECT pg_try_advisory_lock(18942684123451980)"
                                        : "SELECT IS_FREE_LOCK('clever.schema.migration.v1')")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean(1)).isTrue();
                }
                shouldFail.set(false);
                new JdbcSchemaMigrator(pool, dialect, List.of(module, retry)).migrate();
            }
        }
    }

    @Test
    void postgresSchemaAndGeneratedKeysWhenConfigured() throws Exception {
        runConfigured("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlSchemaAndGeneratedKeysWhenConfigured() throws Exception {
        runConfigured("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void runConfigured(String engine, StandardDatabaseDialect expected) throws Exception {
        String url = System.getenv("CLEVER_TEST_" + engine + "_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "CLEVER_TEST_" + engine + "_URL is not configured");
        String user = valueOrEmpty(System.getenv("CLEVER_TEST_" + engine + "_USER"));
        String password = valueOrEmpty(System.getenv("CLEVER_TEST_" + engine + "_PASSWORD"));
        // This acceptance flow installs a current-key-only CHECK fence on
        // every encrypted column. Never leave those DDL constraints on the
        // shared matrix schema: independent test fixtures intentionally use
        // independent encryption keys and may run in either class order.
        try (IsolatedSqlNamespace isolated = new IsolatedSqlNamespace(url, user, password, expected)) {
            runIsolated(isolated.dataSource(), expected);
        }
    }

    private static void runIsolated(DataSource dataSource, StandardDatabaseDialect expected) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(DatabaseDialectResolver.resolve(connection, "auto")).isEqualTo(expected);
        }

        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(dataSource, expected);
        migrator.migrate();
        migrator.migrate();
        assertThat(appliedMigrationCount(dataSource)).isGreaterThanOrEqualTo(4);
        verifyDatabaseDowngradeIsRejected(dataSource, migrator);

        String suffix = UUID.randomUUID().toString().replace("-", "");
        verifyLastEnabledAdministratorFence(dataSource, suffix);
        String gatewayId = UUID.randomUUID().toString();
        String userId = UUID.randomUUID().toString();
        String resourceId = UUID.randomUUID().toString();
        String encryptionKey = Base64.getEncoder().encodeToString(new byte[32]);
        SecretCipher secretCipher = SecretCipher.fromBase64(Optional.of(encryptionKey));
        String serverId = UUID.randomUUID().toString();
        String providerEntityId = "external-provider-" + "x".repeat(120) + suffix;
        String longUri = "https://portable.example/" + "x".repeat(5000) + "/" + suffix;
        long sequence = -1L;
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement userRow = connection.prepareStatement(
                    """
                    INSERT INTO clever_user
                    (id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version)
                    VALUES (?,?,NULL,NULL,NULL,TRUE,FALSE,1,1,0)
                    """)) {
                userRow.setString(1, userId);
                userRow.setString(2, "portable-user-" + suffix);
                assertThat(userRow.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement gateway = connection.prepareStatement(
                    """
                    INSERT INTO clever_gateway
                    (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                gateway.setString(1, gatewayId);
                gateway.setString(2, "portable-" + suffix);
                gateway.setString(3, "https://upstream.example/mcp");
                gateway.setString(4, "streamable_http");
                gateway.setString(5, "open");
                gateway.setBoolean(6, true);
                gateway.setString(7, "private");
                gateway.setString(8, "[]");
                gateway.setLong(9, 1L);
                gateway.setLong(10, 1L);
                gateway.setLong(11, 0L);
                assertThat(gateway.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement oauthToken = connection.prepareStatement(
                    """
                    INSERT INTO clever_oauth_token
                    (gateway_id,user_id,issuer,access_token_enc,refresh_token_enc,token_type,expires_at,scopes_json,
                     refresh_lease_id,refresh_lease_until,created_at,updated_at)
                    VALUES (?,?,NULL,?,NULL,'Bearer',10000,'[]',NULL,NULL,1,1)
                    """)) {
                oauthToken.setString(1, gatewayId);
                oauthToken.setString(2, userId);
                oauthToken.setString(3, legacyV1(encryptionKey, "portable-access-secret"));
                assertThat(oauthToken.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement resource = connection.prepareStatement(
                    """
                    INSERT INTO clever_resource
                    (id,gateway_id,uri,uri_hash,enabled,visibility,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """)) {
                resource.setString(1, resourceId);
                resource.setString(2, gatewayId);
                resource.setString(3, longUri);
                resource.setString(4, StableKeyHash.sha256(longUri));
                resource.setBoolean(5, true);
                resource.setString(6, "private");
                resource.setLong(7, 1L);
                resource.setLong(8, 1L);
                resource.setLong(9, 0L);
                assertThat(resource.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement event = connection.prepareStatement(
                    """
                    INSERT INTO clever_notification_event
                    (event_type,required_permission,visibility,server_ids_json,created_at)
                    VALUES (?,?,?,?,?)
                    """,
                    Statement.RETURN_GENERATED_KEYS)) {
                event.setString(1, "TOOLS_LIST_CHANGED");
                event.setString(2, "tools.read");
                event.setString(3, "private");
                event.setString(4, "[]");
                event.setLong(5, System.currentTimeMillis());
                assertThat(event.executeUpdate()).isEqualTo(1);
                try (ResultSet keys = event.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    sequence = keys.getLong(1);
                    assertThat(sequence).isPositive();
                }
            }
            try (PreparedStatement server = connection.prepareStatement(
                    """
                    INSERT INTO clever_server
                    (id,name,tags_json,enabled,visibility,owner_id,created_at,updated_at,version)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """)) {
                server.setString(1, serverId);
                server.setString(2, "portable-server-" + suffix);
                server.setString(3, "[]");
                server.setBoolean(4, true);
                server.setString(5, "private");
                server.setString(6, "portable-owner");
                server.setLong(7, 1L);
                server.setLong(8, 1L);
                server.setLong(9, 0L);
                assertThat(server.executeUpdate()).isEqualTo(1);
            }
            try (PreparedStatement association = connection.prepareStatement(
                    "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES (?,?,?)")) {
                association.setString(1, serverId);
                association.setString(2, "tool");
                association.setString(3, providerEntityId);
                assertThat(association.executeUpdate()).isEqualTo(1);
            }

            JdbcSecretReencryptionService reencryption = new JdbcSecretReencryptionService(dataSource, secretCipher);
            assertThat(reencryption.staleSecretCount()).isEqualTo(1);
            JdbcSecretReencryptionService.RotationReport rotation = reencryption.reencryptBatch(32);
            assertThat(rotation.reencrypted()).isEqualTo(1);
            assertThat(rotation.conflicts()).isZero();
            assertThat(rotation.staleAfter()).isZero();
            assertThat(reencryption.migrationComplete()).isTrue();
            assertThat(reencryption.verifyDecryptable().encryptedValuesChecked())
                    .isGreaterThanOrEqualTo(1);
            assertThat(reencryption.widenWriteFenceToConfiguredKeyring().protectedColumns())
                    .as("write fence includes the secondary LLM provider credential")
                    .isEqualTo(23);
            try (PreparedStatement legacyWrite = connection.prepareStatement(
                    "UPDATE clever_oauth_token SET access_token_enc=? WHERE gateway_id=? AND user_id=?")) {
                legacyWrite.setString(1, legacyV1(encryptionKey, "portable-access-secret"));
                legacyWrite.setString(2, gatewayId);
                legacyWrite.setString(3, userId);
                assertThat(legacyWrite.executeUpdate()).isEqualTo(1);
            }
            assertThat(reencryption.reencryptBatch(32).staleAfter()).isZero();
            assertThat(reencryption.narrowWriteFenceToCurrent().retirementReady())
                    .isTrue();
            try (PreparedStatement blockedLegacyWrite = connection.prepareStatement(
                    "UPDATE clever_oauth_token SET access_token_enc=? WHERE gateway_id=? AND user_id=?")) {
                blockedLegacyWrite.setString(1, "v1:blocked-sentinel");
                blockedLegacyWrite.setString(2, gatewayId);
                blockedLegacyWrite.setString(3, userId);
                assertThatThrownBy(blockedLegacyWrite::executeUpdate).isInstanceOf(SQLException.class);
            }
            try (PreparedStatement verify = connection.prepareStatement(
                    "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {
                verify.setString(1, gatewayId);
                verify.setString(2, userId);
                try (ResultSet rs = verify.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    String encoded = rs.getString(1);
                    assertThat(encoded).startsWith(secretCipher.currentEnvelopePrefix());
                    assertThat(secretCipher.decrypt(encoded)).isEqualTo("portable-access-secret");
                }
            }

            // SELECT ... FOR UPDATE + decrypt/compare/delete must be portable on both acceptance databases.
            JdbcGatewayOAuthStore oauthStore = new JdbcGatewayOAuthStore(
                    dataSource, secretCipher, java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC));
            assertThat(oauthStore.deleteTokenIfAccessToken(gatewayId, userId, "stale-portable-access"))
                    .isFalse();
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(icu.funkye.clever.oauth.GatewayOAuthToken::accessToken)
                    .isEqualTo("portable-access-secret");
            assertThat(oauthStore.deleteTokenIfAccessToken(gatewayId, userId, "portable-access-secret"))
                    .isTrue();
            assertThat(oauthStore.findToken(gatewayId, userId)).isEmpty();

            GatewayOAuthToken baseline = new GatewayOAuthToken(
                    gatewayId,
                    userId,
                    null,
                    "portable-baseline",
                    "portable-refresh",
                    "Bearer",
                    20_000L,
                    java.util.List.of("mcp:read"),
                    900,
                    900,
                    "a".repeat(64));
            oauthStore.saveToken(baseline);
            GatewayOAuthToken oldRevision =
                    oauthStore.findToken(gatewayId, userId).orElseThrow();
            JdbcGatewayOAuthStore otherReplica = new JdbcGatewayOAuthStore(dataSource, secretCipher);
            otherReplica.saveToken(baseline);
            GatewayOAuthToken replacement =
                    otherReplica.findToken(gatewayId, userId).orElseThrow();
            assertThat(replacement.storageRevision()).isNotEqualTo(oldRevision.storageRevision());
            assertThat(oauthStore.deleteTokenIfCurrent(oldRevision)).isFalse();
            assertThat(oauthStore.deleteTokenIfCurrent(baseline)).isFalse();
            assertThat(otherReplica.deleteTokenIfCurrent(replacement)).isTrue();
            oauthStore.saveToken(baseline);
            JdbcGatewayOAuthStoreTest.assertSameTokenSuccessorSurvivesLockedDelete(
                    dataSource, secretCipher, oauthStore, baseline);
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(GatewayOAuthToken::endpointBinding)
                    .isEqualTo("a".repeat(64));
            String staleHash = StableKeyHash.sha256("stale-callback-" + suffix);
            GatewayOAuthState staleState = new GatewayOAuthState(
                    staleHash,
                    gatewayId,
                    0,
                    userId,
                    "portable-client",
                    "portable-old-verifier",
                    "https://clever.example/oauth/callback",
                    10_000,
                    900);
            oauthStore.createState(staleState);
            assertThat(oauthStore.consumeState(staleHash, 1_000)).isPresent();
            assertThat(oauthStore.tryAcquireRefreshLease(gatewayId, userId, "portable-stale-refresh", 1_000, 1_300))
                    .isTrue();
            String winnerHash = StableKeyHash.sha256("winner-callback-" + suffix);
            GatewayOAuthState winnerState = new GatewayOAuthState(
                    winnerHash,
                    gatewayId,
                    0,
                    userId,
                    "portable-client",
                    "portable-new-verifier",
                    "https://clever.example/oauth/callback",
                    10_100,
                    1_001);
            oauthStore.createState(winnerState);
            GatewayOAuthToken staleCallback = new GatewayOAuthToken(
                    gatewayId,
                    userId,
                    null,
                    "portable-must-not-win",
                    "portable-old-refresh",
                    "Bearer",
                    21_000L,
                    java.util.List.of("mcp:read"),
                    900,
                    1_002);
            assertThat(oauthStore.saveAuthorizedToken(staleCallback, staleHash)).isFalse();
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(GatewayOAuthToken::accessToken)
                    .isEqualTo("portable-baseline");
            assertThat(oauthStore.consumeState(winnerHash, 1_002)).isPresent();
            GatewayOAuthToken winner = new GatewayOAuthToken(
                    gatewayId,
                    userId,
                    null,
                    "portable-winner",
                    "portable-winner-refresh",
                    "Bearer",
                    22_000L,
                    java.util.List.of("mcp:read"),
                    900,
                    1_003,
                    "b".repeat(64));
            assertThat(oauthStore.saveAuthorizedToken(winner, winnerHash)).isTrue();
            assertThat(oauthStore.saveRefreshedToken(baseline, "portable-stale-refresh"))
                    .isFalse();
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(GatewayOAuthToken::accessToken)
                    .isEqualTo("portable-winner");
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(GatewayOAuthToken::endpointBinding)
                    .isEqualTo("b".repeat(64));
            assertThat(oauthStore.deleteToken(gatewayId, userId)).isTrue();

            GatewayOAuthToken refreshBaseline = new GatewayOAuthToken(
                    gatewayId,
                    userId,
                    null,
                    "portable-refresh-baseline",
                    "portable-refresh-secret",
                    "Bearer",
                    23_000L,
                    java.util.List.of("mcp:read"),
                    1_100,
                    1_100);
            oauthStore.saveToken(refreshBaseline);
            assertThat(oauthStore.tryAcquireRefreshLease(gatewayId, userId, "portable-expired-refresh", 1_200, 1_260))
                    .isTrue();
            GatewayOAuthToken expiredRefresh = new GatewayOAuthToken(
                    gatewayId,
                    userId,
                    null,
                    "portable-expired-refresh",
                    "portable-expired-refresh-secret",
                    "Bearer",
                    24_000L,
                    java.util.List.of("mcp:read"),
                    1_100,
                    1_260);
            assertThat(oauthStore.saveRefreshedToken(expiredRefresh, "portable-expired-refresh"))
                    .isFalse();
            assertThat(oauthStore.deleteTokenIfRefreshLease(gatewayId, userId, "portable-expired-refresh", 1_260))
                    .isFalse();
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(GatewayOAuthToken::accessToken)
                    .isEqualTo("portable-refresh-baseline");
            assertThat(oauthStore.tryAcquireRefreshLease(gatewayId, userId, "portable-refresh-winner", 1_260, 1_320))
                    .isTrue();
            GatewayOAuthToken refreshWinner = new GatewayOAuthToken(
                    gatewayId,
                    userId,
                    null,
                    "portable-refresh-winner",
                    "portable-refresh-winner-secret",
                    "Bearer",
                    25_000L,
                    java.util.List.of("mcp:read"),
                    1_100,
                    1_261,
                    "c".repeat(64));
            assertThat(oauthStore.saveRefreshedToken(refreshWinner, "portable-refresh-winner"))
                    .isTrue();
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(GatewayOAuthToken::accessToken)
                    .isEqualTo("portable-refresh-winner");
            assertThat(oauthStore.findToken(gatewayId, userId))
                    .get()
                    .extracting(GatewayOAuthToken::endpointBinding)
                    .isEqualTo("c".repeat(64));
            assertThat(oauthStore.deleteToken(gatewayId, userId)).isTrue();

            String portableIssuer = "https://issuer.example/" + suffix;
            assertThat(oauthStore.tryAcquireRegistrationLease(
                            gatewayId, portableIssuer, "portable-dcr-expired", 1_000, 1_060))
                    .isTrue();
            RegisteredOAuthClient expiredRegistration = new RegisteredOAuthClient(
                    gatewayId,
                    portableIssuer,
                    "portable-must-not-publish",
                    "portable-expired-secret",
                    java.util.List.of("https://clever.example/oauth/callback"),
                    java.util.List.of("authorization_code"),
                    java.util.List.of("code"),
                    java.util.List.of("mcp:read"),
                    "client_secret_basic",
                    null,
                    null,
                    null,
                    1_000,
                    1_060);
            assertThat(oauthStore.saveRegisteredClientIfRegistrationLease(expiredRegistration, "portable-dcr-expired"))
                    .isFalse();
            assertThat(oauthStore.findRegisteredClient(gatewayId, portableIssuer))
                    .isEmpty();
            assertThat(oauthStore.tryAcquireRegistrationLease(
                            gatewayId, portableIssuer, "portable-dcr-winner", 1_060, 1_120))
                    .isTrue();
            RegisteredOAuthClient winningRegistration = new RegisteredOAuthClient(
                    gatewayId,
                    portableIssuer,
                    "portable-dcr-winner",
                    "portable-winner-secret",
                    expiredRegistration.redirectUris(),
                    expiredRegistration.grantTypes(),
                    expiredRegistration.responseTypes(),
                    expiredRegistration.scopes(),
                    expiredRegistration.tokenEndpointAuthMethod(),
                    null,
                    null,
                    null,
                    1_000,
                    1_061);
            assertThat(oauthStore.saveRegisteredClientIfRegistrationLease(winningRegistration, "portable-dcr-winner"))
                    .isTrue();
            assertThat(oauthStore.findRegisteredClient(gatewayId, portableIssuer))
                    .get()
                    .extracting(RegisteredOAuthClient::clientId)
                    .isEqualTo("portable-dcr-winner");
            assertThat(oauthStore.deleteRegisteredClient(gatewayId, portableIssuer))
                    .isTrue();

            String audienceHash = "e".repeat(64);
            String exchangeKeyHash = "f".repeat(64);
            assertThat(oauthStore.tryAcquireExchangeLease(
                            gatewayId, userId, audienceHash, exchangeKeyHash, "portable-exchange-lease", 1000, 1060))
                    .isTrue();
            GatewayOAuthExchangeToken exchanged = new GatewayOAuthExchangeToken(
                    gatewayId, userId, audienceHash, exchangeKeyHash, "portable-exchanged-access", 1300, 1000, 1000);
            assertThat(oauthStore.saveExchangeTokenIfLease(exchanged, "portable-exchange-lease"))
                    .isTrue();
            assertThat(oauthStore.deleteExchangeTokenIfAccessToken(
                            gatewayId, userId, audienceHash, exchangeKeyHash, "stale-exchanged-access"))
                    .isFalse();
            assertThat(oauthStore.findExchangeToken(gatewayId, userId, audienceHash, exchangeKeyHash))
                    .get()
                    .extracting(GatewayOAuthExchangeToken::accessToken)
                    .isEqualTo("portable-exchanged-access");
            assertThat(oauthStore.deleteExchangeTokenIfAccessToken(
                            gatewayId, userId, audienceHash, exchangeKeyHash, "portable-exchanged-access"))
                    .isTrue();
            assertThat(oauthStore.findExchangeToken(gatewayId, userId, audienceHash, exchangeKeyHash))
                    .isEmpty();

            verifyOAuthStateBindingUpgrade(dataSource, expected, migrator, gatewayId, userId, secretCipher, suffix);
            verifyLegacyCoreHistoryBridge(dataSource, migrator, gatewayId, resourceId, suffix, longUri);
        } finally {
            try (Connection connection = dataSource.getConnection()) {
                if (sequence > 0) {
                    try (PreparedStatement deleteEvent =
                            connection.prepareStatement("DELETE FROM clever_notification_event WHERE sequence=?")) {
                        deleteEvent.setLong(1, sequence);
                        deleteEvent.executeUpdate();
                    }
                }
                try (PreparedStatement deleteServer =
                        connection.prepareStatement("DELETE FROM clever_server WHERE id=?")) {
                    deleteServer.setString(1, serverId);
                    deleteServer.executeUpdate();
                }
                try (PreparedStatement deleteGateway =
                        connection.prepareStatement("DELETE FROM clever_gateway WHERE id=?")) {
                    deleteGateway.setString(1, gatewayId);
                    deleteGateway.executeUpdate();
                }
                try (PreparedStatement deleteUser = connection.prepareStatement("DELETE FROM clever_user WHERE id=?")) {
                    deleteUser.setString(1, userId);
                    deleteUser.executeUpdate();
                }
            }
        }
    }

    /**
     * Bridge legacy unscoped core migration history to module history on real
     * PostgreSQL/MySQL while preserving existing Gateway/Resource data.
     * This is history-format compatibility, NOT an older-binary upgrade test.
     */
    private static void verifyLegacyCoreHistoryBridge(
            DataSource ds,
            JdbcSchemaMigrator migrator,
            String gatewayId,
            String resourceId,
            String suffix,
            String originalUri)
            throws Exception {
        try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement()) {
            try (ResultSet legacy = statement.executeQuery(
                    "SELECT COUNT(*) FROM clever_schema_version WHERE version BETWEEN 1 AND 8")) {
                assertThat(legacy.next()).isTrue();
                assertThat(legacy.getInt(1)).isEqualTo(8);
            }
            assertThat(statement.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='core'"
                            + " AND version BETWEEN 1 AND 8"))
                    .isEqualTo(8);
        }

        migrator.migrate();
        migrator.migrate();

        try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement();
                ResultSet bridged = statement.executeQuery("SELECT version,description FROM clever_schema_migration"
                        + " WHERE module_id='core' AND version BETWEEN 1 AND 8 ORDER BY version")) {
            for (int version = 1; version <= 8; version++) {
                assertThat(bridged.next()).isTrue();
                assertThat(bridged.getInt(1)).isEqualTo(version);
                assertThat(bridged.getString(2)).isEqualTo("bridged legacy core migration");
            }
            assertThat(bridged.next()).isFalse();
        }
        try (Connection connection = ds.getConnection();
                PreparedStatement data = connection.prepareStatement("SELECT g.name,r.uri FROM clever_gateway g"
                        + " JOIN clever_resource r ON r.gateway_id=g.id"
                        + " WHERE g.id=? AND r.id=?")) {
            data.setString(1, gatewayId);
            data.setString(2, resourceId);
            try (ResultSet row = data.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("portable-" + suffix);
                assertThat(row.getString(2)).isEqualTo(originalUri);
                assertThat(row.next()).isFalse();
            }
        }
    }

    private static void verifyOAuthStateBindingUpgrade(
            DataSource dataSource,
            StandardDatabaseDialect dialect,
            JdbcSchemaMigrator migrator,
            String gatewayId,
            String userId,
            SecretCipher secretCipher,
            String suffix)
            throws Exception {
        String relaxClient =
                switch (dialect) {
                    case POSTGRESQL, H2 -> "ALTER TABLE clever_oauth_state ALTER COLUMN client_id DROP NOT NULL";
                    case MYSQL -> "ALTER TABLE clever_oauth_state MODIFY COLUMN client_id VARCHAR(4096) NULL";
                };
        String relaxIssuerRequired =
                switch (dialect) {
                    case POSTGRESQL, H2 ->
                        "ALTER TABLE clever_oauth_state "
                                + "ALTER COLUMN authorization_response_iss_required DROP NOT NULL";
                    case MYSQL ->
                        "ALTER TABLE clever_oauth_state "
                                + "MODIFY COLUMN authorization_response_iss_required BOOLEAN NULL";
                };
        String invalidStateHash = StableKeyHash.sha256("invalid-binding-upgrade-" + suffix);
        String validStateHash = StableKeyHash.sha256("valid-binding-upgrade-" + suffix);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(relaxClient);
            statement.execute(relaxIssuerRequired);
            insertOAuthUpgradeState(connection, invalidStateHash, gatewayId, userId, secretCipher, suffix, null, null);
            insertOAuthUpgradeState(
                    connection,
                    validStateHash,
                    gatewayId,
                    userId,
                    secretCipher,
                    suffix,
                    "portable-nullability-client",
                    Boolean.FALSE);
            assertThat(statement.executeUpdate(
                            "DELETE FROM clever_schema_migration WHERE module_id='oauth' AND version=6"))
                    .isEqualTo(1);
        }

        migrator.migrate();

        try (Connection connection = dataSource.getConnection();
                PreparedStatement invalid =
                        connection.prepareStatement("SELECT state_hash FROM clever_oauth_state WHERE state_hash=?");
                PreparedStatement valid =
                        connection.prepareStatement("SELECT client_id,authorization_response_iss_required "
                                + "FROM clever_oauth_state WHERE state_hash=?")) {
            invalid.setString(1, invalidStateHash);
            try (ResultSet rs = invalid.executeQuery()) {
                assertThat(rs.next()).isFalse();
            }
            valid.setString(1, validStateHash);
            try (ResultSet rs = valid.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("client_id")).isEqualTo("portable-nullability-client");
                assertThat(rs.getBoolean("authorization_response_iss_required")).isFalse();
                assertThat(rs.wasNull()).isFalse();
            }
        }

        assertOAuthStateBindingRejectsNull(dataSource, validStateHash, "client_id");
        assertOAuthStateBindingRejectsNull(dataSource, validStateHash, "authorization_response_iss_required");

        try (Connection connection = dataSource.getConnection();
                PreparedStatement delete =
                        connection.prepareStatement("DELETE FROM clever_oauth_state WHERE state_hash=?")) {
            delete.setString(1, validStateHash);
            assertThat(delete.executeUpdate()).isEqualTo(1);
        }
    }

    /** Prove older binaries refuse newer persisted DDL history on real PostgreSQL and MySQL. */
    private static void verifyDatabaseDowngradeIsRejected(DataSource dataSource, JdbcSchemaMigrator migrator)
            throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement insert = connection.prepareStatement("INSERT INTO clever_schema_migration"
                        + "(module_id,version,description,applied_at) VALUES(?,?,?,?)")) {
            insert.setString(1, "core");
            insert.setInt(2, 2000000000);
            insert.setString(3, "future schema preflight acceptance");
            insert.setLong(4, 1L);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
        try {
            assertThatThrownBy(migrator::migrate)
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("module 'core'")
                    .hasMessageContaining("unsupported migration version 2000000000");
        } finally {
            try (Connection connection = dataSource.getConnection();
                    PreparedStatement delete = connection.prepareStatement(
                            "DELETE FROM clever_schema_migration WHERE module_id=? AND version=?")) {
                delete.setString(1, "core");
                delete.setInt(2, 2000000000);
                assertThat(delete.executeUpdate()).isEqualTo(1);
            }
        }
        migrator.migrate();

        // A module present in the persisted database but missing from this binary
        // is also an incompatible downgrade, even if core schema versions are known.
        try (Connection connection = dataSource.getConnection();
                PreparedStatement insert = connection.prepareStatement("INSERT INTO clever_schema_migration"
                        + "(module_id,version,description,applied_at) VALUES(?,?,?,?)")) {
            insert.setString(1, "historical.unloaded.module");
            insert.setInt(2, 1);
            insert.setString(3, "previously installed extension");
            insert.setLong(4, 1L);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
        try {
            assertThatThrownBy(migrator::migrate)
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("unloaded module 'historical.unloaded.module'");
        } finally {
            try (Connection connection = dataSource.getConnection();
                    PreparedStatement delete = connection.prepareStatement(
                            "DELETE FROM clever_schema_migration WHERE module_id=? AND version=?")) {
                delete.setString(1, "historical.unloaded.module");
                delete.setInt(2, 1);
                assertThat(delete.executeUpdate()).isEqualTo(1);
            }
        }
        migrator.migrate();
    }

    /** Exercise the production enabled-admin counting SQL on both real PostgreSQL and MySQL. */
    private static void verifyLastEnabledAdministratorFence(DataSource ds, String suffix) throws Exception {
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord owner = identities.createUser(
                "portable-active-team-admin-" + suffix, null, null, "test-only-password-hash", false, List.of());
        UserRecord standby = identities.createUser(
                "portable-disabled-team-admin-" + suffix, null, null, "test-only-password-hash", false, List.of());
        TeamRecord team = identities.createTeam("portable-disabled-backup-" + suffix, null, owner.id(), List.of());
        identities.addTeamMembers(team.id(), List.of(new MemberSeed(standby.id(), "team_admin")));
        try (Connection connection = ds.getConnection();
                PreparedStatement ps = connection.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
            ps.setString(1, standby.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThatThrownBy(() -> identities.removeTeamMemberPreservingAdmin(team.id(), owner.id()))
                .isInstanceOf(IdentityConflictException.class)
                .hasMessageContaining("last enabled team administrator");
        assertThat(identities.listTeamMembers(team.id())).hasSize(2);
        // A disabled backup can still be removed when the real administrator is preserved.
        assertThat(identities.removeTeamMemberPreservingAdmin(team.id(), standby.id()))
                .isTrue();
        assertThat(identities.listTeamMembers(team.id())).hasSize(1);
    }

    private static void insertOAuthUpgradeState(
            Connection connection,
            String stateHash,
            String gatewayId,
            String userId,
            SecretCipher secretCipher,
            String suffix,
            String clientId,
            Boolean issuerRequired)
            throws Exception {
        try (PreparedStatement insert = connection.prepareStatement(
                """
                INSERT INTO clever_oauth_state
                (state_hash,gateway_id,gateway_version,user_id,client_id,code_verifier_enc,redirect_uri,
                 expected_issuer,authorization_response_iss_required,expires_at,used,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,FALSE,?)
                """)) {
            insert.setString(1, stateHash);
            insert.setString(2, gatewayId);
            insert.setLong(3, 0L);
            insert.setString(4, userId);
            if (clientId == null) insert.setNull(5, java.sql.Types.VARCHAR);
            else insert.setString(5, clientId);
            insert.setString(6, secretCipher.encrypt("portable-nullability-verifier"));
            insert.setString(7, "https://clever.example/oauth/callback");
            insert.setString(8, "https://issuer.example/" + suffix);
            if (issuerRequired == null) insert.setNull(9, java.sql.Types.BOOLEAN);
            else insert.setBoolean(9, issuerRequired);
            insert.setLong(10, 30_000L);
            insert.setLong(11, 1L);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static void assertOAuthStateBindingRejectsNull(DataSource dataSource, String stateHash, String column) {
        assertThatThrownBy(() -> {
                    try (Connection connection = dataSource.getConnection();
                            PreparedStatement update = connection.prepareStatement(
                                    "UPDATE clever_oauth_state SET " + column + "=NULL WHERE state_hash=?")) {
                        update.setString(1, stateHash);
                        update.executeUpdate();
                    }
                })
                .isInstanceOf(SQLException.class);
    }

    private static int appliedMigrationCount(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM clever_schema_version")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static String legacyV1(String base64Key, String plaintext) throws Exception {
        byte[] key = Base64.getDecoder().decode(base64Key);
        byte[] nonce = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] envelope = new byte[nonce.length + encrypted.length];
        System.arraycopy(nonce, 0, envelope, 0, nonce.length);
        System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * A real, randomly named namespace keeps destructive credential/secret
     * rotation DDL away from other tests sharing the disposable CI database.
     * The schema/database is created and removed only with its own generated
     * identifier; no cross-test table is ever dropped or re-fenced.
     */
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
            this.name = "clever_fence_" + UUID.randomUUID().toString().replace("-", "");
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
