package icu.funkye.clever.auth;

import icu.funkye.clever.llm.LlmMediaAccountRefreshScenario;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OidcSnapshotDelegationTest {
    @Test
    void memoryBindingsRecheckThePublishedDelegateWithoutOpeningConnections() throws Exception {
        var config = LlmMediaAccountRefreshScenario.h2();
        var jwt = new LocalJwtService(Optional.of("oidc-test-authoritative-store-32-characters"));
        var published = new AtomicReference<DataPlaneAuthenticationSnapshot>();
        AuthService auth;
        ApiTokenRecord token;
        String team;
        DataPlaneAuthenticationSnapshot revoked;
        try (var backend = new JdbcStorageBackend(config, SecretCipher.fromBase64(Optional.empty()))) {
            var peer = new JdbcDataSource();
            peer.setURL(config.databaseUrl());
            peer.setUser(config.databaseUser());
            peer.setPassword(config.databasePassword());
            var identities = new JdbcIdentityStore(peer);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("delegate", null, null, "hash", false, List.of());
            team = identities.createTeam("inference", "", owner.id(), List.of()).id();
            long now = Instant.now().getEpochSecond();
            token = new JdbcApiTokenStore(peer)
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
            var loader = new JdbcAuthenticationSnapshotLoader(peer);
            published.set(loader.load());
            try (var c = peer.getConnection();
                    var sql = c.createStatement()) {
                assertThat(sql.executeUpdate("DELETE FROM clever_user_role WHERE scope_type='TEAM'"))
                        .isPositive();
            }
            revoked = loader.load();
            var stores = backend.stores();
            auth = new AuthService(
                    config,
                    jwt,
                    stores.require(ApiTokenStore.class),
                    stores.require(IdentityStore.class),
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
        }

        // The authority can still publish a newer generation while the request-side pool is closed.
        try (var issuer = new LlmOidcTagFixture()) {
            var policy = issuer.policy(config, team, token.jti());
            var claims = JsonMapper.builder()
                    .build()
                    .createObjectNode()
                    .put("department", "analytics")
                    .put("partner_region", "west");
            var direct = bearer(issuer.sign("", "direct", claims));
            var mapped = bearer(issuer.sign("/partner", "mapped", claims));
            var local = bearer(jwt.issueApiToken(token));
            var directCaller = policy.verifyForMemoryUsage(direct, auth, published::get);
            assertThat(directCaller.identity().current()).isEqualTo(token);
            var mappedCaller = policy.verifyForMemoryUsage(mapped, auth, published::get);
            assertThat(mappedCaller.identity().current()).isEqualTo(token);
            assertThat(mappedCaller.tags().forCaller(team, token.jti())).containsEntry("region", "west");
            var localCaller = policy.verifyForMemoryUsage(local, auth, published::get);
            assertThat(localCaller.identity().current()).isEqualTo(token);
            for (var request : List.of(direct, mapped, local)) {
                assertThatThrownBy(() -> policy.verifyForUsage(request, auth, published::get)
                                .identity()
                                .current())
                        .isInstanceOf(AuthenticationStoreUnavailableException.class);
                assertThatThrownBy(() -> policy.verifyForMemoryUsage(request, auth, null)
                                .identity()
                                .current())
                        .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            }
            var wrongTeam = bearer(issuer.sign("/partner", "other-team", claims));
            assertThatThrownBy(() -> policy.verifyForMemoryUsage(wrongTeam, auth, published::get))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("team");
            var blocked = bearer(issuer.sign("/partner", "blocked", claims));
            assertThatThrownBy(() -> policy.verifyForMemoryUsage(blocked, auth, published::get))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("not enabled");

            for (var caller : List.of(directCaller, mappedCaller, localCaller)) {
                published.set(null);
                assertThatThrownBy(caller.identity()::current)
                        .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                published.set((ignored, now, bootstrap) -> null);
                assertThatThrownBy(caller.identity()::current)
                        .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                published.set(revoked);
                assertThatThrownBy(caller.identity()::current)
                        .isInstanceOf(AuthenticationException.class)
                        .hasMessage("API token delegated permissions have been revoked");
            }
            assertThatThrownBy(() -> policy.verifyForMemoryUsage(mapped, auth, published::get))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("API token delegated permissions have been revoked");
        }
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest(
                "GET", "/v1/models", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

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
