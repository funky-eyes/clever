package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionTokenServiceTest {
    private static final String JWT_SECRET = "session-catalog-test-secret-session-catalog-123";

    @Test
    void issuedSessionIsCatalogedAndValidatesExactClaims() throws Exception {
        MemoryStore store = new MemoryStore();
        long base = java.time.Instant.now().getEpochSecond();
        AtomicLong now = new AtomicLong(base);
        SessionTokenService service = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = service.issue(jwt, "user-1", Set.of("team-a"), 0, base, base + 3600);
        LocalJwtService.TokenClaims claims = jwt.verify(issued.token());
        assertThat(store.find(claims.jti())).contains(issued.record());
        assertThat(service.requireActive(claims)).isEqualTo(issued.record());
    }

    @Test
    void missingRevokedExpiredAndMismatchedCatalogEntriesFailClosed() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong now = new AtomicLong(10_000L);
        SessionTokenService service = new SessionTokenService(store, now::get);
        LocalJwtService.TokenClaims claims = new LocalJwtService.TokenClaims(
                "user-1", "jti-1", "session", Set.of(), Set.of(), false, false, 9_000, 11_000);

        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
        store.createForUserVersion(new SessionTokenRecord("jti-1", "other-user", 9_000, 11_000, 0), 0);
        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
        store.records.put("jti-1", new SessionTokenRecord("jti-1", "user-1", 9_000, 11_000, 9_999));
        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
        store.records.put("jti-1", new SessionTokenRecord("jti-1", "user-1", 9_000, 11_000, 0));
        now.set(11_000);
        assertThatThrownBy(() -> service.requireActive(claims)).isInstanceOf(AuthenticationException.class);
    }

    @Test
    void revocationPropagatesImmediatelyAcrossReplicasSharingTheCatalog() throws Exception {
        MemoryStore store = new MemoryStore();
        long base = java.time.Instant.now().getEpochSecond();
        AtomicLong now = new AtomicLong(base);
        SessionTokenService replicaA = new SessionTokenService(store, now::get);
        SessionTokenService replicaB = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = replicaA.issue(jwt, "user-1", Set.of(), 0, base, base + 1_000);
        LocalJwtService.TokenClaims claims = jwt.verify(issued.token());
        assertThat(replicaB.requireActive(claims)).isEqualTo(issued.record());
        replicaB.revokeActive(claims);
        assertThatThrownBy(() -> replicaA.requireActive(claims)).isInstanceOf(AuthenticationException.class);
    }

    @Test
    void issuanceFailsClosedWhenAuthoritativeCatalogWriteFails() {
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
        long base = java.time.Instant.now().getEpochSecond();
        SessionTokenService service = new SessionTokenService(failing, () -> base);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        assertThatThrownBy(() -> service.issue(jwt, "user-1", Set.of(), 0, base, base + 1_000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("catalog unavailable");
    }

    @Test
    void stalePasswordVerifiedUserVersionCannotPublishSession() {
        MemoryStore store = new MemoryStore();
        long base = java.time.Instant.now().getEpochSecond();
        SessionTokenService service = new SessionTokenService(
                new SessionTokenStore() {
                    @Override
                    public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) {
                        return false;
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
                },
                () -> base);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        assertThatThrownBy(() -> service.issue(jwt, "user-1", Set.of(), 7, base, base + 1000))
                .isInstanceOf(AuthenticationException.class);
    }

    @Test
    void revokeAllProvidesPasswordResetFoundation() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong now = new AtomicLong(20_000L);
        SessionTokenService service = new SessionTokenService(store, now::get);
        store.createForUserVersion(new SessionTokenRecord("one", "user-1", 19_000, 21_000, 0), 0);
        store.createForUserVersion(new SessionTokenRecord("two", "user-1", 19_000, 21_000, 0), 0);
        store.createForUserVersion(new SessionTokenRecord("three", "user-2", 19_000, 21_000, 0), 0);
        assertThat(service.revokeAllForUser("user-1")).isEqualTo(2);
        assertThat(store.records.get("one").revokedAt()).isEqualTo(20_000L);
        assertThat(store.records.get("two").revokedAt()).isEqualTo(20_000L);
        assertThat(store.records.get("three").revoked()).isFalse();
    }

    private static final class MemoryStore implements SessionTokenStore {
        private final Map<String, SessionTokenRecord> records = new HashMap<>();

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
        public synchronized int revokeAllForUser(String userId, long revokedAt) {
            int changed = 0;
            for (var entry : new java.util.ArrayList<>(records.entrySet())) {
                SessionTokenRecord current = entry.getValue();
                if (current.userId().equals(userId) && !current.revoked()) {
                    records.put(
                            entry.getKey(),
                            new SessionTokenRecord(
                                    current.jti(),
                                    current.userId(),
                                    current.issuedAt(),
                                    current.expiresAt(),
                                    revokedAt));
                    changed++;
                }
            }
            return changed;
        }

        @Override
        public int deleteExpiredBefore(long nowEpochSeconds, int limit) {
            return 0;
        }
    }
}
