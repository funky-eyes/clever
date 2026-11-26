package icu.funkye.clever.auth;

import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationPolicyTest {
    @Test
    void teamPermissionsDoNotBleedAcrossMemberships() {
        Principal principal = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of(),
                Map.of("team-a", Set.of("tools.read")),
                Set.of("team-a", "team-b"),
                false);

        assertThat(AccessPolicy.canSee(principal, Visibility.TEAM, "team-b", null))
                .isTrue();
        assertThat(PermissionPolicy.can(principal, "tools.read", Visibility.TEAM, "team-a", null))
                .isTrue();
        assertThat(PermissionPolicy.can(principal, "tools.read", Visibility.TEAM, "team-b", null))
                .isFalse();
    }

    @Test
    void teamMemberManagementRequiresTargetTeamMembershipAndPermission() {
        Principal scopedManager = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of(),
                Map.of("team-a", Set.of("teams.manage_members")),
                Set.of("team-a", "team-b"),
                false);
        // The coarse route gate permits the action, but the exact team check blocks cross-team writes.
        assertThat(scopedManager.hasPermission("teams.manage_members")).isTrue();
        assertThat(IdentityAdminApi.hasTeamPermission(scopedManager, "teams.manage_members", "team-a"))
                .isTrue();
        assertThat(IdentityAdminApi.hasTeamPermission(scopedManager, "teams.manage_members", "team-b"))
                .isFalse();

        Principal visibleOnly = new Principal(
                "user-2",
                CredentialType.SESSION,
                Set.of(),
                Map.of("team-a", Set.of("teams.read")),
                Set.of("team-a"),
                false);
        assertThat(IdentityAdminApi.hasTeamPermission(visibleOnly, "teams.manage_members", "team-a"))
                .isFalse();

        Principal scopedApi = new Principal(
                "api-1", CredentialType.API_TOKEN, Set.of("teams.manage_members"), Set.of("team-a"), false);
        assertThat(IdentityAdminApi.hasTeamPermission(scopedApi, "teams.manage_members", "team-a"))
                .isTrue();
        assertThat(IdentityAdminApi.hasTeamPermission(scopedApi, "teams.manage_members", "team-b"))
                .isFalse();
        assertThat(IdentityAdminApi.hasTeamPermission(Principal.bootstrap(), "teams.manage_members", "team-b"))
                .isTrue();
    }

    @Test
    void globalPermissionsRejectTeamAssignmentsAndScopedApiTokens() {
        Principal teamSession = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of(),
                Map.of("team-a", Set.of("audit.export")),
                Set.of("team-a", "team-b"),
                false);
        assertThat(teamSession.hasPermission("audit.export")).isTrue();
        assertThat(teamSession.hasGlobalPermission("audit.export")).isFalse();

        Principal teamToken =
                new Principal("user-1", CredentialType.API_TOKEN, Set.of("audit.export"), Set.of("team-a"), false);
        assertThat(teamToken.hasPermission("audit.export")).isTrue();
        assertThat(teamToken.hasGlobalPermission("audit.export")).isFalse();

        Principal publicOnlyToken =
                new Principal("user-1", CredentialType.API_TOKEN, Set.of("audit.export"), Set.of(), false);
        assertThat(publicOnlyToken.hasGlobalPermission("audit.export")).isFalse();

        Principal globalSession = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("audit.export"),
                Map.of("team-a", Set.of("tools.read")),
                Set.of("team-a"),
                false);
        assertThat(globalSession.hasGlobalPermission("audit.export")).isTrue();

        Principal unrestrictedToken = new Principal(
                "archiver", CredentialType.API_TOKEN, Set.of("audit.archive.ack"), (Set<String>) null, true);
        assertThat(unrestrictedToken.hasGlobalPermission("audit.archive.ack")).isTrue();
        assertThat(Principal.bootstrap().hasGlobalPermission("audit.archive.ack"))
                .isTrue();
    }

    @Test
    void publicOnlyApiTokenCannotRecoverPrivateOwnerAccess() {
        Principal principal = new Principal("user-1", CredentialType.API_TOKEN, Set.of("tools.read"), Set.of(), false);

        assertThat(AccessPolicy.canSee(principal, Visibility.PUBLIC, null, null))
                .isTrue();
        assertThat(AccessPolicy.canSee(principal, Visibility.PRIVATE, null, "user-1"))
                .isFalse();
    }

    @Test
    void anonymousDevelopmentModeIsPublicOnly() {
        Principal anonymous = Principal.anonymous();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.PUBLIC, null, null))
                .isTrue();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.TEAM, "team-a", null))
                .isFalse();
    }
}
