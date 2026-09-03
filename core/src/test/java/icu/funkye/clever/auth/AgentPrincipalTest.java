package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.registry.Visibility;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AgentPrincipalTest {
    @Test
    void constrainsPermissionsAndTeamsWithoutReplacingHumanSubject() {
        Principal human = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("tools.read"),
                Map.of(
                        "team-a", Set.of("tools.execute"),
                        "team-b", Set.of("prompts.read")),
                Set.of("team-a", "team-b"),
                false);
        AgentPrincipal agent = new AgentPrincipal(
                "agent-token-1", "finance-agent", "issuer-1",
                Set.of("tools.read", "tools.execute"), Set.of("team-a"), 10, 20);

        Principal effective = agent.constrain(human);

        assertThat(effective.subject()).isEqualTo("user-1");
        assertThat(effective.teams()).containsExactly("team-a");
        assertThat(effective.hasPermission("tools.read")).isTrue();
        assertThat(effective.hasPermission("tools.execute", "team-a")).isTrue();
        assertThat(effective.hasPermission("prompts.read")).isFalse();
        assertThat(effective.adminBypass()).isFalse();
    }

    @Test
    void globalAgentPreservesAdminVisibilityButNotAdminWildcardActions() {
        Principal human = new Principal(
                "admin-1", CredentialType.SESSION, Set.of("*"), Map.of(), null, true);
        AgentPrincipal agent = new AgentPrincipal(
                "agent-token-1", "finance-agent", "issuer-1",
                Set.of("tools.read"), null, 10, 20);

        Principal effective = agent.constrain(human);

        assertThat(effective.adminBypass()).isTrue();
        assertThat(effective.permissions()).containsExactly("tools.read");
        assertThat(PermissionPolicy.can(effective, "tools.read", Visibility.PRIVATE, null, "other-user"))
                .isTrue();
        assertThat(PermissionPolicy.can(effective, "tools.execute", Visibility.PRIVATE, null, "other-user"))
                .isFalse();
    }

    @Test
    void teamScopedAgentRemovesAdminVisibilityOutsideAgentScope() {
        Principal human = new Principal(
                "admin-1", CredentialType.SESSION, Set.of("*"), Map.of(), null, true);
        AgentPrincipal agent = new AgentPrincipal(
                "agent-token-1", "finance-agent", "issuer-1",
                Set.of("servers.use"), Set.of("team-a"), 10, 20);

        Principal effective = agent.constrain(human);

        assertThat(effective.adminBypass()).isFalse();
        assertThat(effective.teams()).containsExactly("team-a");
        assertThat(PermissionPolicy.can(effective, "servers.use", Visibility.TEAM, "team-a", null)).isTrue();
        assertThat(PermissionPolicy.can(effective, "servers.use", Visibility.TEAM, "team-b", null)).isFalse();
        assertThat(PermissionPolicy.can(effective, "servers.use", Visibility.PRIVATE, null, "other-user")).isFalse();
    }
}
