package icu.funkye.clever.auth;

import java.util.LinkedHashSet;
import java.util.Set;

/** Durable non-secret configuration for an application, agent, or service-account principal. */
public record WorkloadRecord(
        String id,
        WorkloadKind kind,
        String name,
        Set<String> permissions,
        Set<String> teams,
        Set<String> serverIds,
        boolean enabled,
        String createdBy,
        long createdAt,
        long updatedAt,
        long version) {

    public WorkloadRecord {
        id = required(id, "workload id");
        if (kind == null) throw new IllegalArgumentException("workload kind is required");
        name = required(name, "workload name");
        permissions = copyNonBlank(permissions == null ? Set.of() : permissions, "workload permission");
        teams = teams == null ? null : copyNonBlank(teams, "workload team");
        serverIds = serverIds == null ? null : copyNonBlank(serverIds, "workload server id");
        createdBy = required(createdBy, "workload creator");
        if (createdAt < 0 || updatedAt < 0 || version < 0) {
            throw new IllegalArgumentException("workload timestamps/version must be non-negative");
        }
    }

    /** Compatibility constructor. Existing callers default to no Virtual Server access. */
    public WorkloadRecord(
            String id,
            WorkloadKind kind,
            String name,
            Set<String> permissions,
            Set<String> teams,
            boolean enabled,
            String createdBy,
            long createdAt,
            long updatedAt,
            long version) {
        this(id, kind, name, permissions, teams, Set.of(), enabled, createdBy, createdAt, updatedAt, version);
    }

    public WorkloadIdentity identity() {
        return new WorkloadIdentity(id, kind, name, serverIds);
    }

    public WorkloadAuthorization authorization() {
        return new WorkloadAuthorization(permissions, teams);
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " is required");
        return value.trim();
    }

    private static Set<String> copyNonBlank(Set<String> values, String label) {
        LinkedHashSet<String> copy = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
            copy.add(value.trim());
        }
        return Set.copyOf(copy);
    }
}
