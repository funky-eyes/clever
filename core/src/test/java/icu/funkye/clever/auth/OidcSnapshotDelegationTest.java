package icu.funkye.clever.auth;

import icu.funkye.clever.llm.LlmMediaAccountRefreshScenario;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OidcSnapshotDelegationTest {
    @Test
    void verifiedMappingUsesOneFreshReadPerCheckEvenWithAFrozenSnapshot() throws Exception {
        var config = LlmMediaAccountRefreshScenario.h2();
        var metrics = new PlatformRuntimeMetrics();
        var peer = new JdbcDataSource();
        peer.setURL(config.databaseUrl());
        peer.setUser(config.databaseUser());
        peer.setPassword(config.databasePassword());
        AuthService.ApiCaller caller;
        try (var backend = new JdbcStorageBackend(config, SecretCipher.fromBase64(Optional.empty()), metrics);
                var c = peer.getConnection();
                var sql = c.createStatement()) {
            var identities = new JdbcIdentityStore(peer);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("delegate", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("inference", "", owner.id(), List.of())
                    .id();
            long now = Instant.now().getEpochSecond();
            var token = new JdbcApiTokenStore(peer)
                    .create(new ApiTokenRecord(
                            "single",
                            owner.id(),
                            "original",
                            Set.of("llm.invoke"),
                            Set.of(team),
                            false,
                            now,
                            now + 3600,
                            null));
            var snapshot = new JdbcAuthenticationSnapshotLoader(peer).load();
            var stores = backend.stores();
            var auth = new AuthService(
                    config,
                    new LocalJwtService(Optional.of("oidc-test-authoritative-store-32-characters")),
                    stores.require(ApiTokenStore.class),
                    stores.require(IdentityStore.class),
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var identity =
                    new OidcAuthenticator.OidcIdentity("https://issuer.example", "subject", null, null, false, null);
            var verified = new OidcAuthenticator.VerifiedIdentity(identity, now + 3600);
            caller = auth.oidcBoundLlmCaller(token.jti(), team, verified, () -> snapshot);
            assertThat(caller.current()).isEqualTo(token);
            assertThat(caller.current()).isEqualTo(token);
            assertThat(metrics.prometheus().lines().toList())
                    .contains(
                            "clever_jdbc_connection_acquires_total{outcome=\"success\"} 2",
                            "clever_jdbc_statements_total{operation=\"select\",outcome=\"success\"} 2");

            var catalog = (JdbcApiTokenStore) stores.require(ApiTokenStore.class);
            assertThatThrownBy(() -> catalog.requireMappedDelegation(token.jti(), "other", token))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("team");
            assertThatThrownBy(() -> catalog.requireMappedDelegation("missing", team, token))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("Unknown API token");
            assertThat(sql.executeUpdate("UPDATE clever_user SET enabled=FALSE"))
                    .isOne();
            assertThatThrownBy(caller::current)
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("Authenticated user is disabled");
            assertThat(sql.executeUpdate("UPDATE clever_user SET enabled=TRUE")).isOne();
            assertThat(caller.current()).isEqualTo(token);
            assertThat(sql.executeUpdate("DELETE FROM clever_user_role WHERE scope_type='TEAM'"))
                    .isPositive();
            assertThatThrownBy(caller::current)
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("API token delegated permissions have been revoked");
            identities.assignRole(owner.id(), "team_admin", RoleCatalog.Scope.TEAM, team);
            assertThat(caller.current()).isEqualTo(token);
            assertThat(sql.executeUpdate("UPDATE clever_api_token SET name='changed'"))
                    .isOne();
            assertThatThrownBy(caller::current)
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("API token changed since the authorization snapshot");
            assertThat(sql.executeUpdate("UPDATE clever_api_token SET suspended=TRUE"))
                    .isOne();
            assertThatThrownBy(caller::current)
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("API token suspended");
            assertThatThrownBy(() -> auth.oidcBoundLlmCaller(token.jti(), "other", verified, () -> snapshot)
                            .current())
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("team");
            assertThatThrownBy(() -> auth.oidcBoundLlmCaller(
                                    token.jti(),
                                    team,
                                    new OidcAuthenticator.VerifiedIdentity(identity, now),
                                    () -> snapshot)
                            .current())
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("OIDC JWT expired");
        }
        assertThatThrownBy(caller::current).isInstanceOf(AuthenticationStoreUnavailableException.class);
    }
}
