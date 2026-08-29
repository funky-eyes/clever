package icu.funkye.clever.audit;

import java.util.List;

/** One bounded archival/export page plus an optional keyset continuation. */
public record AuditExportPage(List<AuditRecord> items, boolean hasMore) {
    public AuditExportPage {
        items = List.copyOf(items);
        if (items.size() > 500) throw new IllegalArgumentException("Audit export page exceeds 500 records");
        if (hasMore && items.isEmpty()) throw new IllegalArgumentException("hasMore requires at least one item");
    }

    public Long nextAfterTimestamp() {
        return hasMore ? items.get(items.size() - 1).timestamp() : null;
    }

    public String nextAfterId() {
        return hasMore ? items.get(items.size() - 1).id() : null;
    }
}
