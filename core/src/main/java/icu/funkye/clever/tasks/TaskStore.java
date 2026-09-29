package icu.funkye.clever.tasks;

import java.util.Optional;

public interface TaskStore {
    /** Whether this store can safely persist opaque upstream task handles. */
    default boolean available() { return true; }

    TaskBinding create(TaskBinding binding) throws Exception;
    Optional<TaskBinding> get(String id) throws Exception;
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
     * Release the caller-owned poll lease and schedule the next due time.
     * Runtime hints are persisted separately by {@link #updateRuntimeHints}; completing an older lease must not
     * overwrite hints learned by a concurrent explicit tasks/get.
     */
    void completePoll(String id, String owner, Long nextPollAt, long now) throws Exception;

    /** Release a caller-owned lease after a failed upstream poll and delay the next retry. */
    void failPoll(String id, String owner, Long nextPollAt, long now) throws Exception;

    void updateStatusFingerprint(String id, String fingerprint, long now) throws Exception;
}
