package icu.funkye.clever.auth;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class AuthApiSessionLogoutTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "logout-test-secret-logout-test-secret-123456";

    @Test
    void successfulLoginRegistersJtiAndLogoutRevokesIt() throws Exception {
        long nowMillis = Instant.now().toEpochMilli();
        AtomicLong now = new AtomicLong(nowMillis);
        MemorySessionStore sessionStore = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(sessionStore, () -> now.get() / 1000L);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthApi api = new AuthApi(
                identity(user()),
                jwt,
                3600,
                new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions,
                now::get,
                System::nanoTime,
                ignored -> {});

        GatewayResponse login = api.login(jsonRequest("alice", "correct-password-123"));
        assertThat(login.status()).isEqualTo(200);
        String token = JSON.readTree(login.body()).path("access_token").asText();
        LocalJwtService.TokenClaims claims = jwt.verify(token);
        assertThat(sessionStore.find(claims.jti())).isPresent();
        assertThat(sessions.requireActive(claims).jti()).isEqualTo(claims.jti());

        GatewayResponse logout = api.logout(bearerRequest(token));
        assertThat(logout.status()).isEqualTo(204);
        assertThat(logout.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        assertThat(sessionStore.find(claims.jti()))
                .get()
                .extracting(SessionTokenRecord::revoked)
                .isEqualTo(true);
        assertThatThrownByAuth(() -> sessions.requireActive(claims));
    }

    @Test
    void logoutAllRevokesEverySessionForCurrentUserOnly() throws Exception {
        long now = Instant.now().getEpochSecond();
        MemorySessionStore store = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(store, () -> now);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthApi api = new AuthApi(
                identity(user()),
                jwt,
                3600,
                new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions,
                () -> now * 1000L,
                System::nanoTime,
                ignored -> {});

        SessionTokenService.IssuedSession first = sessions.issue(jwt, "user-1", null, 0, now, now + 3600);
        SessionTokenService.IssuedSession second = sessions.issue(jwt, "user-1", null, 0, now, now + 3600);
        SessionTokenService.IssuedSession other = sessions.issue(jwt, "user-2", null, 0, now, now + 3600);

        GatewayResponse response = api.logoutAll(bearerRequest(first.token()));
        assertThat(response.status()).isEqualTo(204);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
        assertThatThrownByAuth(() -> sessions.requireActive(jwt.verify(first.token())));
        assertThatThrownByAuth(() -> sessions.requireActive(jwt.verify(second.token())));
        assertThat(sessions.requireActive(jwt.verify(other.token())).userId()).isEqualTo("user-2");
    }

    @Test
    void sessionInventoryListsOnlyOwnActiveSessionsAndMarksCurrentWithoutBearerMaterial() throws Exception {
        long now = Instant.now().getEpochSecond();
        MemorySessionStore store = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(store, () -> now);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthApi api = new AuthApi(
                identity(user()),
                jwt,
                3600,
                new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions,
                () -> now * 1000L,
                System::nanoTime,
                ignored -> {});

        SessionTokenService.IssuedSession current = sessions.issue(jwt, "user-1", null, 0, now, now + 3600);
        SessionTokenService.IssuedSession second = sessions.issue(jwt, "user-1", null, 0, now, now + 1800);
        SessionTokenService.IssuedSession other = sessions.issue(jwt, "user-2", null, 0, now, now + 3600);

        GatewayResponse response = api.listSessions(bearerRequest(current.token()));
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("count").asInt()).isEqualTo(2);
        assertThat(body.path("sessions")).hasSize(2);
        assertThat(body.path("sessions").findValuesAsString("session_id"))
                .containsExactlyInAnyOrder(
                        current.record().jti(), second.record().jti())
                .doesNotContain(other.record().jti());
        JsonNode currentItem = null;
        for (JsonNode item : body.path("sessions")) {
            if (item.path("session_id").asText().equals(current.record().jti())) currentItem = item;
        }
        assertThat(currentItem).isNotNull();
        assertThat(currentItem.path("current").asBoolean()).isTrue();
        String serialized = new String(response.body(), StandardCharsets.UTF_8);
        assertThat(serialized)
                .doesNotContain(current.token())
                .doesNotContain(second.token())
                .doesNotContain(other.token());
    }

    @Test
    void loginDoesNotReturnBearerWhenCatalogPublicationFails() throws Exception {
        long now = Instant.now().getEpochSecond();
        SessionTokenStore failing = new SessionTokenStore() {
            @Override
            public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) {
                throw new IllegalStateException("catalog unavailable");
            }

            @Override
            public Optional<SessionTokenRecord> find(String jti) {
                return Optional.empty();
            }

            @Override
            public boolean revoke(String jti, String userId, long revokedAt) {
                return false;
            }

            @Override
            public int revokeAllForUser(String userId, long revokedAt) {
                return 0;
            }

            @Override
            public int deleteExpiredBefore(long nowEpochSeconds, int limit) {
                return 0;
            }
        };
        SessionTokenService sessions = new SessionTokenService(failing, () -> now);
        AuthApi api = new AuthApi(
                identity(user()),
                new LocalJwtService(Optional.of(JWT_SECRET)),
                3600,
                new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions,
                () -> now * 1000L,
                System::nanoTime,
                ignored -> {});

        GatewayResponse response = api.login(jsonRequest("alice", "correct-password-123"));
        assertThat(response.status()).isEqualTo(500);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
        String body = new String(response.body(), StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("access_token").doesNotContain("Bearer ");
    }

    @Test
    void sessionManagementRejectsApiTokenAndUnknownSessionWithoutLeakingCatalogState() throws Exception {
        long now = Instant.now().getEpochSecond();
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        MemorySessionStore store = new MemorySessionStore();
        SessionTokenService sessions = new SessionTokenService(store, () -> now);
        AuthApi api = new AuthApi(
                identity(user()),
                jwt,
                3600,
                new AllowLoginStore(),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions,
                () -> now * 1000L,
                System::nanoTime,
                ignored -> {});

        String unregisteredSession = jwt.issueSessionToken("user-1", null, now, now + 3600);
        GatewayResponse unknown = api.logout(bearerRequest(unregisteredSession));
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(new String(unknown.body(), StandardCharsets.UTF_8)).isEqualTo("{\"detail\":\"Invalid session\"}");
        assertThat(api.listSessions(bearerRequest(unregisteredSession)).body()).isEqualTo(unknown.body());

        ApiTokenRecord apiRecord = new ApiTokenRecord(
                "api-jti",
                "user-1",
                "logout-negative",
                java.util.Set.of("tools.read"),
                null,
                false,
                now,
                now + 3600,
                null);
        String apiToken = jwt.issueApiToken(apiRecord);
        GatewayResponse wrongUse = api.logout(bearerRequest(apiToken));
        assertThat(wrongUse.status()).isEqualTo(401);
        assertThat(wrongUse.body()).isEqualTo(unknown.body());
        GatewayResponse logoutAllWrongUse = api.logoutAll(bearerRequest(apiToken));
        assertThat(logoutAllWrongUse.status()).isEqualTo(401);
        assertThat(logoutAllWrongUse.body()).isEqualTo(unknown.body());
        GatewayResponse listWrongUse = api.listSessions(bearerRequest(apiToken));
        assertThat(listWrongUse.status()).isEqualTo(401);
        assertThat(listWrongUse.body()).isEqualTo(unknown.body());
    }

    private static void assertThatThrownByAuth(Throwing action) throws Exception {
        try {
            action.run();
            throw new AssertionError("expected AuthenticationException");
        } catch (AuthenticationException expected) {
        }
    }

    private static IdentityStore identity(UserRecord user) {
        return (IdentityStore) Proxy.newProxyInstance(
                IdentityStore.class.getClassLoader(), new Class<?>[] {IdentityStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findUserByLogin")) return Optional.ofNullable(user);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static UserRecord user() {
        char[] password = "correct-password-123".toCharArray();
        try {
            return new UserRecord("user-1", "alice", null, null, PasswordHasher.hash(password), true, false, 1, 1, 0);
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
    }

    private static GatewayRequest jsonRequest(String login, String password) {
        String json = "{\"username\":\"" + login + "\",\"password\":\"" + password + "\"}";
        return new GatewayRequest(
                "POST",
                "/auth/login",
                null,
                Map.of("content-type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8),
                null);
    }

    private static GatewayRequest bearerRequest(String token) {
        return new GatewayRequest(
                "POST", "/auth/logout", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    @FunctionalInterface
    private interface Throwing {
        void run() throws Exception;
    }

    private static final class AllowLoginStore implements LoginProtectionStore {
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
        public synchronized int revokeAllForUser(String userId, long revokedAt) {
            int revoked = 0;
            for (Map.Entry<String, SessionTokenRecord> entry : records.entrySet()) {
                SessionTokenRecord current = entry.getValue();
                if (!current.userId().equals(userId) || current.revoked()) continue;
                entry.setValue(new SessionTokenRecord(
                        current.jti(), current.userId(), current.issuedAt(), current.expiresAt(), revokedAt));
                revoked++;
            }
            return revoked;
        }

        @Override
        public synchronized List<SessionTokenRecord> listActiveForUser(String userId, long nowEpochSeconds, int limit) {
            return records.values().stream()
                    .filter(record ->
                            record.userId().equals(userId) && !record.revoked() && record.expiresAt() > nowEpochSeconds)
                    .sorted(Comparator.comparingLong(SessionTokenRecord::issuedAt)
                            .reversed()
                            .thenComparing(SessionTokenRecord::jti))
                    .limit(limit)
                    .toList();
        }

        @Override
        public int deleteExpiredBefore(long nowEpochSeconds, int limit) {
            return 0;
        }
    }
}
