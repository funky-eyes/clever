from pathlib import Path

ROOT = Path('.')

def write(path: str, content: str) -> None:
    p = ROOT / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)

# Make logout retry-safe without weakening normal authentication: only an exact, signed, catalog-bound
# session may converge to success after another logout already revoked it.
p = ROOT / 'core/src/main/java/icu/funkye/clever/auth/SessionTokenService.java'
s = p.read_text()
old = '''    public SessionTokenRecord requireActive(LocalJwtService.TokenClaims claims)\n            throws AuthenticationException, Exception {\n        if (claims == null || !"session".equals(claims.tokenUse())) {\n            throw new AuthenticationException("Session bearer token required");\n        }\n        SessionTokenRecord record = store.find(claims.jti())\n                .orElseThrow(() -> new AuthenticationException("Unknown session"));\n        long now = epochSeconds.getAsLong();\n        if (record.revoked() || record.expiresAt() <= now) {\n            throw new AuthenticationException("Session revoked or expired");\n        }\n        if (!record.jti().equals(claims.jti())\n                || !record.userId().equals(claims.subject())\n                || record.issuedAt() != claims.issuedAt()\n                || record.expiresAt() != claims.expiresAt()) {\n            throw new AuthenticationException("Session claims do not match the authoritative catalog");\n        }\n        return record;\n    }\n\n    public void revokeActive(LocalJwtService.TokenClaims claims) throws AuthenticationException, Exception {\n        SessionTokenRecord record = requireActive(claims);\n        long now = epochSeconds.getAsLong();\n        if (!store.revoke(record.jti(), record.userId(), now)) {\n            throw new AuthenticationException("Session already revoked");\n        }\n    }\n'''
new = '''    public SessionTokenRecord requireActive(LocalJwtService.TokenClaims claims)\n            throws AuthenticationException, Exception {\n        SessionTokenRecord record = requireCatalogBinding(claims);\n        long now = epochSeconds.getAsLong();\n        if (record.revoked() || record.expiresAt() <= now) {\n            throw new AuthenticationException("Session revoked or expired");\n        }\n        return record;\n    }\n\n    public void revokeActive(LocalJwtService.TokenClaims claims) throws AuthenticationException, Exception {\n        SessionTokenRecord record = requireActive(claims);\n        long now = epochSeconds.getAsLong();\n        if (!store.revoke(record.jti(), record.userId(), now)) {\n            throw new AuthenticationException("Session already revoked");\n        }\n    }\n\n    /**\n     * Retry-safe logout. A previously revoked exact catalog binding converges to success, while an unknown JTI,\n     * expired token, API token, or claim/catalog mismatch remains unauthorized. A concurrent revoke is re-read\n     * before success so an arbitrary failed CAS can never be mistaken for a completed logout.\n     */\n    public void revokeForLogout(LocalJwtService.TokenClaims claims) throws AuthenticationException, Exception {\n        SessionTokenRecord record = requireCatalogBinding(claims);\n        long now = epochSeconds.getAsLong();\n        if (record.expiresAt() <= now) throw new AuthenticationException("Session expired");\n        if (record.revoked()) return;\n        if (store.revoke(record.jti(), record.userId(), now)) return;\n\n        SessionTokenRecord latest = requireCatalogBinding(claims);\n        if (latest.expiresAt() <= now || !latest.revoked()) {\n            throw new AuthenticationException("Session revocation did not converge");\n        }\n    }\n\n    private SessionTokenRecord requireCatalogBinding(LocalJwtService.TokenClaims claims)\n            throws AuthenticationException, Exception {\n        if (claims == null || !"session".equals(claims.tokenUse())) {\n            throw new AuthenticationException("Session bearer token required");\n        }\n        SessionTokenRecord record = store.find(claims.jti())\n                .orElseThrow(() -> new AuthenticationException("Unknown session"));\n        if (!record.jti().equals(claims.jti())\n                || !record.userId().equals(claims.subject())\n                || record.issuedAt() != claims.issuedAt()\n                || record.expiresAt() != claims.expiresAt()) {\n            throw new AuthenticationException("Session claims do not match the authoritative catalog");\n        }\n        return record;\n    }\n'''
if old not in s:
    raise SystemExit('SessionTokenService active/revoke block changed')
p.write_text(s.replace(old, new, 1))

p = ROOT / 'core/src/main/java/icu/funkye/clever/auth/AuthApi.java'
s = p.read_text()
old = '            sessions.revokeActive(claims);\n'
if old not in s:
    raise SystemExit('AuthApi logout call changed')
p.write_text(s.replace(old, '            sessions.revokeForLogout(claims);\n', 1))

