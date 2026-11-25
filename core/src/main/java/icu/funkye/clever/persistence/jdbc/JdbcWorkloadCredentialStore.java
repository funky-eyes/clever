package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.WorkloadCredentialRecord;
import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StableKeyHash;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** JDBC workload credentials; plaintext bearer secrets are never persisted. */
public final class JdbcWorkloadCredentialStore implements WorkloadCredentialStore {
    private final DataSource dataSource;

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    public JdbcWorkloadCredentialStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Version-fenced issuance is safe only in one factory-owned database domain. */
    public boolean sharesAuthoritativeDataSource(WorkloadStore workloads) {
        return JdbcStorageBackend.isAuthoritativeTransactionDomain(dataSource)
                && workloads instanceof JdbcWorkloadStore jdbc
                && jdbc.usesDataSource(dataSource);
    }

    @Override
    public WorkloadCredentialRecord create(WorkloadCredentialRecord record) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            insert(c, record);
        }
        return record;
    }

    @Override
    public WorkloadCredentialRecord createAtWorkloadVersion(WorkloadCredentialRecord record, long expectedVersion)
            throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (PreparedStatement lock =
                        c.prepareStatement("SELECT enabled,version FROM clever_workload WHERE id=? FOR UPDATE")) {
                    lock.setString(1, record.workloadId());
                    try (ResultSet rs = lock.executeQuery()) {
                        if (!rs.next() || !rs.getBoolean("enabled") || rs.getLong("version") != expectedVersion)
                            throw new IllegalStateException("Workload changed or is disabled");
                    }
                }
                insert(c, record);
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcWorkloadCredentialStore.java:62", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
        return record;
    }

    private static void insert(Connection c, WorkloadCredentialRecord record) throws Exception {
        String sql =
                "INSERT INTO clever_workload_credential (id,workload_id,name,workload_name_hash,secret_hash,issued_at,expires_at,revoked_at) VALUES (?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.workloadId());
            ps.setString(3, record.name());
            ps.setString(4, StableKeyHash.composite(record.workloadId(), record.name()));
            ps.setString(5, record.secretHash());
            ps.setLong(6, record.issuedAt());
            ps.setLong(7, record.expiresAt());
            if (record.revokedAt() == null) ps.setNull(8, Types.BIGINT);
            else ps.setLong(8, record.revokedAt());
            ps.executeUpdate();
        }
    }

    @Override
    public Optional<WorkloadCredentialRecord> find(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_workload_credential WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public List<WorkloadCredentialRecord> list(String workloadId) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT * FROM clever_workload_credential WHERE workload_id=? ORDER BY issued_at DESC,id")) {
            ps.setString(1, workloadId);
            try (ResultSet rs = ps.executeQuery()) {
                List<WorkloadCredentialRecord> result = new ArrayList<>();
                while (rs.next()) result.add(read(rs));
                return List.copyOf(result);
            }
        }
    }

    @Override
    public boolean revoke(String id, String workloadId, long revokedAt) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_workload_credential SET revoked_at=? WHERE id=? AND workload_id=? AND revoked_at IS NULL")) {
            ps.setLong(1, revokedAt);
            ps.setString(2, id);
            ps.setString(3, workloadId);
            return ps.executeUpdate() == 1;
        }
    }

    static WorkloadCredentialRecord read(ResultSet rs) throws Exception {
        long revoked = rs.getLong("revoked_at");
        Long revokedAt = rs.wasNull() ? null : revoked;
        return new WorkloadCredentialRecord(
                rs.getString("id"),
                rs.getString("workload_id"),
                rs.getString("name"),
                rs.getString("secret_hash"),
                rs.getLong("issued_at"),
                rs.getLong("expires_at"),
                revokedAt);
    }
}
