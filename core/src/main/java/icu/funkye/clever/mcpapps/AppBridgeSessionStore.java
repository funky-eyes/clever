package icu.funkye.clever.mcpapps;

import java.util.Optional;

public interface AppBridgeSessionStore {
    AppBridgeSession create(AppBridgeSession session) throws Exception;

    /** Resolve ownership, expiry and lifecycle state in one persistence query to avoid a cross-replica check/use race. */
    Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now) throws Exception;

    /**
     * Atomically advance one live session when it is still in {@code expected}. Implementations must include
     * ownership, host-session binding and expiry in the conditional update so concurrent replicas cannot race it.
     */
    boolean transitionLifecycle(String id, String principalSubject, String mcpSessionId,
                                AppBridgeLifecycleState expected, AppBridgeLifecycleState target, long now)
            throws Exception;

    boolean deleteOwned(String id, String principalSubject) throws Exception;

    /** Delete at most {@code limit} immutable sessions whose expiry is not later than {@code now}. */
    int deleteExpired(long now, int limit) throws Exception;
}