write('core/src/main/java/icu/funkye/clever/auth/SessionTokenCleanupSettings.java', '''package icu.funkye.clever.auth;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Bounded maintenance policy for the durable interactive-session JTI catalog. */
public record SessionTokenCleanupSettings(Duration interval, int batchSize, int maxBatchesPerRun) {
    private static final Duration MIN_INTERVAL = Duration.ofSeconds(1);
    private static final Duration MAX_INTERVAL = Duration.ofDays(1);

    public SessionTokenCleanupSettings {
        Objects.requireNonNull(interval, "interval");
        if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
            throw new IllegalArgumentException("Session cleanup interval must be between 1s and 24h");
        }
        if (batchSize < 1 || batchSize > 10_000) {
            throw new IllegalArgumentException("Session cleanup batch size must be between 1 and 10000");
        }
        if (maxBatchesPerRun < 1 || maxBatchesPerRun > 100) {
            throw new IllegalArgumentException("Session cleanup max batches must be between 1 and 100");
        }
    }

    public static SessionTokenCleanupSettings fromSystem() {
        return from(System.getenv());
    }

    static SessionTokenCleanupSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        int intervalSeconds = integer(env, "CLEVER_SESSION_CLEANUP_INTERVAL_SECONDS", 300);
        int batchSize = integer(env, "CLEVER_SESSION_CLEANUP_BATCH_SIZE", 256);
        int maxBatches = integer(env, "CLEVER_SESSION_CLEANUP_MAX_BATCHES", 8);
        return new SessionTokenCleanupSettings(Duration.ofSeconds(intervalSeconds), batchSize, maxBatches);
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String raw = env.get(name);
        if (raw == null || raw.isBlank()) return fallback;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(name + " must be an integer", e); }
    }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/SessionTokenCleanupService.java', '''package icu.funkye.clever.auth;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Replica-safe, bounded background cleanup for expired interactive-session JTI rows. */
public final class SessionTokenCleanupService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SessionTokenCleanupService.class);

    private final SessionTokenStore store;
    private final SessionTokenCleanupSettings settings;
    private final LongSupplier epochSeconds;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public SessionTokenCleanupService(SessionTokenStore store, SessionTokenCleanupSettings settings) {
        this(store, settings, () -> Instant.now().getEpochSecond());
    }

    SessionTokenCleanupService(SessionTokenStore store, SessionTokenCleanupSettings settings, LongSupplier epochSeconds) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.epochSeconds = Objects.requireNonNull(epochSeconds, "epochSeconds");
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true).name("clever-session-token-cleanup").unstarted(task));
    }

    public void start() {
        if (!started.compareAndSet(false, true)) return;
        long delay = settings.interval().toMillis();
        scheduler.scheduleWithFixedDelay(this::runSafely, delay, delay, TimeUnit.MILLISECONDS);
        LOG.info("Session-token cleanup enabled: interval={}, batchSize={}, maxBatchesPerRun={}",
                settings.interval(), settings.batchSize(), settings.maxBatchesPerRun());
    }

    int runOnce() throws Exception {
        long now = epochSeconds.getAsLong();
        int total = 0;
        for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
            int deleted = store.deleteExpiredBefore(now, settings.batchSize());
            if (deleted < 0 || deleted > settings.batchSize()) {
                throw new IllegalStateException("Session token store returned invalid cleanup count: " + deleted);
            }
            total = Math.addExact(total, deleted);
            if (deleted < settings.batchSize()) break;
        }
        return total;
    }

    private void runSafely() {
        try {
            int deleted = runOnce();
            if (deleted > 0) LOG.info("Deleted {} expired interactive session-token rows", deleted);
        } catch (Exception e) {
            LOG.warn("Session-token cleanup failed; the next scheduled run will retry", e);
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Session-token cleanup worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for the session-token cleanup worker to stop");
        }
    }
}
''')

# Runtime lifecycle follows the existing AppBridge/Audit bounded-maintenance pattern.
p = ROOT / 'core/src/main/java/icu/funkye/clever/CleverApplication.java'
s = p.read_text()
s = s.replace('''import icu.funkye.clever.auth.SessionTokenService;\nimport icu.funkye.clever.auth.SessionTokenStore;\n''', '''import icu.funkye.clever.auth.SessionTokenCleanupService;\nimport icu.funkye.clever.auth.SessionTokenCleanupSettings;\nimport icu.funkye.clever.auth.SessionTokenService;\nimport icu.funkye.clever.auth.SessionTokenStore;\n''', 1)
s = s.replace('''        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));\n''', '''        SessionTokenStore sessionTokenStore = stores.require(SessionTokenStore.class);\n        SessionTokenService sessions = new SessionTokenService(sessionTokenStore);\n        SessionTokenCleanupService sessionTokenCleanup = new SessionTokenCleanupService(\n                sessionTokenStore, SessionTokenCleanupSettings.fromSystem());\n''', 1)
s = s.replace('''            auditRetention.close();\n            appBridgeCleanup.close();\n''', '''            auditRetention.close();\n            sessionTokenCleanup.close();\n            appBridgeCleanup.close();\n''', 1)
s = s.replace('''            auditRetention.start();\n            appBridgeCleanup.start();\n''', '''            auditRetention.start();\n            sessionTokenCleanup.start();\n            appBridgeCleanup.start();\n''', 1)
# The catch block contains a second close sequence.
s = s.replace('''            auditRetention.close();\n            appBridgeCleanup.close();\n''', '''            auditRetention.close();\n            sessionTokenCleanup.close();\n            appBridgeCleanup.close();\n''', 1)
p.write_text(s)

# Explicitly prove replay-safe logout while preserving unknown-session non-enumeration.
p = ROOT / 'core/src/test/java/icu/funkye/clever/auth/AuthApiSessionLogoutTest.java'
s = p.read_text()
needle = '''        assertThat(sessionStore.find(claims.jti())).get().extracting(SessionTokenRecord::revoked).isEqualTo(true);\n        assertThatThrownByAuth(() -> sessions.requireActive(claims));\n'''
replacement = '''        assertThat(sessionStore.find(claims.jti())).get().extracting(SessionTokenRecord::revoked).isEqualTo(true);\n        assertThatThrownByAuth(() -> sessions.requireActive(claims));\n\n        // A client retry after losing the first 204 converges to the same successful logout state.\n        GatewayResponse retry = api.logout(bearerRequest(token));\n        assertThat(retry.status()).isEqualTo(204);\n'''
if needle not in s:
    raise SystemExit('AuthApiSessionLogoutTest success assertions changed')
