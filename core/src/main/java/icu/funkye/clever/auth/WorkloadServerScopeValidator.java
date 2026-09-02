package icu.funkye.clever.auth;

import icu.funkye.clever.servers.ServerStore;
import java.util.Set;

/** Validates explicit workload Virtual Server allowlists against the authoritative Server catalog. */
public final class WorkloadServerScopeValidator {
    private final ServerStore servers;

    public WorkloadServerScopeValidator(ServerStore servers) {
        this.servers = java.util.Objects.requireNonNull(servers, "servers");
    }

    /** Null means all servers and needs no enumeration. Explicit allowlists must reference existing IDs. */
    public void validate(Set<String> serverIds) throws Exception {
        if (serverIds == null) return;
        for (String serverId : serverIds) {
            if (serverId == null || serverId.isBlank()) {
                throw new IllegalArgumentException("workload server id must not be blank");
            }
            if (servers.get(serverId).isEmpty()) {
                throw new IllegalArgumentException("Unknown Virtual Server: " + serverId);
            }
        }
    }
}
