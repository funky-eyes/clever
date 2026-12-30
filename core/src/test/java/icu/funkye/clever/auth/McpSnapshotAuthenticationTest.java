package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpSnapshotAuthenticationTest {
    @Test
    void selectionSharesOnlyTheMatchingSignatureAndRestoresItAfterNestedFailure() throws Exception {
        var jwt = new LocalJwtService(Optional.of("snapshot-binding-jwt-test-secret-at-least-32-characters"));
        AuthService auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                failing(ApiTokenStore.class),
                failing(IdentityStore.class),
                new SessionTokenService(failing(SessionTokenStore.class)));
        var count = new java.util.concurrent.atomic.AtomicInteger();
        DataPlaneAuthenticationSnapshot snapshot = (claims, time, configured) -> {
            count.incrementAndGet();
            return Principal.bootstrap();
        };
        long now = Instant.now().getEpochSecond();
        var request = bearer(jwt.issueSessionToken("test-user", null, now, now + 60));
        var verified = auth.authenticateMcpSnapshot(request, snapshot, null).verified();
        Object generation = new Object();
        var router = new Router();
        router.configureMcpHttpSnapshot((req, rejected) -> req == request
                ? Router.McpHttpSelection.forTool(
                        new Router.McpHttpSnapshot(generation, () -> generation), Router.McpMessageKind.OTHER, verified)
                : new Router.McpHttpSelection(null, Router.McpMessageKind.DIRECT_LEGACY));
        assertThat(Router.verifiedMcpCredential(generation)).isNull();
        router.withMcpHttpSnapshot(request, null, () -> {
            assertThat(Router.verifiedMcpCredential(new Object())).isNull();
            var proof = Router.verifiedMcpCredential(generation);
            assertThat(proof).isSameAs(verified);
            assertThat(auth.authenticateMcpSnapshot(request, snapshot, proof).verified())
                    .isSameAs(proof);
            assertThat(count).hasValue(2);
            var changed = bearer("different.invalid.token");
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(changed, snapshot, proof))
                    .isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(() -> router.withMcpHttpSnapshot(changed, null, () -> {
                        assertThat(Router.verifiedMcpCredential(generation)).isNull();
                        throw new IllegalStateException("nested");
                    }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("nested");
            assertThat(Router.verifiedMcpCredential(generation)).isSameAs(proof);
            var inherited = new AtomicBoolean();
            Thread.startVirtualThread(() -> inherited.set(Router.verifiedMcpCredential(generation) != null))
                    .join();
            assertThat(inherited).isFalse();
            return GatewayResponse.empty(204);
        });
        assertThat(Router.verifiedMcpCredential(generation)).isNull();
    }

    @Test
    void verifiedRequestCredentialExpiresEvenWhenSnapshotWouldAcceptIt() throws Exception {
        var jwt = new LocalJwtService(Optional.of("snapshot-expiry-jwt-test-secret-at-least-32-characters"));
        AuthService auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                failing(ApiTokenStore.class),
                failing(IdentityStore.class),
                new SessionTokenService(failing(SessionTokenStore.class)));
        long now = Instant.now().getEpochSecond();
        long expiry = now + 3;
        var request = bearer(jwt.issueSessionToken("test-user", null, now - 1, expiry));
        DataPlaneAuthenticationSnapshot acceptsAnyClaims = (claims, time, configured) -> Principal.bootstrap();
        var verified =
                auth.authenticateMcpSnapshot(request, acceptsAnyClaims, null).verified();
        while (Instant.now().getEpochSecond() < expiry) Thread.sleep(20);
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(request, acceptsAnyClaims, verified))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("expired");
    }

    @Test
    void rechecksHumanApiTokenAgainstLiveStoresAndSessionAgainstSnapshot() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:snapshot_auth_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var identity = new JdbcIdentityStore(ds);
        identity.ensureBuiltInRoles();
        var user = identity.createUser("snapshot-auth-user", null, null, "hash", true, List.of());
        var jwt = new LocalJwtService(Optional.of("snapshot-auth-jwt-test-secret-at-least-32-characters"));
        long now = Instant.now().getEpochSecond();
        String session = jwt.issueSessionToken(user.id(), null, now - 1, now + 600);
        var claims = jwt.verify(session);
        var sessions = new JdbcSessionTokenStore(ds);
        assertThat(sessions.createForUserVersion(
                        new SessionTokenRecord(claims.jti(), user.id(), claims.issuedAt(), claims.expiresAt(), 0),
                        user.version()))
                .isTrue();
        var token = new ApiTokenRecord(
                "api-1", user.id(), "snapshot", Set.of("tools.read"), null, true, now - 1, now + 600, null);
        var tokens = new JdbcApiTokenStore(ds);
        tokens.create(token);
        String api = jwt.issueApiToken(token);
        var loader = new JdbcAuthenticationSnapshotLoader(ds);
        var first = loader.load();
        var unavailable = new AtomicBoolean();
        var liveTokens = controlled(tokens, unavailable);
        AuthService auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                liveTokens,
                identity,
                new SessionTokenService(failing(SessionTokenStore.class)));

        assertThat(auth.authenticateMcpSnapshot(bearer(session), first)
                        .userIdentity()
                        .id())
                .isEqualTo(user.id());
        assertThat(auth.authenticateMcpSnapshot(bearer(api), first).credentialType())
                .isEqualTo(CredentialType.API_TOKEN);
        var apiRequest = bearer(api);
        // Team-scoped LLM callers require a teams claim; use a second token for that contract.
        var llmToken = new ApiTokenRecord(
                "api-llm", user.id(), "llm", Set.of("llm.invoke"), Set.of(), true, now - 1, now + 600, null);
        tokens.create(llmToken);
        var llmSnapshot = loader.load();
        var llmRequest = bearer(jwt.issueApiToken(llmToken));
        var llmCaller = auth.verifyApiCallerSnapshot(llmRequest, () -> llmSnapshot);
        assertThat(llmCaller.current()).isEqualTo(llmToken);
        var cached = auth.authenticateMcpSnapshot(apiRequest, first, null);
        var rechecked = auth.authenticateMcpSnapshot(apiRequest, first, cached.verified());
        assertThat(rechecked.verified()).isSameAs(cached.verified());
        assertThat(rechecked.principal()).isEqualTo(cached.principal());
        var different = auth.authenticateMcpSnapshot(bearer(session), first, cached.verified());
        assertThat(different.principal().credentialType()).isEqualTo(CredentialType.SESSION);
        assertThat(different.verified()).isNotSameAs(cached.verified());
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(bearer(api + ".tampered"), first, cached.verified()))
                .isInstanceOf(AuthenticationException.class);
        unavailable.set(true);
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(apiRequest, first, cached.verified()))
                .isInstanceOf(AuthenticationStoreUnavailableException.class);
        assertThatThrownBy(llmCaller::current).isInstanceOf(AuthenticationStoreUnavailableException.class);
        assertThat(auth.authenticateMcpSnapshot(bearer(session), first).credentialType())
                .isEqualTo(CredentialType.SESSION);
        unavailable.set(false);
        assertThatThrownBy(() -> jwt.requireCurrentLifetime(jwt.verify(api), token.expiresAt()))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("expired");
        var otherAuth = new AuthService(
                CleverConfig.fromSystem(),
                new LocalJwtService(Optional.of("different-snapshot-jwt-secret-at-least-32-characters")),
                failing(ApiTokenStore.class),
                failing(IdentityStore.class),
                new SessionTokenService(failing(SessionTokenStore.class)));
        assertThatThrownBy(() -> otherAuth.authenticateMcpSnapshot(apiRequest, first, cached.verified()))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(bearer(session + ".tampered"), first))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(
                        bearer(WorkloadCredentialService.TOKEN_PREFIX + "id.secret"), first))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Workload");
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(
                        new GatewayRequest(
                                "POST",
                                "/mcp",
                                null,
                                Map.of(
                                        "authorization",
                                        List.of("Bearer " + session),
                                        AuthService.WORKLOAD_AUTHORIZATION_HEADER,
                                        List.of("Bearer delegated")),
                                new byte[0],
                                null),
                        first))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Workload");

        assertThat(sessions.revoke(claims.jti(), user.id(), now)).isTrue();
        assertThat(tokens.revoke(token.jti(), user.id(), false, now)).isTrue();
        assertThat(tokens.revoke(llmToken.jti(), user.id(), false, now)).isTrue();
        assertThatThrownBy(llmCaller::current).isInstanceOf(AuthenticationException.class);
        var revoked = loader.load();
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(bearer(session), revoked))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(bearer(api), revoked))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(apiRequest, revoked, cached.verified()))
                .isInstanceOf(AuthenticationException.class);
        // Human-delegated API tokens are revoked immediately even while the snapshot is unchanged.
        assertThatThrownBy(() -> auth.authenticateMcpSnapshot(bearer(api), first))
                .isInstanceOf(AuthenticationException.class);
        // A previous session view remains bounded by the snapshot provider's age policy.
        assertThat(auth.authenticateMcpSnapshot(bearer(session), first).authenticated())
                .isTrue();
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest(
                "POST", "/mcp", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    private static ApiTokenStore controlled(ApiTokenStore delegate, AtomicBoolean unavailable) {
        return (ApiTokenStore) Proxy.newProxyInstance(
                ApiTokenStore.class.getClassLoader(), new Class<?>[] {ApiTokenStore.class}, (proxy, method, args) -> {
                    if (unavailable.get()) throw new SQLException("test database unavailable");
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    @SuppressWarnings("unchecked")
    private static <T> T failing(Class<T> type) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            throw new AssertionError("Request unexpectedly accessed live " + type.getSimpleName());
        });
    }
}
