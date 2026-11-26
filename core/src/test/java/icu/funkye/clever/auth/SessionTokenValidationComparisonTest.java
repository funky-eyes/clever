package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionTokenValidationComparisonTest {
    private static final SessionTokenRecord VALID = new SessionTokenRecord("jti", "user", 100, 200, 0);

    @Test
    void serviceAndSharedValidatorAgreeOnEveryPersistedSessionFieldAndErrorPriority() throws Exception {
        var cases = List.of(
                new Case(VALID, claims("jti", "user", 100, 200), 199, null),
                new Case(
                        VALID,
                        claims("other", "user", 100, 200),
                        199,
                        "Session claims do not match the authoritative catalog"),
                new Case(
                        VALID,
                        claims("jti", "other", 100, 200),
                        199,
                        "Session claims do not match the authoritative catalog"),
                new Case(
                        VALID,
                        claims("jti", "user", 101, 200),
                        199,
                        "Session claims do not match the authoritative catalog"),
                new Case(
                        VALID,
                        claims("jti", "user", 100, 201),
                        199,
                        "Session claims do not match the authoritative catalog"),
                new Case(VALID, claims("jti", "user", 100, 200), 200, "Session revoked or expired"),
                new Case(
                        new SessionTokenRecord("jti", "user", 100, 200, 150),
                        claims("jti", "other", 100, 200),
                        199,
                        "Session revoked or expired"));
        for (Case item : cases) {
            var events = new ArrayList<String>();
            SessionTokenStore store = (SessionTokenStore) Proxy.newProxyInstance(
                    SessionTokenStore.class.getClassLoader(),
                    new Class<?>[] {SessionTokenStore.class},
                    (proxy, method, args) -> {
                        if (!method.getName().equals("find")) throw new AssertionError(method.getName());
                        events.add("find");
                        return Optional.of(item.record());
                    });
            var service = new SessionTokenService(store, () -> {
                events.add("clock");
                return item.now();
            });
            if (item.error() == null) {
                assertThat(service.requireActive(item.claims())).isEqualTo(item.record());
                SessionTokenValidation.requireMatchingActive(item.record(), item.claims(), item.now());
            } else {
                assertThatThrownBy(() -> service.requireActive(item.claims()))
                        .isInstanceOf(AuthenticationException.class)
                        .hasMessage(item.error());
                assertThatThrownBy(() ->
                                SessionTokenValidation.requireMatchingActive(item.record(), item.claims(), item.now()))
                        .isInstanceOf(AuthenticationException.class)
                        .hasMessage(item.error());
            }
            assertThat(events).containsExactly("find", "clock");
        }
    }

    @Test
    void invalidTypeUnknownSessionAndDatabaseFailureKeepTheirExistingOrder() throws Exception {
        var events = new ArrayList<String>();
        SessionTokenStore store = (SessionTokenStore) Proxy.newProxyInstance(
                SessionTokenStore.class.getClassLoader(),
                new Class<?>[] {SessionTokenStore.class},
                (proxy, method, args) -> {
                    events.add("find");
                    if ("broken".equals(args[0])) throw new IllegalStateException("store unavailable");
                    return Optional.empty();
                });
        var service = new SessionTokenService(store, () -> {
            events.add("clock");
            return 150;
        });
        assertThatThrownBy(() -> service.requireActive(null))
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("Session bearer token required");
        assertThat(events).isEmpty();
        assertThatThrownBy(() -> service.requireActive(claims("missing", "user", 100, 200)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("Unknown session");
        assertThatThrownBy(() -> service.requireActive(claims("broken", "user", 100, 200)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("store unavailable");
        assertThat(events).containsExactly("find", "find");
    }

    private static LocalJwtService.TokenClaims claims(String jti, String subject, long issuedAt, long expiresAt) {
        return new LocalJwtService.TokenClaims(
                subject, jti, "session", Set.of(), null, false, false, issuedAt, expiresAt);
    }

    private record Case(SessionTokenRecord record, LocalJwtService.TokenClaims claims, long now, String error) {}
}
