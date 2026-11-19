package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkloadIdentityTest {
    @Test
    void normalizesNonSecretWorkloadProfile() {
        WorkloadIdentity workload = new WorkloadIdentity(" agent-1 ", WorkloadKind.AGENT, " Finance Agent ");

        assertThat(workload.id()).isEqualTo("agent-1");
        assertThat(workload.kind()).isEqualTo(WorkloadKind.AGENT);
        assertThat(workload.name()).isEqualTo("Finance Agent");
    }

    @Test
    void principalCanRepresentUserDelegatingToAgentWithoutChangingAuthorization() {
        Principal user = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("tools.read", "tools.call"),
                Map.of("finance", Set.of("finance.read")),
                Set.of("finance"),
                false,
                new UserIdentity("user-1", "alice", "alice@example.com", "Alice"));
        WorkloadIdentity agent = new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent");

        Principal delegated = user.withWorkloadIdentity(agent);

        assertThat(delegated.userIdentity()).isEqualTo(user.userIdentity());
        assertThat(delegated.workloadIdentity()).isEqualTo(agent);
        assertThat(delegated.delegatedWorkload()).isTrue();
        assertThat(delegated.permissions()).isEqualTo(user.permissions());
        assertThat(delegated.teamPermissions()).isEqualTo(user.teamPermissions());
        assertThat(delegated.teams()).isEqualTo(user.teams());
    }

    @Test
    void attachingWorkloadDoesNotReclassifyOrdinaryApiToken() {
        Principal apiToken =
                new Principal("user-1", CredentialType.API_TOKEN, Set.of("tools.read"), Set.of("finance"), false);

        assertThat(apiToken.workloadIdentity()).isNull();
        assertThat(apiToken.delegatedWorkload()).isFalse();
    }

    @Test
    void rejectsMissingWorkloadIdentityComponents() {
        assertThatThrownBy(() -> new WorkloadIdentity(" ", WorkloadKind.AGENT, "agent"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkloadIdentity("agent-1", null, "agent"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
