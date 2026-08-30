package icu.funkye.clever.mcpapps;

import java.util.Optional;

public interface AppBridgeSessionStore {
    AppBridgeSession create(AppBridgeSession session) throws Exception;

    /** Resolve ownership and expiry in the persistence query to avoid a cross-replica check/use race. */
    Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now) throws Exception;

    boolean deleteOwned(String id, String principalSubject) throws Exception;

    /** Delete at most {@code limit} immutable sessions whose expiry is not later than {@code now}. */
    int deleteExpired(long now, int limit) throws Exception;
}
