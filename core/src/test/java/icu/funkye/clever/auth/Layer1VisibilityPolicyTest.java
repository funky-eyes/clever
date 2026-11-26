package icu.funkye.clever.auth;

import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class Layer1VisibilityPolicyTest {
    @Test
    void adminBypassStillCannotReadAnotherOwnersPrivateRow() {
        Principal admin = new Principal("admin", CredentialType.SESSION, Set.of("*"), Set.of(), true);
        assertThat(AccessPolicy.canSee(admin, Visibility.PUBLIC, null, "other")).isTrue();
        assertThat(AccessPolicy.canSee(admin, Visibility.TEAM, "team-x", "other"))
                .isTrue();
        assertThat(AccessPolicy.canSee(admin, Visibility.PRIVATE, null, "admin"))
                .isTrue();
        assertThat(AccessPolicy.canSee(admin, Visibility.PRIVATE, null, "other"))
                .isFalse();

        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.PUBLIC, null, "other"))
                .isTrue();
        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.TEAM, "team-x", "other"))
                .isTrue();
        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.PRIVATE, null, "admin"))
                .isTrue();
        assertThat(PermissionPolicy.can(admin, "tools.read", Visibility.PRIVATE, null, "other"))
                .isFalse();
    }

    @Test
    void scopedIdentitySeesOnlyPublicMatchingTeamAndOwnPrivate() {
        Principal user =
                new Principal("alice", CredentialType.API_TOKEN, Set.of("tools.read"), Set.of("team-a"), false);
        assertThat(AccessPolicy.canSee(user, Visibility.PUBLIC, null, "other")).isTrue();
        assertThat(AccessPolicy.canSee(user, Visibility.TEAM, "team-a", "other"))
                .isTrue();
        assertThat(AccessPolicy.canSee(user, Visibility.TEAM, "team-b", "other"))
                .isFalse();
        assertThat(AccessPolicy.canSee(user, Visibility.PRIVATE, null, "alice")).isTrue();
        assertThat(AccessPolicy.canSee(user, Visibility.PRIVATE, null, "bob")).isFalse();
    }

    @Test
    void anonymousIsPublicOnlyAndNullInputsFailClosed() {
        Principal anonymous = Principal.anonymous();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.PUBLIC, null, null))
                .isTrue();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.TEAM, "team-a", null))
                .isFalse();
        assertThat(PermissionPolicy.can(anonymous, "tools.read", Visibility.PRIVATE, null, null))
                .isFalse();
        assertThat(AccessPolicy.canSee(null, Visibility.PUBLIC, null, null)).isFalse();
        assertThat(AccessPolicy.canSee(anonymous, null, null, null)).isFalse();
    }
}
