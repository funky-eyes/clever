package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class IdentityPropagationCodecTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void emitsCleverAndCompatibilityHeadersFromAuthoritativeIdentityOnly() {
        Principal principal = new Principal("user-1", CredentialType.OIDC, Set.of("tools.read"), Map.of(),
                Set.of("team-b", "team-a"), false,
                new UserIdentity("user-1", "alice", "alice@example.com", "Alice"));

        Map<String, String> headers = IdentityPropagationCodec.headers(
                principal, IdentityPropagationCodec.HeaderMode.BOTH, "team-a");

        assertThat(headers.get("X-Clever-User-Id")).isEqualTo("user-1");
        assertThat(headers.get("X-Clever-User-Name")).isEqualTo("alice");
        assertThat(headers.get("X-Clever-User-Email")).isEqualTo("alice@example.com");
        assertThat(headers.get("X-Clever-User-Teams")).isEqualTo("team-a,team-b");
        assertThat(headers.get("X-Clever-User-Team-Id")).isEqualTo("team-a");
        assertThat(headers.get("X-Clever-Credential-Type")).isEqualTo("oidc");
        assertThat(headers.get("X-Forwarded-User-Id")).isEqualTo("user-1");
        assertThat(headers.get("X-Forwarded-User-Email")).isEqualTo("alice@example.com");
        assertThat(headers.get("X-Forwarded-User-Teams")).isEqualTo("team-a,team-b");
        assertThat(headers.get("X-Forwarded-User-Team-Id")).isEqualTo("team-a");
    }

    @Test
    void doesNotInventHumanIdentityForApiTokenPrincipal() {
        Principal api = new Principal("service-token", CredentialType.API_TOKEN,
                Set.of("tools.read"), Set.of("team-a"), false);

        assertThat(IdentityPropagationCodec.headers(api, IdentityPropagationCodec.HeaderMode.BOTH, "team-a")).isEmpty();
        ObjectNode meta = JSON.createObjectNode();
        IdentityPropagationCodec.applyMcpMeta(meta, api, "team-a");
        assertThat(meta.has(IdentityPropagationCodec.META_KEY)).isFalse();
    }

    @Test
    void encodesAdminScopeExplicitlyInsteadOfPretendingThereAreNoTeams() {
        Principal admin = new Principal("user-1", CredentialType.SESSION, Set.of("*"), Map.of(), null, true,
                new UserIdentity("user-1", "admin", null, "Admin"));
        ObjectNode meta = JSON.createObjectNode();

        IdentityPropagationCodec.applyMcpMeta(meta, admin, null);

        assertThat(IdentityPropagationCodec.headers(admin, IdentityPropagationCodec.HeaderMode.CLEVER, null)
                .get("X-Clever-User-Teams")).isEqualTo("*");
        assertThat(meta.path(IdentityPropagationCodec.META_KEY).path("teamScope").asText()).isEqualTo("all");
        assertThat(meta.path(IdentityPropagationCodec.META_KEY).has("teamIds")).isFalse();
    }

    @Test
    void rejectsControlCharactersAndReservesGeneratedHeaderNames() {
        Principal unsafe = new Principal("user-1", CredentialType.SESSION, Set.of(), Map.of(), Set.of(), false,
                new UserIdentity("user-1", "alice\r\nX-Evil: yes", null, null));

        assertThatThrownBy(() -> IdentityPropagationCodec.headers(
                unsafe, IdentityPropagationCodec.HeaderMode.CLEVER, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsafe header character");
        assertThat(IdentityPropagationCodec.reservedHeader("X-Clever-User-Email")).isTrue();
        assertThat(IdentityPropagationCodec.reservedHeader("x-forwarded-user-teams")).isTrue();
        assertThat(IdentityPropagationCodec.reservedHeader("traceparent")).isFalse();
    }

    @Test
    void writesMcpMetaWithoutPermissionsOrSecrets() {
        Principal principal = new Principal("user-1", CredentialType.SESSION, Set.of("admin.secret"), Map.of(),
                Set.of("team-a"), false, new UserIdentity("user-1", "alice", "alice@example.com", "Alice"));
        ObjectNode meta = JSON.createObjectNode();

        IdentityPropagationCodec.applyMcpMeta(meta, principal, "team-a");

        var identity = meta.path(IdentityPropagationCodec.META_KEY);
        assertThat(identity.path("user").path("id").asText()).isEqualTo("user-1");
        assertThat(identity.path("teamId").asText()).isEqualTo("team-a");
        assertThat(identity.path("teamIds").get(0).asText()).isEqualTo("team-a");
        assertThat(identity.toString()).doesNotContain("admin.secret");
        assertThat(identity.toString()).doesNotContain("password");
    }
}
