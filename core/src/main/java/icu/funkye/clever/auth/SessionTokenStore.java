package icu.funkye.clever.auth;

import java.util.List;
import java.util.Optional;

/** Durable session JTI catalog. Implementations must be safe across multiple Clever replicas. */
public interface SessionTokenStore {
    /**
     * Publishes a session only while the user's current durable version still equals the password-verified version.
     * Implementations must serialize this check and insert against password mutation for the same user.
     */
    boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) throws Exception;

    Optional<SessionTokenRecord> find(String jti) throws Exception;

    boolean revoke(String jti, String userId, long revokedAt) throws Exception;

    int revokeAllForUser(String userId, long revokedAt) throws Exception;

    /** Lists active sessions for one user without ever returning raw bearer material. */
    default List<SessionTokenRecord> listActiveForUser(String userId, long nowEpochSeconds, int limit)
            throws Exception {
        throw new UnsupportedOperationException("active session listing is not supported by this store");
    }

    int deleteExpiredBefore(long nowEpochSeconds, int limit) throws Exception;
}
