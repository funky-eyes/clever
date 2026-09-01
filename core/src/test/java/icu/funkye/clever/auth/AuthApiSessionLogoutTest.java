package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class AuthApiSessionLogoutTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JWT_SECRET = "logout-test-secret-logout-test-secret-123456";

    @Test
    void successfulLoginRegistersJtiAndLogoutRevokesIt() throws Exception {
        long nowMillis = Instant.now().toEpochMilli();
        AtomicLong now = new AtomicLong(nowMillis);
        MemorySessionStore sessionStore = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(sessionStore, () -> now.get() / 1000L);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthApi api = new AuthApi(identity(user()), jwt, 3600, new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO), sessions,
                now::get, System::nanoTime, ignored -> { });

        GatewayResponse login = api.login(jsonRequest("alice", "correct-password-123"));
        assertThat(login.status()).isEqualTo(200);
        String token = JSON.readTree(login.body()).path("access_token").asText();
        LocalJwtService.TokenClaims claims = jwt.verify(token);
        assertThat(sessionStore.find(claims.jti())).isPresent();
        assertThat(sessions.requireActive(claims).jti()).isEqualTo(claims.jti());

        GatewayResponse logout = api.logout(bearerRequest(token));
        assertThat(logout.status()).isEqualTo(204);
        assertThat(logout.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        assertThat(sessionStore.find(claims.jti())).get().extracting(SessionTokenRecord::revoked).isEqualTo(true);
        assertThatThrownByAuth(() -> sessions.requireActive(claims));
    }

    @Test
    void loginDoesNotReturnBearerWhenCatalogPublicationFails() throws Exception {
        long now = Instant.now().getEpochSecond();
        SessionTokenStore failing = new SessionTokenStore() {
            @Override public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) { throw new IllegalStateException("catalog unavailable"); }
            @Override public Optional<SessionTokenRecord> find(String jti) { return Optional.empty(); }
            @Override public boolean revoke(String jti, String userId, long revokedAt) { return false; }
            @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
            @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
        };
        SessionTokenService sessions = new SessionTokenService(failing, () -> now);
        AuthApi api = new AuthApi(identity(user()), new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                new AllowLoginStore(), new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions, () -> now * 1000L, System::nanoTime, ignored -> { });

        GatewayResponse response = api.login(jsonRequest("alice", "correct-password-123"));
        assertThat(response.status()).isEqualTo(500);
        assertThat(response.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        String body = new String(response.body(), StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("access_token").doesNotContain("Bearer ");
    }

    @Test
    void logoutRejectsApiTokenAndUnknownSessionWithoutLeakingCatalogState() throws Exception {
        long now = Instant.now().getEpochSecond();
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        MemorySessionStore store = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(store, () -> now);
        AuthApi api = new AuthApi(identity(user()), jwt, 3600, new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO), sessions,
                () -> now * 1000L, System::nanoTime, ignored -> { });

        String unregisteredSession = jwt.issueSessionToken("user-1", null, now, now + 3600);
        GatewayResponse unknown = api.logout(bearerRequest(unregisteredSession));
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(new String(unknown.body(), StandardCharsets.UTF_8)).isEqualTo("{\"detail\":\"Invalid session\"}");

        ApiTokenRecord apiRecord = new ApiTokenRecord("api-jti", "user-1", "logout-negative",
                java.util.Set.of("tools.read"), null, false, now, now + 3600, null);
        String apiToken = jwt.issueApiToken(apiRecord);
        GatewayResponse wrongUse = api.logout(bearerRequest(apiToken));
        assertThat(wrongUse.status()).isEqualTo(401);
        assertThat(wrongUse.body()).isEqualTo(unknown.body());
    }

    private static void assertThatThrownByAuth(Throwing action) throws Exception {
        try {
            action.run();
            throw new AssertionError("expected AuthenticationException");
        } catch (AuthenticationException expected) { }
    }

    private static IdentityStore identity(UserRecord user) {
        return (IdentityStore) Proxy.newProxyInstance(IdentityStore.class.getClassLoader(),
                new Class<?>[]{IdentityStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findUserByLogin")) return Optional.ofNullable(user);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static UserRecord user() {
        char[] password = "correct-password-123".toCharArray();
        try {
            return new UserRecord("user-1", "alice", null, null, PasswordHasher.hash(password), true, false, 1, 1, 0);
        } finally { java.util.Arrays.fill(password, '\0'); }
    }

    private static GatewayRequest jsonRequest(String login, String password) {
        String json = "{\"username\":\"" + login + "\",\"password\":\"" + password + "\"}";
        return new GatewayRequest("POST", "/auth/login", null,
                Map.of("content-type", List.of("application/json")), json.getBytes(StandardCharsets.UTF_8), null);
    }

    private static GatewayRequest bearerRequest(String token) {
        return new GatewayRequest("POST", "/auth/logout", null,
                Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    @FunctionalInterface private interface Throwing { void run() throws Exception; }

    private static final class AllowLoginStore implements LoginProtectionStore {
        @Override public boolean isLocked(String userId, long nowEpochMillis) { return false; }
        @Override public LoginFailure recordFailure(String userId, long nowEpochMillis, int maxFailedAttempts, long lockoutMillis) {
            return new LoginFailure(1, 0);
        }
        @Override public boolean acceptSuccess(String userId, long nowEpochMillis) { return true; }
    }

    private static final class MemorySessionStore implements SessionTokenStore {
        private final Map<String, SessionTokenRecord> records = new HashMap<>();
        @Override public synchronized boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) { records.put(record.jti(), record); return expectedUserVersion == 0; }
        @Override public synchronized Optional<SessionTokenRecord> find(String jti) { return Optional.ofNullable(records.get(jti)); }
        @Override public synchronized boolean revoke(String jti, String userId, long revokedAt) {
            SessionTokenRecord current = records.get(jti);
            if (current == null || current.revoked() || !current.userId().equals(userId)) return false;
            records.put(jti, new SessionTokenRecord(jti, userId, current.issuedAt(), current.expiresAt(), revokedAt));
            return true;
        }
        @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
        @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
    }
}
