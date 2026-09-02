package icu.funkye.clever.auth;

/**
 * Authoritative non-secret identity for an application, agent, or service account.
 *
 * <p>Authentication bindings and credentials are deliberately stored separately. This record is safe
 * to attach to a Principal and, subject to propagation policy, expose downstream.</p>
 */
public record WorkloadIdentity(
        String id,
        WorkloadKind kind,
        String name) {

    public WorkloadIdentity {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("workload identity id is required");
        if (kind == null) throw new IllegalArgumentException("workload identity kind is required");
        id = id.trim();
        name = normalize(name);
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
