package icu.funkye.clever.auth;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

import static org.assertj.core.api.Assertions.assertThat;

class AuthApiLoginProtectionTest {
    private static final String PASSWORD = "correct-password-123";
    private static final String JWT_SECRET = "login-test-secret-login-test-secret-1234";

    @Test
    void locksKnownAccountWithoutDisclosingLockAndRecoversAfterExpiry() throws Exception {
        UserRecord user = user("alice", PASSWORD);
        InMemoryLoginProtectionStore protection = new InMemoryLoginProtectionStore();
        AtomicLong now = new AtomicLong(System.currentTimeMillis());
        AuthApi api = api(
                identity(user),
                protection,
                now,
                new LoginProtectionSettings(1, Duration.ofSeconds(1), Duration.ZERO),
                new AtomicLong(),
                ignored -> {});

        GatewayResponse bad = api.login(request("alice", "wrong-password-123"));
        assertThat(bad.status()).isEqualTo(401);
        assertSensitiveNoStore(bad);
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 1_000L);
        // The boolean-only implementation cannot classify a rejection as a confirmed lock.
        assertThat(protection.acceptSuccessDecision(user.id(), now.get()))
                .isEqualTo(LoginProtectionStore.SuccessDecision.REJECTED);

        GatewayResponse lockedCorrect = api.login(request("alice", PASSWORD));
        assertThat(lockedCorrect.status()).isEqualTo(401);
        assertThat(lockedCorrect.body()).isEqualTo(bad.body());
        assertThat(protection.lockedUntil).isEqualTo(now.get() + 1_000L);

