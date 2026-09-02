package icu.funkye.clever.auth;

/** Internal durable credential record. The secret hash must never be serialized by management APIs. */
public record WorkloadCredentialRecord(
        String id,
        String workloadId,
        String name,
        String secretHash,
        long issuedAt,
        long expiresAt,
        Long revokedAt) {

    public WorkloadCredentialRecord {
        id = required(id, "credential id");
        workloadId = required(workloadId, "workload id");
        name = required(name, "credential name");
        secretHash = required(secretHash, "credential secret hash");
        if (secretHash.length() != 64) throw new IllegalArgumentException("credential secret hash must be SHA-256 hex");
        if (issuedAt < 0 || expiresAt <= issuedAt) throw new IllegalArgumentException("invalid credential lifetime");
        if (revokedAt != null && revokedAt < 0) throw new IllegalArgumentException("invalid credential revocation time");
    }

    public boolean activeAt(long epochSecond) {
        return revokedAt == null && epochSecond >= issuedAt && epochSecond < expiresAt;
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " is required");
        return value.trim();
    }
}
