package icu.funkye.clever.auth;

import java.util.List;
import java.util.Optional;

/** Authoritative workload/agent catalog. Credentials are intentionally stored through a separate capability. */
public interface WorkloadStore {
    WorkloadRecord create(WorkloadRecord record) throws Exception;
    Optional<WorkloadRecord> get(String id) throws Exception;
    Optional<WorkloadRecord> findByName(String name) throws Exception;
    List<WorkloadRecord> list(boolean includeDisabled) throws Exception;
    WorkloadRecord update(WorkloadRecord record, long expectedVersion) throws Exception;
    boolean delete(String id) throws Exception;
}