        now.addAndGet(1_001L);
        GatewayResponse recovered = api.login(request("alice", PASSWORD));
        assertThat(recovered.status()).isEqualTo(200);
        assertSensitiveNoStore(recovered);
        assertThat(new String(recovered.body(), StandardCharsets.UTF_8)).contains("\"token_use\":\"session\"");
        assertThat(protection.failures).isZero();
        assertThat(protection.lockedUntil).isZero();
    }

    @Test
    void unknownUserHasSameExternalFailureShapeAndDoesNotCreatePersistentState() {
        InMemoryLoginProtectionStore protection = new InMemoryLoginProtectionStore();
        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        AuthApi api = api(
                identity(null),
                protection,
                now,
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                new AtomicLong(),
                ignored -> {});

        GatewayResponse response = api.login(request("missing-user", "wrong-password-123"));
        assertThat(response.status()).isEqualTo(401);
        assertSensitiveNoStore(response);
        assertThat(response.headers()).containsEntry("www-authenticate", "Bearer realm=\"clever\"");
        assertThat(new String(response.body(), StandardCharsets.UTF_8))
                .isEqualTo("{\"detail\":\"Invalid credentials\"}");
        assertThat(protection.recordFailureCalls).isZero();
    }

    @Test
    void basicLoginFailureRetainsBasicChallenge() {
        AuthApi api = api(
                identity(null),
                new InMemoryLoginProtectionStore(),
                new AtomicLong(1_800_000_000_000L),
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                new AtomicLong(),
                ignored -> {});
        String basic = java.util.Base64.getEncoder().encodeToString("missing:wrong".getBytes(StandardCharsets.UTF_8));
        GatewayRequest request = new GatewayRequest(
                "POST", "/auth/login", null, Map.of("authorization", List.of("Basic " + basic)), new byte[0], null);
        GatewayResponse response = api.login(request);
        assertThat(response.status()).isEqualTo(401);
        assertSensitiveNoStore(response);
        assertThat(response.headers().get("www-authenticate")).contains("Basic realm=");
    }

    @Test
    void recordsFailureWithTimeObservedAfterPasswordVerification() {
        UserRecord user = user("alice", PASSWORD);
        InMemoryLoginProtectionStore protection = new InMemoryLoginProtectionStore();
        AtomicLong clockReads = new AtomicLong();
        java.util.function.LongSupplier epoch = () -> clockReads.getAndIncrement() == 0 ? 1_000L : 2_000L;
        AtomicLong nanos = new AtomicLong();
        AuthApi api = new AuthApi(
                identity(user),
                new LocalJwtService(Optional.of(JWT_SECRET)),
                3600,
                protection,
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessionService(),
                epoch,
                nanos::get,
                ignored -> {});

        GatewayResponse response = api.login(request("alice", "wrong-password-123"));
        assertThat(response.status()).isEqualTo(401);
        assertThat(protection.lastRecordFailureNow).isEqualTo(2_000L);
        assertThat(clockReads.get()).isEqualTo(2L);
    }

    @Test
    void enforcesConfiguredFailureFloorWithoutSleepingTheNettyEventLoop() {
        AtomicLong now = new AtomicLong(1_800_000_000_000L);
        AtomicLong nanos = new AtomicLong();
        AtomicLong parked = new AtomicLong();
        LongConsumer park = remaining -> {
            parked.addAndGet(remaining);
            nanos.addAndGet(remaining);
        };
        AuthApi api = api(
                identity(null),
                new InMemoryLoginProtectionStore(),
                now,
                new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ofMillis(250)),
                nanos,
                park);

        GatewayResponse response = api.login(request("missing-user", "wrong-password-123"));
        assertThat(response.status()).isEqualTo(401);
        assertThat(parked.get()).isEqualTo(Duration.ofMillis(250).toNanos());
    }

    private static AuthApi api(
            IdentityStore identities,
            LoginProtectionStore protection,
            AtomicLong now,
            LoginProtectionSettings settings,
            AtomicLong nanos,
            LongConsumer park) {
        return new AuthApi(
                identities,
                new LocalJwtService(Optional.of(JWT_SECRET)),
                3600,
                protection,
                settings,
                sessionService(),
                now::get,
                nanos::get,
                park);
    }

    private static SessionTokenService sessionService() {
        return new SessionTokenService(
                new InMemorySessionTokenStore(), () -> java.time.Instant.now().getEpochSecond());
    }

    private static IdentityStore identity(UserRecord user) {
        return (IdentityStore) Proxy.newProxyInstance(
                IdentityStore.class.getClassLoader(), new Class<?>[] {IdentityStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findUserByLogin")) return Optional.ofNullable(user);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static UserRecord user(String username, String password) {
        char[] chars = password.toCharArray();
        try {
            return new UserRecord("user-1", username, null, null, PasswordHasher.hash(chars), true, false, 1, 1, 0);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    private static GatewayRequest request(String login, String password) {
        String json = "{\"username\":\"" + login + "\",\"password\":\"" + password + "\"}";
        return new GatewayRequest(
                "POST",
                "/auth/login",
                null,
                Map.of("content-type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8),
                null);
    }

    private static void assertSensitiveNoStore(GatewayResponse response) {
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache")
                .containsEntry("content-type", "application/json; charset=utf-8");
    }

    private static final class InMemorySessionTokenStore implements SessionTokenStore {
        private final java.util.Map<String, SessionTokenRecord> records = new java.util.HashMap<>();

        @Override
        public synchronized boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) {
            records.put(record.jti(), record);
            return expectedUserVersion == 0;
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

    private static final class InMemoryLoginProtectionStore implements LoginProtectionStore {
        private int failures;
        private long lockedUntil;
        private int recordFailureCalls;
        private long lastRecordFailureNow = -1L;

        @Override
        public synchronized boolean isLocked(String userId, long nowEpochMillis) {
            return lockedUntil > nowEpochMillis;
        }

        @Override
        public synchronized LoginFailure recordFailure(
                String userId, long nowEpochMillis, int maxFailedAttempts, long lockoutMillis) {
            recordFailureCalls++;
            lastRecordFailureNow = nowEpochMillis;
            if (lockedUntil > nowEpochMillis) return new LoginFailure(failures, lockedUntil);
            if (lockedUntil > 0) failures = 0;
            lockedUntil = 0;
            failures++;
            if (failures >= maxFailedAttempts) lockedUntil = nowEpochMillis + lockoutMillis;
            return new LoginFailure(failures, lockedUntil);
        }

        @Override
        public synchronized boolean acceptSuccess(String userId, long nowEpochMillis) {
            if (lockedUntil > nowEpochMillis) return false;
            failures = 0;
            lockedUntil = 0;
            return true;
        }
    }
}