s = s.replace(needle, replacement, 1)
p.write_text(s)

write('core/src/test/java/icu/funkye/clever/auth/SessionTokenCleanupSettingsTest.java', '''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SessionTokenCleanupSettingsTest {
    @Test
    void defaultsAreBoundedAndOperational() {
        assertThat(SessionTokenCleanupSettings.from(Map.of()))
                .isEqualTo(new SessionTokenCleanupSettings(Duration.ofMinutes(5), 256, 8));
    }

    @Test
    void environmentOverridesAreParsedExactly() {
        SessionTokenCleanupSettings settings = SessionTokenCleanupSettings.from(Map.of(
                "CLEVER_SESSION_CLEANUP_INTERVAL_SECONDS", "30",
                "CLEVER_SESSION_CLEANUP_BATCH_SIZE", "17",
                "CLEVER_SESSION_CLEANUP_MAX_BATCHES", "3"));
        assertThat(settings.interval()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.batchSize()).isEqualTo(17);
        assertThat(settings.maxBatchesPerRun()).isEqualTo(3);
    }

    @Test
    void unsafeBoundsFailFast() {
        assertThatThrownBy(() -> new SessionTokenCleanupSettings(Duration.ZERO, 256, 8))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionTokenCleanupSettings(Duration.ofMinutes(5), 10_001, 8))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SessionTokenCleanupSettings.from(Map.of(
                "CLEVER_SESSION_CLEANUP_MAX_BATCHES", "not-a-number")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
''')

write('core/src/test/java/icu/funkye/clever/auth/SessionTokenCleanupServiceTest.java', '''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SessionTokenCleanupServiceTest {
    @Test
    void runIsBoundedAcrossBatchesAndStopsOnShortBatch() throws Exception {
        CountingStore store = new CountingStore(2, 2, 1, 99);
        try (SessionTokenCleanupService service = new SessionTokenCleanupService(store,
                new SessionTokenCleanupSettings(Duration.ofMinutes(5), 2, 4), () -> 1234L)) {
            assertThat(service.runOnce()).isEqualTo(5);
            assertThat(store.calls).isEqualTo(3);
            assertThat(store.lastNow).isEqualTo(1234L);
            assertThat(store.lastLimit).isEqualTo(2);
        }
    }

    @Test
    void maxBatchesCapsWorkEvenWhenEveryBatchIsFull() throws Exception {
        CountingStore store = new CountingStore(3, 3, 3);
        try (SessionTokenCleanupService service = new SessionTokenCleanupService(store,
                new SessionTokenCleanupSettings(Duration.ofMinutes(5), 3, 2), () -> 10L)) {
            assertThat(service.runOnce()).isEqualTo(6);
            assertThat(store.calls).isEqualTo(2);
        }
    }

    @Test
    void impossibleStoreCountFailsClosed() {
        CountingStore store = new CountingStore(4);
        try (SessionTokenCleanupService service = new SessionTokenCleanupService(store,
                new SessionTokenCleanupSettings(Duration.ofMinutes(5), 3, 1), () -> 10L)) {
            assertThatThrownBy(service::runOnce)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("invalid cleanup count");
        }
    }

    private static final class CountingStore implements SessionTokenStore {
        private final ArrayDeque<Integer> counts = new ArrayDeque<>();
        private int calls;
        private long lastNow;
        private int lastLimit;
        CountingStore(int... values) { for (int value : values) counts.add(value); }
        @Override public void create(SessionTokenRecord record) { throw new UnsupportedOperationException(); }
        @Override public Optional<SessionTokenRecord> find(String jti) { return Optional.empty(); }
        @Override public boolean revoke(String jti, String userId, long revokedAt) { return false; }
        @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
        @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) {
            calls++;
            lastNow = nowEpochSeconds;
            lastLimit = limit;
            return counts.removeFirst();
        }
    }
}
''')

print('implemented retry-safe logout and bounded session-token cleanup lifecycle')
