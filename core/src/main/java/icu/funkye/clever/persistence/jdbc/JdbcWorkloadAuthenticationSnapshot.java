package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.WorkloadCredentialRecord;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.auth.WorkloadStore;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Workload authentication data read on the caller's authoritative snapshot transaction.
 * Callers must enforce freshness and use one transaction for identity and other authorization data.
 * Raw workload credentials are never retained.
 */
public final class JdbcWorkloadAuthenticationSnapshot {
    private final WorkloadCredentialService authenticator;
    private final Map<String, WorkloadRecord> workloads;
    private final Map<String, WorkloadCredentialRecord> credentials;

    private JdbcWorkloadAuthenticationSnapshot(
            Map<String, WorkloadRecord> workloads, Map<String, WorkloadCredentialRecord> credentials) {
        Map<String, WorkloadRecord> frozenWorkloads = Map.copyOf(workloads);
        Map<String, WorkloadCredentialRecord> frozenCredentials = Map.copyOf(credentials);
        this.workloads = frozenWorkloads;
        this.credentials = frozenCredentials;
        WorkloadStore workloadStore = new WorkloadStore() {
            @Override
            public Optional<WorkloadRecord> get(String id) {
                return Optional.ofNullable(frozenWorkloads.get(id));
            }

            @Override
            public WorkloadRecord create(WorkloadRecord record) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<WorkloadRecord> findByName(String name) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<WorkloadRecord> list(boolean includeDisabled) {
                throw new UnsupportedOperationException();
            }

            @Override
            public WorkloadRecord update(WorkloadRecord record, long expectedVersion) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean delete(String id) {
                throw new UnsupportedOperationException();
            }
        };
        WorkloadCredentialStore credentialStore = new WorkloadCredentialStore() {
            @Override
            public Optional<WorkloadCredentialRecord> find(String id) {
                return Optional.ofNullable(frozenCredentials.get(id));
            }

            @Override
            public WorkloadCredentialRecord create(WorkloadCredentialRecord record) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<WorkloadCredentialRecord> list(String workloadId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean revoke(String id, String workloadId, long revokedAt) {
                throw new UnsupportedOperationException();
            }
        };
        this.authenticator = new WorkloadCredentialService(workloadStore, credentialStore);
    }

    /** Connection and transaction are owned by the composite loader, which must establish snapshot isolation. */
    public static JdbcWorkloadAuthenticationSnapshot load(Connection connection, long nowEpochSecond) throws Exception {
        Map<String, WorkloadRecord> workloads = new LinkedHashMap<>();
        try (var statement = connection.prepareStatement("SELECT * FROM clever_workload WHERE enabled=TRUE");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                WorkloadRecord value = JdbcWorkloadStore.read(rows);
                workloads.put(value.id(), value);
            }
        }
        Map<String, WorkloadCredentialRecord> credentials = new LinkedHashMap<>();
        try (var statement = connection.prepareStatement(
                "SELECT * FROM clever_workload_credential WHERE revoked_at IS NULL AND expires_at>?")) {
            statement.setLong(1, nowEpochSecond);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    WorkloadCredentialRecord value = JdbcWorkloadCredentialStore.read(rows);
                    if (workloads.containsKey(value.workloadId())) credentials.put(value.id(), value);
                }
            }
        }
        return new JdbcWorkloadAuthenticationSnapshot(workloads, credentials);
    }

    public WorkloadRecord authenticate(String credential, long nowEpochSecond) throws AuthenticationException {
        return authenticator.authenticate(credential, nowEpochSecond);
    }

    boolean sameData(JdbcWorkloadAuthenticationSnapshot other) {
        return other != null && workloads.equals(other.workloads) && credentials.equals(other.credentials);
    }
}
