package icu.funkye.clever.mcpapps;

import java.util.Objects;
import java.util.Optional;

public interface AppBridgeSessionStore {
    AppBridgeSession create(AppBridgeSession session) throws Exception;

    /** Resolve ownership, expiry and lifecycle state in one persistence query to avoid a cross-replica check/use race. */
    Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now)
            throws Exception;

    /**
     * Workload-aware ownership lookup. Legacy/lightweight stores may reuse their existing query and filter the
     * immutable workload binding in-process; production JDBC overrides this to include workload_id in SQL.
     */
    default Optional<AppBridgeSession> findActive(
            String id, String principalSubject, String workloadId, String mcpSessionId, long now) throws Exception {
        return findActive(id, principalSubject, mcpSessionId, now)
                .filter(session -> Objects.equals(session.workloadId(), workloadId));
    }

    /**
     * Atomically advance one live session when it is still in {@code expected}. Implementations must include
     * ownership, host-session binding and expiry in the conditional update so concurrent replicas cannot race it.
     */
    boolean transitionLifecycle(
            String id,
            String principalSubject,
            String mcpSessionId,
            AppBridgeLifecycleState expected,
            AppBridgeLifecycleState target,
            long now)
            throws Exception;

    /**
     * Workload-aware lifecycle CAS. The default preserves source compatibility for test/alternate stores while
     * ensuring a mismatched workload can never reach their legacy transition method.
     */
    default boolean transitionLifecycle(
            String id,
            String principalSubject,
            String workloadId,
            String mcpSessionId,
            AppBridgeLifecycleState expected,
            AppBridgeLifecycleState target,
            long now)
            throws Exception {
        Optional<AppBridgeSession> active = findActive(id, principalSubject, workloadId, mcpSessionId, now);
        if (active.isEmpty() || active.orElseThrow().lifecycleState() != expected) return false;
        return transitionLifecycle(id, principalSubject, mcpSessionId, expected, target, now);
    }

    boolean deleteOwned(String id, String principalSubject) throws Exception;

    /** Delete at most {@code limit} immutable sessions whose expiry is not later than {@code now}. */
    int deleteExpired(long now, int limit) throws Exception;
}
