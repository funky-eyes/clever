package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.registry.Visibility;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AuthorizationPolicyTest {
    @Test
    void teamPermissionsDoNotBleedAcrossMemberships() {
        Principal principal = new Principal("user-1", CredentialType.SESSION, Set.of(),
                Map.of("team-a", Set.of("tools.read")), Set.of("team-a", "team-b"), false);

        assertThat(AccessPolicy.canSee(principal, Visibility.TEAM, "team-b", null)).isTrue();
        assertThat(PermissionPolicy.can(principal, "tools.read", Visibility.TEAM, "team-a", null)).isTrue();
        assertThat(PermissionPolicy.can(principal, "tools.read", Visibility.TEAM, "team-b", null)).isFalse();
    }

    @Test
    void publicOnlyApiTokenCannotRecoverPrivateOwnerAccess() {
        Principal principal = new Principal("user-1", CredentialType.API_TOKEN,
                Set.of("tools.read"), Set.of(), false);

        assertThat(AccessPolicy.canSee(principal, Visibility.PUBLIC, null, null)).isTrue();
        assertThat(AccessPolicy.canSee(principal, Visibility.PRIVATE, null, "user-1")).isFalse();
    }

    @Test
    void anonymousDevelopmentModeIsPublicOnly() {
        Principal anonymous = Principal.anonymous();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.PUBLIC, null, null)).isTrue();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.TEAM, "team-a", null)).isFalse();
    }
}
