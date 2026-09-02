package icu.funkye.clever.auth;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Authoritative non-secret identity for an application, agent, or service account.
 *
 * <p>Authentication bindings and credentials are deliberately stored separately. This record is safe
 * to attach to a Principal and, subject to propagation policy, expose downstream. Virtual Server scope
 * is authorization state and is intentionally not emitted by the identity propagation codec.</p>
 */
public record WorkloadIdentity(
        String id,
        WorkloadKind kind,
        String name,
        Set<String> serverIds) {

    public WorkloadIdentity {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("workload identity id is required");
        if (kind == null) throw new IllegalArgumentException("workload identity kind is required");
        id = id.trim();
        name = normalize(name);
        serverIds = serverIds == null ? null : copyNonBlank(serverIds);
    }

    /** Compatibility constructor. New workloads default to no Virtual Server access until explicitly assigned. */
    public WorkloadIdentity(String id, WorkloadKind kind, String name) {
        this(id, kind, name, Set.of());
    }

    /** Null scope means explicitly unrestricted; an empty set means no Virtual Server access. */
    public boolean allowsServer(String serverId) {
        if (serverId == null || serverId.isBlank()) return false;
        return serverIds == null || serverIds.contains(serverId);
    }

    public boolean unrestrictedServers() {
        return serverIds == null;
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private static Set<String> copyNonBlank(Set<String> values) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException("workload server id must not be blank");
            result.add(value.trim());
        }
        return Set.copyOf(result);
    }
}
