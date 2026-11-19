package icu.funkye.clever.auth;

import java.util.List;
import java.util.Optional;

/** Durable workload credential catalog. Secret material is stored only as a one-way hash. */
public interface WorkloadCredentialStore {
    WorkloadCredentialRecord create(WorkloadCredentialRecord record) throws Exception;

    Optional<WorkloadCredentialRecord> find(String id) throws Exception;

    List<WorkloadCredentialRecord> list(String workloadId) throws Exception;

    boolean revoke(String id, String workloadId, long revokedAt) throws Exception;
}
