package icu.funkye.clever.audit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface AuditTrailStore {
    void append(AuditRecord record) throws Exception;

    Optional<AuditRecord> get(String id) throws Exception;

    /** Bounded batch lookup used to validate archive acknowledgements without widening read API semantics. */
    default Map<String, AuditRecord> getAll(List<String> ids) throws Exception {
        if (ids == null || ids.size() > 500)
            throw new IllegalArgumentException("audit id batch must contain at most 500 items");
        Map<String, AuditRecord> result = new LinkedHashMap<>();
        for (String id : ids) get(id).ifPresent(record -> result.put(record.id(), record));
        return Map.copyOf(result);
    }

    List<AuditRecord> search(AuditQuery query) throws Exception;

    /** Stable, read-only oldest-first export page. Implementations must not mutate audit state. */
    default AuditExportPage exportPage(AuditExportQuery query) throws Exception {
        throw new UnsupportedOperationException("Audit export is not supported by this store");
    }

    /** Persist a bounded batch of already validated archive acknowledgements atomically and idempotently. */
    default AuditArchiveReceiptWriteResult acknowledgeArchiveReceipts(List<AuditArchiveReceipt> receipts)
            throws Exception {
        throw new UnsupportedOperationException("Audit archive receipts are not supported by this store");
    }

    /**
     * Retention-only destructive operation gated by a durable receipt for one required archive destination.
     * Delete at most {@code limit} records strictly older than {@code cutoffExclusive}.
     */
    default int deleteArchivedOlderThan(long cutoffExclusive, String destination, int limit) throws Exception {
        throw new UnsupportedOperationException("Archive-gated audit retention is not supported by this store");
    }

    /**
     * Retention-only destructive operation; normal audit mutation remains append-only.
     * Delete at most {@code limit} records whose timestamp is strictly older than {@code cutoffExclusive}.
     * Implementations must never delete newer records and must return a count between zero and {@code limit}.
     */
    default int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {
        throw new UnsupportedOperationException("Audit retention is not supported by this store");
    }
}
