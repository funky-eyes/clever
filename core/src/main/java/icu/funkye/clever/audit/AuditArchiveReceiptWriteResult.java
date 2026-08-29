package icu.funkye.clever.audit;

/** Result of an idempotent durable archive-receipt write. */
public record AuditArchiveReceiptWriteResult(int acknowledged, int existing) {
    public AuditArchiveReceiptWriteResult {
        if (acknowledged < 0 || existing < 0) throw new IllegalArgumentException("receipt counts must be non-negative");
    }

    public int total() {
        return Math.addExact(acknowledged, existing);
    }
}
