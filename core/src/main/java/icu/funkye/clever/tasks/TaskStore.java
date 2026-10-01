package icu.funkye.clever.tasks;

import java.time.Instant;
import java.util.Optional;

public interface TaskStore {
    /** Whether this store can safely persist opaque upstream task handles. */
    default boolean available() { return true; }

    TaskBinding create(TaskBinding binding) throws Exception;

    /**
     * Persist a task together with the upstream Task lastUpdatedAt version when the provider supplies one.
     * Providers without ordered runtime snapshots may keep the default behavior.
     */
    default TaskBinding create(TaskBinding binding, Long upstreamUpdatedAt) throws Exception {
        return create(binding);
    }

    default TaskBinding create(TaskBinding binding, Instant upstreamUpdatedAt) throws Exception {
        return create(binding, upstreamUpdatedAt == null ? null : upstreamUpdatedAt.toEpochMilli());
    }

    Optional<TaskBinding> get(String id) throws Exception;

    /**
     * Delete one Task only when its finite TTL is expired and no poll lease is still active.
     * Returns false when the row is missing, not expired, or protected by a live lease.
     */
    default boolean deleteExpiredIfUnleased(String id, long now) throws Exception {
        TaskBinding binding = get(id).orElse(null);
        if (binding == null || binding.expiresAt() == null || binding.expiresAt() > now) return false;
        if (binding.pollLeaseOwner() != null
                && (binding.pollLeaseUntil() == null || binding.pollLeaseUntil() >= now)) {
            return false;
        }
        return delete(id);
    }

    /**
     * Return whether a durable Task notification carrying {@code upstreamUpdatedAt} is older than the provider
     * runtime version currently persisted for this Task.
     */
    default boolean runtimeObservationIsStale(String id, long upstreamUpdatedAt) throws Exception {
        return false;
    }

    default boolean runtimeObservationIsStale(String id, Instant upstreamUpdatedAt) throws Exception {
        return runtimeObservationIsStale(id, upstreamUpdatedAt.toEpochMilli());
    }

    /**
     * Advance only the durable upstream Task version watermark, without mutating runtime hints or poll scheduling.
     * This lets an explicit tasks/get observed during an active poll fence an older in-flight poll response.
     */
    default boolean advanceRuntimeVersionIfNewer(
            String id, Instant upstreamUpdatedAt, boolean observedTerminal, long now) throws Exception {
        return !runtimeObservationIsStale(id, upstreamUpdatedAt);
    }

    boolean delete(String id) throws Exception;

    /**
     * Delete at most {@code limit} task bindings whose finite TTL has elapsed.
     * Implementations must leave unlimited tasks ({@code expiresAt == null}) untouched.
     */
    default int deleteExpired(long now, int limit) throws Exception { return 0; }

    /** Claim an in-flight poll lease only when the task is due. Expired leases can be stolen by another replica. */
    boolean acquirePollLease(String id, String owner, long leaseUntil, long now) throws Exception;

    /**
     * Persist mutable upstream runtime hints learned from a tasks/get response.
     * Implementations should also make a newly observed shorter polling cadence eligible no later than the
     * currently scheduled deadline; a stale in-flight poll completion must not push that deadline back out.
     */
    void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) throws Exception;

    /**
     * Apply a Task runtime snapshot only when it is not older than the latest upstream lastUpdatedAt already stored.
     * When {@code leaseOwner} is null the update is accepted only if no background poll lease is active; a non-null
     * owner must match the active lease. This serializes subscription polling against explicit tasks/get refreshes.
     */
    default boolean updateRuntimeHintsIfNewer(
            String id,
            long upstreamUpdatedAt,
            Long expiresAt,
            Long pollIntervalMs,
            long now,
            String leaseOwner) throws Exception {
        updateRuntimeHints(id, expiresAt, pollIntervalMs, now);
        return true;
    }

    default boolean updateRuntimeHintsIfNewer(
            String id,
            Instant upstreamUpdatedAt,
            Long expiresAt,
            Long pollIntervalMs,
            long now,
            String leaseOwner) throws Exception {
        return updateRuntimeHintsIfNewer(
                id, upstreamUpdatedAt.toEpochMilli(), expiresAt, pollIntervalMs, now, leaseOwner);
    }

    /**
     * Release the caller-owned poll lease and schedule the next due time.
     * Runtime hints are persisted separately by {@link #updateRuntimeHints}; completing an older lease must not
     * overwrite hints learned by a concurrent explicit tasks/get.
     */
    void completePoll(String id, String owner, Long nextPollAt, long now) throws Exception;

    /** Release a caller-owned lease after a failed upstream poll and delay the next retry. */
    void failPoll(String id, String owner, Long nextPollAt, long now) throws Exception;

    void updateStatusFingerprint(String id, String fingerprint, long now) throws Exception;

    /**
     * Update the observed Task fingerprint only while the caller still owns the poll lease.
     * The default preserves non-JDBC stores that do not implement durable lease fencing.
     */
    default boolean updateStatusFingerprint(
            String id, String owner, String fingerprint, long now) throws Exception {
        updateStatusFingerprint(id, fingerprint, now);
        return true;
    }

    /**
     * Update the fingerprint only if the poll owner is live and the durable upstream version still equals the
     * observation that produced this fingerprint.
     */
    default boolean updateStatusFingerprint(
            String id,
            String owner,
            Instant expectedUpstreamUpdatedAt,
            String fingerprint,
            long now) throws Exception {
        return updateStatusFingerprint(id, owner, fingerprint, now);
    }
}
