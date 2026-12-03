package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiTokenValidationComparisonTest {
    @Test
    void signedRealAuthPathAgreesWithSharedRecordCheckBeforeIdentityLookup() throws Exception {
        long now = Instant.now().getEpochSecond();
        ApiTokenRecord signed = record("user", Set.of("tools.create"), Set.of("t1"), false, now - 10, now + 1000, null);
        var jwt = new LocalJwtService(Optional.of("api-shared-policy-test-secret-at-least-32-characters"));
        String token = jwt.issueApiToken(signed);
        var claims = jwt.verify(token);
        List<ApiTokenRecord> records = List.of(
                record(
                        "other",
                        signed.permissions(),
                        signed.teams(),
                        false,
                        signed.issuedAt(),
                        signed.expiresAt(),
                        null),
                record(
                        "user",
                        Set.of("tools.read"),
                        signed.teams(),
                        false,
                        signed.issuedAt(),
                        signed.expiresAt(),
                        null),
                record("user", signed.permissions(), Set.of(), false, signed.issuedAt(), signed.expiresAt(), null),
                record("user", signed.permissions(), null, false, signed.issuedAt(), signed.expiresAt(), null),
                record("user", signed.permissions(), signed.teams(), true, signed.issuedAt(), signed.expiresAt(), null),
                record(
                        "user",
                        signed.permissions(),
                        signed.teams(),
                        false,
                        signed.issuedAt() - 1,
                        signed.expiresAt(),
                        null),
                record(
                        "user",
                        signed.permissions(),
                        signed.teams(),
                        false,
                        signed.issuedAt(),
                        signed.expiresAt() + 1,
                        null),
                record("user", signed.permissions(), signed.teams(), false, signed.issuedAt(), signed.expiresAt(), now),
                record("user", signed.permissions(), signed.teams(), false, signed.issuedAt(), now, null));
        for (ApiTokenRecord stored : records) {
            var events = new ArrayList<String>();
            ApiTokenStore tokens = tokenStore(events, stored, false);
            IdentityStore identities =
                    identityStore(events, owner(Set.of("t1"), Map.of("t1", Set.of("tools.create")), false), false);
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, unusedSessions());
            String expected = stored.revoked() || stored.expiresAt() <= now
                    ? "API token revoked or expired"
                    : "API token claims do not match the authoritative catalog";
            assertThatThrownBy(() -> ApiTokenValidation.requireMatchingActive(stored, claims, now))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage(expected);
            assertThatThrownBy(() -> auth.authenticate(bearer(token)))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage(expected);
            assertThat(events).containsExactly("token");
        }
    }

    @Test
    void apiCallerRechecksTheCurrentSnapshotAndHumanDelegation() throws Exception {
        long now = Instant.now().getEpochSecond();
        var record = record("user", Set.of("llm.invoke"), Set.of("t1"), false, now - 1, now + 1000, null);
        var jwt = new LocalJwtService(Optional.of("api-shared-policy-test-secret-at-least-32-characters"));
        var events = new ArrayList<String>();
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                tokenStore(events, record, false),
                identityStore(events, owner(Set.of("t1"), Map.of("t1", Set.of("llm.invoke")), false), false),
                unusedSessions());
        var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        DataPlaneAuthenticationSnapshot snapshot = new DataPlaneAuthenticationSnapshot() {
            @Override
            public Principal authenticate(LocalJwtService.TokenClaims claims, long current, boolean configured)
                    throws AuthenticationException {
                ApiTokenValidation.requireMatchingActive(record, claims, current);
                if (!active.get()) throw new AuthenticationException("revoked");
                return owner(Set.of("t1"), Map.of("t1", Set.of("llm.invoke")), false);
            }

            @Override
            public ApiTokenRecord apiToken(LocalJwtService.TokenClaims claims, long current, boolean configured)
                    throws AuthenticationException {
                authenticate(claims, current, configured);
                return record;
            }
        };
        var caller = LlmOidcCallers.disabled().verify(bearer(jwt.issueApiToken(record)), auth, () -> snapshot);
        assertThat(events).containsExactly("token", "identity");
        events.clear();
        assertThat(caller.current()).isEqualTo(record);
        assertThat(events).containsExactly("token", "identity");
        events.clear();
        active.set(false);
        assertThatThrownBy(caller::current)
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("revoked");
        assertThat(events).isEmpty();
    }

    @Test
    void realAuthRetainsLookupOrderAndMapsStoreFailures() throws Exception {
        long now = Instant.now().getEpochSecond();
        var record = record("user", Set.of("tools.create"), Set.of("t1"), false, now - 1, now + 1000, null);
        var jwt = new LocalJwtService(Optional.of("api-shared-policy-test-secret-at-least-32-characters"));
        String token = jwt.issueApiToken(record);
        var events = new ArrayList<String>();
        Principal owner = owner(Set.of("t1"), Map.of("t1", Set.of("tools.create")), false);
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                tokenStore(events, record, false),
                identityStore(events, owner, false),
                unusedSessions());
        assertThat(auth.authenticate(bearer(token)).teams()).containsExactly("t1");
        assertThat(events).containsExactly("token", "identity");
        events.clear();
        var missingStore = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                tokenStore(events, record, true),
                identityStore(events, owner, false),
                unusedSessions());
        assertThatThrownBy(() -> missingStore.authenticate(bearer(token)))
                .isInstanceOf(AuthenticationStoreUnavailableException.class)
                .hasMessage("API token catalog unavailable");
        assertThat(events).containsExactly("token");
        events.clear();
        var missingIdentity = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                tokenStore(events, record, false),
                identityStore(events, owner, true),
                unusedSessions());
        assertThatThrownBy(() -> missingIdentity.authenticate(bearer(token)))
                .isInstanceOf(AuthenticationStoreUnavailableException.class)
                .hasMessage("API token identity authorization unavailable");
        assertThat(events).containsExactly("token", "identity");
    }

    @Test
    void delegationPreservesBootstrapAndTeamIntersectionSemantics() throws Exception {
        var bootstrap = record("bootstrap", Set.of("*"), null, true, 10, 100, null);
        ApiTokenValidation.requireBootstrapDelegation(bootstrap, true);
        assertThatThrownBy(() -> ApiTokenValidation.requireBootstrapDelegation(bootstrap, false))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("no longer authorized");
        assertThatThrownBy(() -> ApiTokenValidation.requireBootstrapDelegation(
                        record("bootstrap", Set.of(), Set.of(), false, 10, 100, null), true))
                .isInstanceOf(AuthenticationException.class);
        var multi = record("user", Set.of("tools.create"), Set.of("t1", "t2"), false, 10, 100, null);
        Principal oneMissing = owner(Set.of("t1"), Map.of("t1", Set.of("tools.create")), false);
        assertThatThrownBy(() -> ApiTokenValidation.requireHumanDelegation(multi, oneMissing))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("membership has been revoked");
        Principal noSharedPermission =
                owner(Set.of("t1", "t2"), Map.of("t1", Set.of("tools.create"), "t2", Set.of("tools.read")), false);
        assertThatThrownBy(() -> ApiTokenValidation.requireHumanDelegation(multi, noSharedPermission))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("permissions have been revoked");
        Principal both =
                owner(Set.of("t1", "t2"), Map.of("t1", Set.of("tools.create"), "t2", Set.of("tools.create")), false);
        ApiTokenValidation.requireHumanDelegation(multi, both);
        assertThatThrownBy(() -> ApiTokenValidation.requireHumanDelegation(
                        record("user", Set.of("tools.create"), Set.of(), false, 10, 100, null), both))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("permissions have been revoked");
        assertThatThrownBy(() -> ApiTokenValidation.requireHumanDelegation(
                        record("user", Set.of(), null, false, 10, 100, null), both))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("requires administrator");
    }

    private static ApiTokenRecord record(
            String subject,
            Set<String> permissions,
            Set<String> teams,
            boolean admin,
            long issued,
            long expires,
            Long revoked) {
        return new ApiTokenRecord("jti", subject, "name", permissions, teams, admin, issued, expires, revoked);
    }

    private static Principal owner(Set<String> teams, Map<String, Set<String>> scoped, boolean admin) {
        return new Principal("user", CredentialType.SESSION, Set.of(), scoped, teams, admin);
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest(
                "POST", "/mcp", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    private static ApiTokenStore tokenStore(List<String> events, ApiTokenRecord record, boolean fails) {
        return (ApiTokenStore) Proxy.newProxyInstance(
                ApiTokenStore.class.getClassLoader(), new Class<?>[] {ApiTokenStore.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("find")) throw new AssertionError(method.getName());
                    events.add("token");
                    if (fails) throw new IllegalStateException("offline");
                    return Optional.of(record);
                });
    }

    private static IdentityStore identityStore(List<String> events, Principal owner, boolean fails) {
        return (IdentityStore) Proxy.newProxyInstance(
                IdentityStore.class.getClassLoader(), new Class<?>[] {IdentityStore.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("resolveSessionPrincipal")) throw new AssertionError(method.getName());
                    events.add("identity");
                    if (fails) throw new IllegalStateException("offline");
                    return owner;
                });
    }

    private static SessionTokenService unusedSessions() {
        SessionTokenStore store = (SessionTokenStore) Proxy.newProxyInstance(
                SessionTokenStore.class.getClassLoader(),
                new Class<?>[] {SessionTokenStore.class},
                (proxy, method, args) -> {
                    throw new AssertionError(method.getName());
                });
        return new SessionTokenService(store);
    }
}
