package icu.funkye.clever.auth;

import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/** Authoritative session issuance, validation, and revocation over the durable JTI catalog. */
public final class SessionTokenService {
    private static final Logger LOG = LoggerFactory.getLogger(SessionTokenService.class);
    private static final int PRUNE_BATCH = 256;

    private final SessionTokenStore store;
    private final LongSupplier epochSeconds;

    public SessionTokenService(SessionTokenStore store) {
        this(store, () -> Instant.now().getEpochSecond());
    }

    SessionTokenService(SessionTokenStore store, LongSupplier epochSeconds) {
        this.store = Objects.requireNonNull(store, "store");
        this.epochSeconds = Objects.requireNonNull(epochSeconds, "epochSeconds");
    }

    boolean sharesDataSource(JdbcServerStore server) {
        return server.sharesDataSource(store);
    }

    /**
     * Sign first, then publish the exact signed JTI only while the password-verified user version is still current.
     * The JWT is returned only after that fenced catalog write commits.
     */
    public IssuedSession issue(
            LocalJwtService jwt,
            String subject,
            Set<String> narrowedTeams,
            long expectedUserVersion,
            long issuedAt,
            long expiresAt)
            throws Exception {
        if (expectedUserVersion < 0) throw new IllegalArgumentException("expectedUserVersion must be non-negative");
        String token = jwt.issueSessionToken(subject, narrowedTeams, issuedAt, expiresAt);
        LocalJwtService.TokenClaims claims = jwt.verify(token);
        if (!"session".equals(claims.tokenUse())
                || !subject.equals(claims.subject())
                || claims.issuedAt() != issuedAt
                || claims.expiresAt() != expiresAt) {
            throw new IllegalStateException("locally issued session JWT did not round-trip exactly");
        }
        SessionTokenRecord record =
                new SessionTokenRecord(claims.jti(), claims.subject(), claims.issuedAt(), claims.expiresAt(), 0);
        if (!store.createForUserVersion(record, expectedUserVersion)) {
            throw new AuthenticationException("Credential changed during session issuance");
        }
        try {
            store.deleteExpiredBefore(epochSeconds.getAsLong(), PRUNE_BATCH);
        } catch (Exception e) {
            LOG.warn(
                    "Session-token expiry cleanup failed after issuance; causeType={}",
                    e.getClass().getName());
        }
        return new IssuedSession(token, record);
    }

    public SessionTokenRecord requireActive(LocalJwtService.TokenClaims claims)
            throws AuthenticationException, Exception {
        if (claims == null || !"session".equals(claims.tokenUse())) {
            throw new AuthenticationException("Session bearer token required");
        }
        SessionTokenRecord record =
                store.find(claims.jti()).orElseThrow(() -> new AuthenticationException("Unknown session"));
        long now = epochSeconds.getAsLong();
        if (record.revoked() || record.expiresAt() <= now) {
            throw new AuthenticationException("Session revoked or expired");
        }
        if (!record.jti().equals(claims.jti())
                || !record.userId().equals(claims.subject())
                || record.issuedAt() != claims.issuedAt()
                || record.expiresAt() != claims.expiresAt()) {
            throw new AuthenticationException("Session claims do not match the authoritative catalog");
        }
        return record;
    }

    public void revokeActive(LocalJwtService.TokenClaims claims) throws AuthenticationException, Exception {
        SessionTokenRecord record = requireActive(claims);
        long now = epochSeconds.getAsLong();
        if (!store.revoke(record.jti(), record.userId(), now)) {
            throw new AuthenticationException("Session already revoked");
        }
    }

    public boolean revokeForUser(String jti, String userId) throws Exception {
        if (jti == null || jti.isBlank()) throw new IllegalArgumentException("session id is required");
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        return store.revoke(jti, userId, epochSeconds.getAsLong());
    }

    public int revokeAllForUser(String userId) throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        return store.revokeAllForUser(userId, epochSeconds.getAsLong());
    }

    public List<SessionTokenRecord> listActiveForUser(String userId, int limit) throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        if (limit < 1 || limit > 1_000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        return List.copyOf(store.listActiveForUser(userId, epochSeconds.getAsLong(), limit));
    }

    public record IssuedSession(String token, SessionTokenRecord record) {
        public IssuedSession {
            Objects.requireNonNull(token, "token");
            Objects.requireNonNull(record, "record");
        }
    }
}
