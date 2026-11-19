package icu.funkye.clever.catalog;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CatalogRegistrationPolicyTest {
    @Test
    void publicOnlyTokenMustExplicitlyChoosePublic() {
        Principal token = new Principal(
                "alice", CredentialType.API_TOKEN, Set.of("servers.create", "gateways.create"), Set.of(), false);
        CatalogApi.validateRegistrationScopeForTest(token, Visibility.PUBLIC, null);
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.PRIVATE, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Public-only");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, "team-a"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Public-only");
    }

    @Test
    void teamRegistrationMustStayInsideCallerScope() {
        Principal token = new Principal(
                "alice",
                CredentialType.API_TOKEN,
                Set.of("servers.create", "gateways.create"),
                Set.of("team-a"),
                false);
        CatalogApi.validateRegistrationScopeForTest(token, Visibility.PRIVATE, null);
        CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, "team-a");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, "team-b"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token scope");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("team_id is required");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.PRIVATE, "team-a"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only allowed");
    }

    @Test
    void apiKeyMappingNeverReturnsTheRawSecretAsMetadata() {
        assertThat(CatalogApi.registrationHeadersForTest("API Key", "sekret"))
                .containsExactly(Map.entry("Authorization", "Bearer sekret"));
        assertThat(CatalogApi.registrationHeadersForTest("OAuth2.1", "sekret"))
                .containsExactly(Map.entry("Authorization", "Bearer sekret"));
        assertThat(CatalogApi.registrationHeadersForTest("custom", "sekret"))
                .containsExactly(Map.entry("X-API-Key", "sekret"));
        assertThatThrownBy(() -> CatalogApi.registrationHeadersForTest("Open", "sekret"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void staleTeamClaimDoesNotCountAsCurrentMembership() {
        Principal token = new Principal(
                "alice",
                CredentialType.API_TOKEN,
                Set.of("servers.create", "gateways.create"),
                Set.of("team-a"),
                false);
        assertThat(CatalogApi.activeMembershipForTest(
                        token,
                        "team-a",
                        java.util.List.of(new icu.funkye.clever.auth.TeamMemberRecord(
                                "team-a", "alice", "alice", null, "viewer", 1))))
                .isTrue();
        assertThat(CatalogApi.activeMembershipForTest(
                        token,
                        "team-a",
                        java.util.List.of(new icu.funkye.clever.auth.TeamMemberRecord(
                                "team-a", "bob", "bob", null, "viewer", 1))))
                .isFalse();
    }
}
