package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserIdentityTest {
    @Test
    void attachesOnlyToMatchingPrincipalSubject() {
        Principal principal = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("tools.read"),
                Map.of("team-a", Set.of("tools.read")),
                Set.of("team-a"),
                false);
        UserIdentity identity = new UserIdentity("user-1", "alice", "alice@example.com", "Alice");

        Principal enriched = principal.withUserIdentity(identity);

        assertThat(enriched.subject()).isEqualTo("user-1");
        assertThat(enriched.userIdentity()).isEqualTo(identity);
        assertThat(enriched.permissions()).isEqualTo(principal.permissions());
        assertThat(enriched.teamPermissions()).isEqualTo(principal.teamPermissions());
        assertThat(enriched.teams()).isEqualTo(principal.teams());
    }

    @Test
    void rejectsIdentityForDifferentAuthenticatedSubject() {
        assertThatThrownBy(() -> new Principal(
                        "user-1",
                        CredentialType.SESSION,
                        Set.of(),
                        Map.of(),
                        Set.of(),
                        false,
                        new UserIdentity("user-2", "bob", null, "Bob")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("subject");
    }

    @Test
    void buildsIdentityOnlyFromNonSecretUserProfileFields() {
        UserRecord user = new UserRecord(
                "user-1", " alice ", " alice@example.com ", " Alice ", "secret-password-hash", true, false, 1L, 2L, 3L);

        UserIdentity identity = UserIdentity.from(user);

        assertThat(identity.id()).isEqualTo("user-1");
        assertThat(identity.username()).isEqualTo("alice");
        assertThat(identity.email()).isEqualTo("alice@example.com");
        assertThat(identity.displayName()).isEqualTo("Alice");
        assertThat(identity.toString()).doesNotContain("secret-password-hash");
    }
}
