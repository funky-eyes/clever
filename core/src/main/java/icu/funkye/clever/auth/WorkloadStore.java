package icu.funkye.clever.auth;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Authoritative workload/agent catalog. Credentials are intentionally stored through a separate capability. */
public interface WorkloadStore {
    WorkloadRecord create(WorkloadRecord record) throws Exception;

    Optional<WorkloadRecord> get(String id) throws Exception;

    Optional<WorkloadRecord> findByName(String name) throws Exception;

    List<WorkloadRecord> list(boolean includeDisabled) throws Exception;

    WorkloadRecord update(WorkloadRecord record, long expectedVersion) throws Exception;

    boolean delete(String id) throws Exception;

    /**
     * Validates explicit Virtual Server references against the storage backend's authoritative catalog.
     * Null means unrestricted and needs no enumeration. Non-JDBC/testing stores may keep the default no-op.
     */
    default void validateServerScope(Set<String> serverIds) throws Exception {}

    /**
     * Returns whether any workload has an explicit allowlist entry for this Virtual Server.
     * Unrestricted workloads do not count as explicit references: their policy intentionally follows the live catalog.
     */
    default boolean referencesServer(String serverId) throws Exception {
        if (serverId == null || serverId.isBlank()) return false;
        for (WorkloadRecord workload : list(true)) {
            if (workload.serverIds() != null && workload.serverIds().contains(serverId)) return true;
        }
        return false;
    }
}
