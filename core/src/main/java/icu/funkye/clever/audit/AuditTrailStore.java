package icu.funkye.clever.audit;

import java.util.List;
import java.util.Optional;

public interface AuditTrailStore {
    void append(AuditRecord record) throws Exception;
    Optional<AuditRecord> get(String id) throws Exception;
    List<AuditRecord> search(AuditQuery query) throws Exception;
}
