package icu.funkye.clever.persistence;

import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;
import icu.funkye.clever.oauth.GatewayOAuthState;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.oauth.RegisteredOAuthClient;
import icu.funkye.clever.oauth.RegisteredOAuthClientMetadata;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcGatewayOAuthStoreTest {
    static void assertSameTokenSuccessorSurvivesLockedDelete(
            DataSource dataSource, SecretCipher cipher, JdbcGatewayOAuthStore staleReader, GatewayOAuthToken token)
            throws Exception {
        GatewayOAuthToken stale =
                staleReader.findToken(token.gatewayId(), token.userId()).orElseThrow();
        var started = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                // Hold a real row lock while publishing a successor with the same bearer but a new issuer.
                try (var update = connection.prepareStatement(
                        "UPDATE clever_oauth_token SET issuer=?,access_token_enc=? WHERE gateway_id=? AND user_id=?")) {
                    update.setString(1, "https://successor.example");
                    update.setString(2, cipher.encrypt(token.accessToken()));
                    update.setString(3, token.gatewayId());
                    update.setString(4, token.userId());
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                var delete = executor.submit(() -> {
                    started.countDown();
                    return staleReader.deleteTokenIfCurrent(stale);
                });
                assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                Thread.sleep(100);
                assertThat(delete.isDone()).isFalse();
                connection.commit();
                assertThat(delete.get(5, java.util.concurrent.TimeUnit.SECONDS)).isFalse();
                GatewayOAuthToken successor =
                        staleReader.findToken(token.gatewayId(), token.userId()).orElseThrow();
                assertThat(successor.accessToken()).isEqualTo(stale.accessToken());
                assertThat(successor.issuer()).isEqualTo("https://successor.example");
                assertThat(successor.storageRevision()).isNotEqualTo(stale.storageRevision());
                assertThat(staleReader.deleteTokenIfCurrent(successor)).isTrue();
            } finally {
                connection.rollback();
            }
        } finally {
            executor.shutdownNow();
        }
        staleReader.saveToken(token);
    }

    @Test
    void endpointBindingUpgradePreservesLegacyEncryptedTokenWithoutTrustingIt() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:oauth_endpoint_binding_upgrade;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var migrator = new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new OAuthJdbcModule()));
        migrator.migrate();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var store = new JdbcGatewayOAuthStore(ds, cipher);
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('legacy-user','legacy-user',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
            s.executeUpdate(
                    "INSERT INTO clever_gateway(id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,add_headers_enc,remove_headers_json,created_at,updated_at,version) "
                            + "VALUES ('legacy-gateway','legacy','https://upstream.example/mcp','STREAMABLEHTTP','oauth',NULL,TRUE,'private',NULL,'legacy-user',NULL,'[]',1,1,0)");
        }
        store.saveToken(new GatewayOAuthToken(
                "legacy-gateway",
                "legacy-user",
                "legacy-access",
                "legacy-refresh",
                "Bearer",
                5000L,
                List.of("read"),
                1000,
                1000));
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.execute("ALTER TABLE clever_oauth_token DROP COLUMN endpoint_binding");
            assertThat(s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='oauth' AND version=7"))
                    .isEqualTo(1);
        }

        migrator.migrate();
        GatewayOAuthToken token =
                store.findToken("legacy-gateway", "legacy-user").orElseThrow();
        assertThat(token.endpointBinding()).isNull();
        assertThat(token.accessToken()).isEqualTo("legacy-access");
        assertThat(token.refreshToken()).isEqualTo("legacy-refresh");
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT access_token_enc,refresh_token_enc FROM clever_oauth_token")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).startsWith("v2:").doesNotContain("legacy-access");
            assertThat(rs.getString(2)).startsWith("v2:").doesNotContain("legacy-refresh");
        }
    }

    @Test
    void authorizationCodeStateAndTokensAreDurableEncryptedAndSingleUse() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:gateway_oauth;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new OAuthJdbcModule())).migrate();
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcGatewayOAuthStore store = new JdbcGatewayOAuthStore(
                ds, cipher, java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC));
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('user-1','user-1',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
            s.executeUpdate(
                    "INSERT INTO clever_gateway(id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,add_headers_enc,remove_headers_json,created_at,updated_at,version) "
                            + "VALUES ('gateway-1','gateway','https://upstream.example/mcp','STREAMABLEHTTP','oauth',NULL,TRUE,'private',NULL,'user-1',NULL,'[]',1,1,0)");
        }

        assertThat(store.available()).isTrue();
        GatewayOAuthState state = new GatewayOAuthState(
                "a".repeat(64),
                "gateway-1",
                0,
                "user-1",
                "client-1",
                "pkce-verifier-secret",
                "https://clever.example/oauth/callback",
                "https://issuer.example",
                true,
                2_000,
                1_000);
        store.createState(state);

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT code_verifier_enc,used,expected_issuer,authorization_response_iss_required FROM clever_oauth_state")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("code_verifier_enc")).startsWith("v2:").doesNotContain("pkce-verifier-secret");
            assertThat(rs.getBoolean("used")).isFalse();
            assertThat(rs.getString("expected_issuer")).isEqualTo("https://issuer.example");
            assertThat(rs.getBoolean("authorization_response_iss_required")).isTrue();
        }

        assertThat(store.consumeState(state.stateHash(), 1_500))
                .get()
                .extracting(GatewayOAuthState::codeVerifier)
                .isEqualTo("pkce-verifier-secret");
        assertThat(store.consumeState(state.stateHash(), 1_500)).isEmpty();

        GatewayOAuthToken first = new GatewayOAuthToken(
                "gateway-1",
                "user-1",
                "https://issuer.example",
                "access-secret-1",
                "refresh-secret-1",
                "Bearer",
                5_000L,
                List.of("read", "write"),
                1_100,
                1_100,
                "a".repeat(64));
        store.saveToken(first);
        assertThat(store.findToken("gateway-1", "user-1"))
                .get()
                .usingRecursiveComparison()
                .ignoringFields("storageRevision")
                .isEqualTo(first);

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT issuer,access_token_enc,refresh_token_enc,endpoint_binding FROM clever_oauth_token WHERE gateway_id='gateway-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("issuer")).isEqualTo("https://issuer.example");
            assertThat(rs.getString("endpoint_binding")).isEqualTo("a".repeat(64));
            assertThat(rs.getString("access_token_enc")).startsWith("v2:").doesNotContain("access-secret-1");
            assertThat(rs.getString("refresh_token_enc")).startsWith("v2:").doesNotContain("refresh-secret-1");
        }

        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "lease-1", 1_200, 1_500))
                .isTrue();
        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "lease-2", 1_201, 1_600))
                .isFalse();
        GatewayOAuthToken refreshed = new GatewayOAuthToken(
                "gateway-1",
                "user-1",
                "https://issuer.example",
                "access-secret-2",
                "refresh-secret-2",
                "Bearer",
                9_000L,
                List.of("read"),
                first.createdAt(),
                1_200,
                "b".repeat(64));
        assertThat(store.saveRefreshedToken(refreshed, "wrong-owner")).isFalse();
        assertThat(store.saveRefreshedToken(refreshed, "lease-1")).isTrue();
        assertThat(store.findToken("gateway-1", "user-1"))
                .get()
                .usingRecursiveComparison()
                .ignoringFields("storageRevision")
                .isEqualTo(refreshed);
        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "lease-3", 1_300, 1_700))
                .isTrue();
        store.releaseRefreshLease("gateway-1", "user-1", "wrong-owner");
        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "lease-4", 1_301, 1_800))
                .isFalse();
        store.releaseRefreshLease("gateway-1", "user-1", "lease-3");
        // A delayed 401 for the pre-refresh credential must not remove the newly refreshed token.
        assertThat(store.deleteTokenIfAccessToken("gateway-1", "user-1", "access-secret-1"))
                .isFalse();
        assertThat(store.findToken("gateway-1", "user-1"))
                .get()
                .extracting(GatewayOAuthToken::accessToken)
                .isEqualTo("access-secret-2");
        assertThat(store.deleteTokenIfAccessToken("gateway-1", "user-1", "access-secret-2"))
                .isTrue();
        assertThat(store.findToken("gateway-1", "user-1")).isEmpty();
        store.saveToken(refreshed);

        // A different store instance publishes an identical plaintext credential in the same second.
        // The old request must not delete it, even when every externally visible token field is unchanged.
        GatewayOAuthToken oldRevision = store.findToken("gateway-1", "user-1").orElseThrow();
        JdbcGatewayOAuthStore peer = new JdbcGatewayOAuthStore(ds, cipher);
        peer.saveToken(refreshed);
        GatewayOAuthToken revisionSuccessor =
                peer.findToken("gateway-1", "user-1").orElseThrow();
        assertThat(revisionSuccessor.storageRevision()).isNotEqualTo(oldRevision.storageRevision());
        assertThat(store.deleteTokenIfCurrent(oldRevision)).isFalse();
        assertThat(store.deleteTokenIfCurrent(refreshed)).isFalse();
        assertThat(store.findToken("gateway-1", "user-1")).isPresent();
        assertThat(peer.deleteTokenIfCurrent(revisionSuccessor)).isTrue();
        store.saveToken(refreshed);
        assertSameTokenSuccessorSurvivesLockedDelete(ds, cipher, store, refreshed);

        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "expired-refresh", 1_800, 1_900))
                .isTrue();
        GatewayOAuthToken expiredRefresh = new GatewayOAuthToken(
                "gateway-1",
                "user-1",
                "https://issuer.example",
                "expired-refresh-must-not-win",
                "expired-refresh-secret",
                "Bearer",
                12_000L,
                List.of("read"),
                refreshed.createdAt(),
                1_900);
        assertThat(store.saveRefreshedToken(expiredRefresh, "expired-refresh")).isFalse();
        assertThat(store.deleteTokenIfRefreshLease("gateway-1", "user-1", "expired-refresh", 1_900))
                .isFalse();
        assertThat(store.findToken("gateway-1", "user-1"))
                .get()
                .extracting(GatewayOAuthToken::accessToken)
                .isEqualTo("access-secret-2");
        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "refresh-winner", 1_900, 2_000))
                .isTrue();
        GatewayOAuthToken refreshWinner = new GatewayOAuthToken(
                "gateway-1",
                "user-1",
                "https://issuer.example",
                "refresh-winner-access",
                "refresh-winner-secret",
                "Bearer",
                13_000L,
                List.of("read"),
                refreshed.createdAt(),
                1_901);
        assertThat(store.saveRefreshedToken(refreshWinner, "refresh-winner")).isTrue();
        assertThat(store.findToken("gateway-1", "user-1"))
                .get()
                .extracting(GatewayOAuthToken::accessToken)
                .isEqualTo("refresh-winner-access");
        store.saveToken(refreshed);

        // Two independently valid authorization attempts can complete out of order. Starting the successor must
        // revoke the predecessor's commit capability even after the predecessor state has already been consumed.
        GatewayOAuthState staleCallbackState = new GatewayOAuthState(
                "c".repeat(64),
                "gateway-1",
                0,
                "user-1",
                "client-1",
                "stale-callback-verifier",
                "https://clever.example/oauth/callback",
                4_000,
                2_000);
        store.createState(staleCallbackState);
        assertThat(store.consumeState(staleCallbackState.stateHash(), 2_100)).isPresent();
        assertThat(store.tryAcquireRefreshLease("gateway-1", "user-1", "stale-refresh", 2_100, 2_500))
                .isTrue();
        GatewayOAuthState successorState = new GatewayOAuthState(
                "d".repeat(64),
                "gateway-1",
                0,
                "user-1",
                "client-1",
                "successor-verifier",
                "https://clever.example/oauth/callback",
                4_100,
                2_101);
        store.createState(successorState);
        GatewayOAuthToken staleCallback = new GatewayOAuthToken(
                "gateway-1",
                "user-1",
                "https://issuer.example",
                "must-not-win",
                "stale-refresh-token",
                "Bearer",
                10_000L,
                List.of("read"),
                2_000,
                2_102);
        assertThat(store.saveAuthorizedToken(staleCallback, staleCallbackState.stateHash()))
                .isFalse();
        assertThat(store.findToken("gateway-1", "user-1"))
                .get()
                .extracting(GatewayOAuthToken::accessToken)
                .isEqualTo("access-secret-2");
        assertThat(store.consumeState(successorState.stateHash(), 2_102)).isPresent();
        GatewayOAuthToken reauthorized = new GatewayOAuthToken(
                "gateway-1",
                "user-1",
                "https://issuer.example",
                "reauthorized-access",
                "reauthorized-refresh",
                "Bearer",
                11_000L,
                List.of("read", "write"),
                2_000,
                2_103);
        assertThat(store.saveAuthorizedToken(reauthorized, successorState.stateHash()))
                .isTrue();
        assertThat(store.saveRefreshedToken(refreshed, "stale-refresh")).isFalse();
        assertThat(store.findToken("gateway-1", "user-1"))
                .get()
                .extracting(GatewayOAuthToken::accessToken)
                .isEqualTo("reauthorized-access");
        assertThat(store.saveAuthorizedToken(reauthorized, successorState.stateHash()))
                .isFalse();
        assertThat(store.deleteToken("gateway-1", "user-1")).isTrue();
        assertThat(store.findToken("gateway-1", "user-1")).isEmpty();

        store.createState(new GatewayOAuthState(
                "b".repeat(64),
                "gateway-1",
                0,
                "user-1",
                "client-1",
                "expired-verifier",
                "https://clever.example/oauth/callback",
                100,
                50));
        assertThat(store.deleteExpiredStates(101)).isGreaterThanOrEqualTo(1);

        RegisteredOAuthClient registered = new RegisteredOAuthClient(
                "gateway-1",
                "https://issuer.example",
                "dcr-client",
                "dcr-secret",
                List.of("https://clever.example/oauth/callback"),
                List.of("authorization_code"),
                List.of("code"),
                List.of("mcp:read"),
                "client_secret_basic",
                "https://issuer.example/register/dcr-client",
                "registration-secret",
                null,
                200,
                200);
        store.saveRegisteredClient(registered);
        assertThat(store.findRegisteredClient("gateway-1", "https://issuer.example"))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(registered);
        RegisteredOAuthClientMetadata metadata = RegisteredOAuthClientMetadata.from(registered);
        assertThat(store.listRegisteredClients()).containsExactly(metadata);
        assertThat(store.listRegisteredClients("gateway-1")).containsExactly(metadata);
        assertThat(store.listRegisteredClients("missing-gateway")).isEmpty();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT client_secret_enc,registration_access_token_enc FROM clever_oauth_registered_client")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("client_secret_enc")).startsWith("v2:").doesNotContain("dcr-secret");
            assertThat(rs.getString("registration_access_token_enc"))
                    .startsWith("v2:")
                    .doesNotContain("registration-secret");
        }
        // Management metadata queries must not even decrypt DCR credentials. Corrupting the ciphertext proves
        // that listing remains independent from the secret-bearing runtime lookup path.
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE clever_oauth_registered_client SET client_secret_enc='invalid-ciphertext',"
                    + "registration_access_token_enc='invalid-ciphertext'");
        }
        assertThat(store.listRegisteredClients()).containsExactly(metadata);
        assertThat(store.listRegisteredClients("gateway-1")).containsExactly(metadata);
        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-1", 200, 260))
                .isTrue();
        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-2", 201, 261))
                .isFalse();
        store.releaseRegistrationLease("gateway-1", "https://issuer.example", "wrong-owner");
        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-3", 202, 262))
                .isFalse();
        // Expiry itself is a fencing event. A paused owner must not publish merely because no peer has taken over yet.
        RegisteredOAuthClient expiredOwner = new RegisteredOAuthClient(
                "gateway-1",
                "https://issuer.example",
                "dcr-expired-owner",
                "dcr-expired-secret",
                registered.redirectUris(),
                registered.grantTypes(),
                registered.responseTypes(),
                registered.scopes(),
                registered.tokenEndpointAuthMethod(),
                null,
                null,
                null,
                registered.createdAt(),
                260);
        assertThat(store.saveRegisteredClientIfRegistrationLease(expiredOwner, "dcr-lease-1"))
                .isFalse();
        assertThat(store.listRegisteredClients("gateway-1"))
                .singleElement()
                .extracting(RegisteredOAuthClientMetadata::clientId)
                .isEqualTo("dcr-client");
        // Lease takeover independently fences the slow former owner from publishing a stale DCR result.
        assertThat(store.tryAcquireRegistrationLease("gateway-1", "https://issuer.example", "dcr-lease-2", 261, 321))
                .isTrue();
        assertThat(store.saveRegisteredClientIfRegistrationLease(registered, "dcr-lease-1"))
                .isFalse();
        RegisteredOAuthClient successor = new RegisteredOAuthClient(
                "gateway-1",
                "https://issuer.example",
                "dcr-client-2",
                "dcr-secret-2",
                registered.redirectUris(),
                registered.grantTypes(),
                registered.responseTypes(),
                registered.scopes(),
                registered.tokenEndpointAuthMethod(),
                null,
                null,
                null,
                registered.createdAt(),
                261);
        assertThat(store.saveRegisteredClientIfRegistrationLease(successor, "dcr-lease-2"))
                .isTrue();
        assertThat(store.findRegisteredClient("gateway-1", "https://issuer.example"))
                .get()
                .extracting(RegisteredOAuthClient::clientId)
                .isEqualTo("dcr-client-2");
        assertThat(store.deleteRegisteredClient("gateway-1", "https://issuer.example"))
                .isTrue();

        String audienceHash = "c".repeat(64);
        String exchangeKeyHash = "d".repeat(64);
        assertThat(store.supportsTokenExchangeCache()).isTrue();
        assertThat(store.tryAcquireExchangeLease(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-lease-1", 300, 360))
                .isTrue();
        assertThat(store.tryAcquireExchangeLease(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-lease-2", 301, 361))
                .isFalse();
        GatewayOAuthExchangeToken firstExchange = new GatewayOAuthExchangeToken(
                "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-secret-1", 600, 300, 300);
        assertThat(store.saveExchangeTokenIfLease(firstExchange, "wrong-owner")).isFalse();
        // Expired owner is fenced after another replica takes over the lease.
        assertThat(store.tryAcquireExchangeLease(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-lease-2", 361, 421))
                .isTrue();
        assertThat(store.saveExchangeTokenIfLease(firstExchange, "exchange-lease-1"))
                .isFalse();
        GatewayOAuthExchangeToken successorExchange = new GatewayOAuthExchangeToken(
                "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-secret-2", 700, 361, 361);
        assertThat(store.saveExchangeTokenIfLease(successorExchange, "exchange-lease-2"))
                .isTrue();
        assertThat(store.findExchangeToken("gateway-1", "user-1", audienceHash, exchangeKeyHash))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(successorExchange);
        assertThat(store.deleteExchangeTokenIfAccessToken(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-secret-1"))
                .isFalse();
        assertThat(store.findExchangeToken("gateway-1", "user-1", audienceHash, exchangeKeyHash))
                .get()
                .extracting(GatewayOAuthExchangeToken::accessToken)
                .isEqualTo("exchange-secret-2");
        assertThat(store.deleteExchangeTokenIfAccessToken(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-secret-2"))
                .isTrue();
        assertThat(store.findExchangeToken("gateway-1", "user-1", audienceHash, exchangeKeyHash))
                .isEmpty();
        assertThat(store.tryAcquireExchangeLease(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-restore", 362, 422))
                .isTrue();
        assertThat(store.saveExchangeTokenIfLease(successorExchange, "exchange-restore"))
                .isTrue();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT access_token_enc FROM clever_oauth_exchange_token")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("access_token_enc")).startsWith("v2:").doesNotContain("exchange-secret-2");
        }
        // Rotate a live row without first deleting it. A stale response must not invalidate
        // the new credential, and the consumed lease must never authorize another save.
        var rotationPeer = new JdbcGatewayOAuthStore(
                ds, cipher, java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC));
        assertThat(rotationPeer.tryAcquireExchangeLease(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-rotate", 365, 425))
                .isTrue();
        var rotated = new GatewayOAuthExchangeToken(
                "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-secret-3", 800, 361, 365);
        assertThat(rotationPeer.saveExchangeTokenIfLease(rotated, "exchange-rotate"))
                .isTrue();
        assertThat(store.saveExchangeTokenIfLease(successorExchange, "exchange-rotate"))
                .isFalse();
        assertThat(store.deleteExchangeTokenIfAccessToken(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, successorExchange.accessToken()))
                .isFalse();
        assertThat(store.findExchangeToken("gateway-1", "user-1", audienceHash, exchangeKeyHash))
                .contains(rotated);
        assertThat(store.tryAcquireExchangeLease(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-lease-3", 370, 430))
                .isTrue();
        assertThat(store.deleteExchangeTokens("gateway-1", "user-1", audienceHash))
                .isEqualTo(1);
        assertThat(store.saveExchangeTokenIfLease(successorExchange, "exchange-lease-3"))
                .isFalse();
        assertThat(store.findExchangeToken("gateway-1", "user-1", audienceHash, exchangeKeyHash))
                .isEmpty();

        assertThat(store.tryAcquireExchangeLease(
                        "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-lease-4", 380, 440))
                .isTrue();
        GatewayOAuthExchangeToken expiringExchange = new GatewayOAuthExchangeToken(
                "gateway-1", "user-1", audienceHash, exchangeKeyHash, "exchange-expiring", 400, 380, 380);
        assertThat(store.saveExchangeTokenIfLease(expiringExchange, "exchange-lease-4"))
                .isTrue();
        assertThat(store.deleteExpiredExchangeTokens(401)).isGreaterThanOrEqualTo(1);
        assertThat(store.findExchangeToken("gateway-1", "user-1", audienceHash, exchangeKeyHash))
                .isEmpty();

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='oauth' AND version IN (1,2,3,4,5)")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(5);
        }
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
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
