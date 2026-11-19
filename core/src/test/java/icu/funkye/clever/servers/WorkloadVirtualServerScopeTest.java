package icu.funkye.clever.servers;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class WorkloadVirtualServerScopeTest {
    @Test
    void defaultWorkloadIdentityHasNoVirtualServerAccess() {
        Principal principal = workload(new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));

        assertThat(principal.workloadIdentity().serverIds()).isEmpty();
        assertThat(VirtualServerMcpHandler.workloadAllowsServer(principal, "server-a"))
                .isFalse();
    }

    @Test
    void explicitAllowlistOnlyAllowsNamedServer() {
        Principal principal =
                workload(new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent", Set.of("server-a")));

        assertThat(VirtualServerMcpHandler.workloadAllowsServer(principal, "server-a"))
                .isTrue();
        assertThat(VirtualServerMcpHandler.workloadAllowsServer(principal, "server-b"))
                .isFalse();
    }

    @Test
    void explicitUnrestrictedScopeAllowsAnyServer() {
        Principal principal = workload(new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent", null));

        assertThat(principal.workloadIdentity().unrestrictedServers()).isTrue();
        assertThat(VirtualServerMcpHandler.workloadAllowsServer(principal, "server-a"))
                .isTrue();
        assertThat(VirtualServerMcpHandler.workloadAllowsServer(principal, "server-b"))
                .isTrue();
    }

    @Test
    void humanOnlyPrincipalIsUnaffected() {
        Principal human = new Principal(
                "user-1", CredentialType.SESSION, Set.of("servers.use"), Map.of(), Set.of("finance"), false);

        assertThat(VirtualServerMcpHandler.workloadAllowsServer(human, "server-a"))
                .isTrue();
    }

    private static Principal workload(WorkloadIdentity identity) {
        return new Principal(
                identity.id(),
                CredentialType.WORKLOAD_TOKEN,
                Set.of("servers.use"),
                Map.of(),
                Set.of("finance"),
                false,
                null,
                identity);
    }
}
