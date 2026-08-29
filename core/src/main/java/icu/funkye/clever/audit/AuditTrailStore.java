package icu.funkye.clever.audit;

import java.util.List;
import java.util.Optional;

public interface AuditTrailStore {
    void append(AuditRecord record) throws Exception;
    Optional<AuditRecord> get(String id) throws Exception;
    List<AuditRecord> search(AuditQuery query) throws Exception;

    /**
     * Retention-only destructive operation; normal audit mutation remains append-only.
     * Delete at most {@code limit} records whose timestamp is strictly older than {@code cutoffExclusive}.
     * Implementations must never delete newer records and must return a count between zero and {@code limit}.
     */
    default int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {
        throw new UnsupportedOperationException("Audit retention is not supported by this store");
    }
}
