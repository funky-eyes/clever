package icu.funkye.clever.auth;

import java.util.Optional;

/** Durable session JTI catalog. Implementations must be safe across multiple Clever replicas. */
public interface SessionTokenStore {
    void create(SessionTokenRecord record) throws Exception;
    Optional<SessionTokenRecord> find(String jti) throws Exception;
    boolean revoke(String jti, String userId, long revokedAt) throws Exception;
    int revokeAllForUser(String userId, long revokedAt) throws Exception;
    int deleteExpiredBefore(long nowEpochSeconds, int limit) throws Exception;
}
