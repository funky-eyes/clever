package icu.funkye.clever.auth;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class AuthApiSessionRevokeTest {
    private static final String JWT_SECRET = "revoke-test-secret-revoke-test-secret-123456";

    @Test
    void revokesOnlyOwnedTargetAndDoesNotRevealForeignOrUnknownSessionIds() throws Exception {
        long now = Instant.now().getEpochSecond();
        MemorySessionStore store = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(store, () -> now);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthApi api = api(jwt, sessions, now);

        SessionTokenService.IssuedSession current = sessions.issue(jwt, "user-1", null, 0, now, now + 3600);
        SessionTokenService.IssuedSession target = sessions.issue(jwt, "user-1", null, 0, now, now + 3600);
        SessionTokenService.IssuedSession foreign = sessions.issue(jwt, "user-2", null, 0, now, now + 3600);

        GatewayResponse revoked =
                api.revokeSession(deleteRequest(current.token(), target.record().jti()));
        assertThat(revoked.status()).isEqualTo(204);
        assertThatThrownByAuth(() -> sessions.requireActive(jwt.verify(target.token())));
        assertThat(sessions.requireActive(jwt.verify(current.token())).jti())
                .isEqualTo(current.record().jti());

        GatewayResponse foreignAttempt = api.revokeSession(
                deleteRequest(current.token(), foreign.record().jti()));
        GatewayResponse unknownAttempt = api.revokeSession(deleteRequest(current.token(), "unknown-session-id"));
        assertThat(foreignAttempt.status()).isEqualTo(204);
        assertThat(unknownAttempt.status()).isEqualTo(204);
        assertThat(foreignAttempt.body()).isEqualTo(unknownAttempt.body());
        assertThat(sessions.requireActive(jwt.verify(foreign.token())).jti())
                .isEqualTo(foreign.record().jti());
    }

    @Test
    void currentSessionMayRevokeItselfButApiTokenCannotManageSessions() throws Exception {
        long now = Instant.now().getEpochSecond();
        MemorySessionStore store = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(store, () -> now);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthApi api = api(jwt, sessions, now);
        SessionTokenService.IssuedSession current = sessions.issue(jwt, "user-1", null, 0, now, now + 3600);

        ApiTokenRecord apiRecord = new ApiTokenRecord(
                "api-jti",
                "user-1",
                "session-management-negative",
                java.util.Set.of("tools.read"),
                null,
                false,
                now,
                now + 3600,
                null);
        String apiToken = jwt.issueApiToken(apiRecord);
        GatewayResponse wrongUse =
                api.revokeSession(deleteRequest(apiToken, current.record().jti()));
        assertThat(wrongUse.status()).isEqualTo(401);
        assertThat(sessions.requireActive(jwt.verify(current.token())).jti())
                .isEqualTo(current.record().jti());

        GatewayResponse self = api.revokeSession(
                deleteRequest(current.token(), current.record().jti()));
        assertThat(self.status()).isEqualTo(204);
        assertThatThrownByAuth(() -> sessions.requireActive(jwt.verify(current.token())));
    }

    private static AuthApi api(LocalJwtService jwt, SessionTokenService sessions, long now) {
        IdentityStore identities = (IdentityStore) Proxy.newProxyInstance(
                IdentityStore.class.getClassLoader(), new Class<?>[] {IdentityStore.class}, (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
        LoginProtectionStore login = new LoginProtectionStore() {
            @Override
            public boolean isLocked(String userId, long nowEpochMillis) {
                return false;
            }

            @Override
            public LoginFailure recordFailure(
                    String userId, long nowEpochMillis, int maxFailedAttempts, long lockoutMillis) {
                return new LoginFailure(1, 0);
            }

            @Override
            public boolean acceptSuccess(String userId, long nowEpochMillis) {
                return true;
            }
        };
        return new AuthApi(
                identities,
                jwt,
                3600,
                login,
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions,
                () -> now * 1000L,
                System::nanoTime,
                ignored -> {});
    }

    private static GatewayRequest deleteRequest(String token, String sessionId) {
        return new GatewayRequest(
                "DELETE",
                "/auth/sessions/" + sessionId,
                null,
                Map.of("authorization", List.of("Bearer " + token)),
                new byte[0],
                null,
                Map.of("sessionId", sessionId));
    }

    private static void assertThatThrownByAuth(Throwing action) throws Exception {
        try {
            action.run();
            throw new AssertionError("expected AuthenticationException");
        } catch (AuthenticationException expected) {
        }
    }

    @FunctionalInterface
    private interface Throwing {
        void run() throws Exception;
    }

    private static final class MemorySessionStore implements SessionTokenStore {
        private final Map<String, SessionTokenRecord> records = new HashMap<>();

        @Override
        public synchronized boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) {
            if (expectedUserVersion != 0) return false;
            records.put(record.jti(), record);
            return true;
        }

        @Override
        public synchronized Optional<SessionTokenRecord> find(String jti) {
            return Optional.ofNullable(records.get(jti));
        }

        @Override
        public synchronized boolean revoke(String jti, String userId, long revokedAt) {
            SessionTokenRecord current = records.get(jti);
            if (current == null || current.revoked() || !current.userId().equals(userId)) return false;
            records.put(jti, new SessionTokenRecord(jti, userId, current.issuedAt(), current.expiresAt(), revokedAt));
            return true;
        }

        @Override
        public int revokeAllForUser(String userId, long revokedAt) {
            return 0;
        }

        @Override
        public int deleteExpiredBefore(long nowEpochSeconds, int limit) {
            return 0;
        }
    }
}
