package icu.funkye.clever.auth;

import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkloadAuthorizationTest {
    private static final WorkloadIdentity AGENT = new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent");

    @Test
    void delegatedUserGetsPermissionAndTeamIntersection() {
        Principal user = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("tools.read"),
                Map.of(
                        "finance", Set.of("tools.call", "finance.export"),
                        "hr", Set.of("hr.read")),
                Set.of("finance", "hr"),
                false,
                new UserIdentity("user-1", "alice", "alice@example.com", "Alice"));
        WorkloadAuthorization grant = new WorkloadAuthorization(Set.of("tools.read", "tools.call"), Set.of("finance"));

        Principal effective = grant.restrictUser(user, AGENT);

        assertThat(effective.workloadIdentity()).isEqualTo(AGENT);
        assertThat(effective.userIdentity()).isEqualTo(user.userIdentity());
        assertThat(effective.teams()).containsExactly("finance");
        assertThat(effective.permissions()).containsExactly("tools.read");
        assertThat(effective.hasPermission("tools.call", "finance")).isTrue();
        assertThat(effective.hasPermission("finance.export", "finance")).isFalse();
        assertThat(effective.hasGlobalPermission("tools.read")).isFalse();
        assertThat(PermissionPolicy.can(effective, "hr.read", Visibility.TEAM, "hr", null))
                .isFalse();
    }

    @Test
    void globalAdminCannotBypassNarrowWorkloadGrant() {
        Principal admin = new Principal(
                "admin-1",
                CredentialType.SESSION,
                Set.of("*"),
                Map.of(),
                null,
                true,
                new UserIdentity("admin-1", "admin", null, "Admin"));
        WorkloadAuthorization grant = new WorkloadAuthorization(Set.of("tools.read"), Set.of("finance"));

        Principal effective = grant.restrictUser(admin, AGENT);

        assertThat(effective.adminBypass()).isFalse();
        assertThat(effective.teams()).containsExactly("finance");
        assertThat(effective.hasPermission("tools.read", "finance")).isTrue();
        assertThat(effective.hasGlobalPermission("tools.read")).isFalse();
        assertThat(effective.hasPermission("tools.delete", "finance")).isFalse();
        assertThat(PermissionPolicy.can(effective, "tools.read", Visibility.TEAM, "other", null))
                .isFalse();
    }

    @Test
    void wildcardWorkloadNeverBroadensUserPermissions() {
        Principal user = new Principal(
                "user-1",
                CredentialType.OIDC,
                Set.of("tools.read"),
                Map.of("finance", Set.of("tools.call")),
                Set.of("finance"),
                false,
                new UserIdentity("user-1", "alice", null, "Alice"));

        Principal effective = new WorkloadAuthorization(Set.of("*"), null).restrictUser(user, AGENT);

        assertThat(effective.permissions()).containsExactly("tools.read");
        assertThat(effective.hasPermission("tools.call", "finance")).isTrue();
        assertThat(effective.hasPermission("admin.users.delete", "finance")).isFalse();
    }

    @Test
    void publicOnlyWorkloadCannotUseTeamVisibility() {
        Principal user = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("tools.read"),
                Map.of(),
                Set.of("finance"),
                false,
                new UserIdentity("user-1", "alice", null, "Alice"));

        Principal effective = new WorkloadAuthorization(Set.of("tools.read"), Set.of()).restrictUser(user, AGENT);

        assertThat(effective.teams()).isEmpty();
        assertThat(PermissionPolicy.can(effective, "tools.read", Visibility.PUBLIC, null, null))
                .isTrue();
        assertThat(PermissionPolicy.can(effective, "tools.read", Visibility.TEAM, "finance", null))
                .isFalse();
    }

    @Test
    void refusesDelegationWithoutAuthoritativeHumanIdentity() {
        Principal legacyApiToken =
                new Principal("user-1", CredentialType.API_TOKEN, Set.of("tools.read"), Set.of("finance"), false);

        assertThatThrownBy(() -> new WorkloadAuthorization(Set.of("tools.read"), Set.of("finance"))
                        .restrictUser(legacyApiToken, AGENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("authoritative user identity");
    }

    @Test
    void scopedWorkloadTokenCannotSatisfyGlobalControlPlanePermission() {
        Principal workload = new Principal(
                "agent-1",
                CredentialType.WORKLOAD_TOKEN,
                Set.of("audit.read"),
                Map.of(),
                Set.of("finance"),
                false,
                null,
                AGENT);

        assertThat(workload.hasPermission("audit.read")).isTrue();
        assertThat(workload.hasGlobalPermission("audit.read")).isFalse();
    }
}
