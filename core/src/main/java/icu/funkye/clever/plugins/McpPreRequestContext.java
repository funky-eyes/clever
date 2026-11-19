package icu.funkye.clever.plugins;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;

import java.util.Locale;
import java.util.Set;

/**
 * Secret-free, immutable MCP request policy context.
 *
 * <p>Arguments and request bodies are intentionally absent. Policy plugins can key decisions by the
 * authenticated user, effective authorization scope, Workload identity, Virtual Server and MCP method
 * without receiving bearer credentials or arbitrary application payloads.</p>
 */
public record McpPreRequestContext(
        String method,
        boolean notification,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience,
        String workloadId,
        String workloadKind,
        String workloadName) {

    public McpPreRequestContext {
        if (method == null || method.isBlank()) throw new IllegalArgumentException("MCP method is required");
        method = method.trim();
        credentialType = credentialType == null || credentialType.isBlank() ? "anonymous" : credentialType.trim();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId.trim();
        audience = audience == null || audience.isBlank() ? "model" : audience.trim();
        workloadId = normalize(workloadId);
        workloadKind = normalize(workloadKind);
        workloadName = normalize(workloadName);
    }

    static McpPreRequestContext of(
            String method, boolean notification, Principal principal, String serverId, String audience) {
        WorkloadIdentity workload = principal == null ? null : principal.workloadIdentity();
        return new McpPreRequestContext(
                method,
                notification,
                principal == null ? null : principal.subject(),
                principal == null
                        ? "anonymous"
                        : principal.credentialType().name().toLowerCase(Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(),
                principal == null ? Set.of() : principal.teams(),
                serverId,
                audience,
                workload == null ? null : workload.id(),
                workload == null ? null : workload.kind().name().toLowerCase(Locale.ROOT),
                workload == null ? null : workload.name());
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
