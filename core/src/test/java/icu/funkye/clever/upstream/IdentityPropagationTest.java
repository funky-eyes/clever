package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.auth.AgentPrincipal;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class IdentityPropagationTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final UserRecord USER = new UserRecord(
            "user-123", "zhangsan", "zhangsan@example.com", "Zhang San", null,
            true, false, 1, 1, 0);

    @Test
    void emitsBoundedSignedHeadersForAllowedHost() throws Exception {
        IdentityPropagation propagation = IdentityPropagation.forTest(
                Set.of("mcp.example.com"), SECRET, id -> Optional.of(USER), () -> 1_800_000_000L);
        Principal principal = new Principal(USER.id(), CredentialType.SESSION, Set.of("tools.call"),
                Set.of("team-b", "team-a"), false);

        Map<String, String> headers = propagation.headers(
                URI.create("https://mcp.example.com/mcp"), principal);

        assertThat(headers).containsEntry("X-Forwarded-User-Id", "user-123")
                .containsEntry("X-Forwarded-User-Name", "zhangsan")
                .containsEntry("X-Forwarded-User-Email", "zhangsan@example.com")
                .containsEntry("X-Forwarded-User-Teams", "team-a,team-b")
                .containsEntry("X-Forwarded-User-Scope", "scoped")
                .containsEntry("X-Forwarded-User-Credential-Type", "session")
                .containsEntry("X-Forwarded-User-Timestamp", "1800000000");

        String canonical = String.join("\n",
                "clever-identity-v1",
                "POST",
                "https://mcp.example.com:443/mcp",
                "1800000000",
                "user-123",
                "zhangsan",
                "zhangsan@example.com",
                "team-a,team-b",
                "session",
                "scoped");
        assertThat(headers.get("X-Forwarded-User-Signature"))
                .isEqualTo("v1=" + IdentityPropagation.hmac(SECRET.getBytes(StandardCharsets.UTF_8), canonical));
    }

    @Test
    void signsAgentAndEffectiveHumanIdentityTogetherInV2() throws Exception {
        IdentityPropagation propagation = IdentityPropagation.forTest(
                Set.of("mcp.example.com"), SECRET, id -> Optional.of(USER), () -> 1_800_000_000L);
        Principal effectiveHuman = new Principal(USER.id(), CredentialType.OIDC, Set.of("tools.execute"),
                Set.of("team-a"), false);
        AgentPrincipal agent = new AgentPrincipal(
                "agent-jti-1", "finance-agent", "issuer-1",
                Set.of("tools.execute"), Set.of("team-b", "team-a"), 100, 200);

        Map<String, String> headers = propagation.headers(
                URI.create("https://mcp.example.com/servers/finance/mcp"), effectiveHuman, agent);

        assertThat(headers)
                .containsEntry("X-Forwarded-User-Teams", "team-a")
                .containsEntry("X-Forwarded-Agent-Id", "agent-jti-1")
                .containsEntry("X-Forwarded-Agent-Name", "finance-agent")
                .containsEntry("X-Forwarded-Agent-Teams", "team-a,team-b")
                .containsEntry("X-Forwarded-Agent-Scope", "scoped")
                .containsEntry("X-Forwarded-User-Timestamp", "1800000000");

        String canonical = String.join("\n",
                "clever-identity-v2",
                "POST",
                "https://mcp.example.com:443/servers/finance/mcp",
                "1800000000",
                "user-123",
                "zhangsan",
                "zhangsan@example.com",
                "team-a",
                "oidc",
                "scoped",
                "agent-jti-1",
                "finance-agent",
                "team-a,team-b",
                "scoped");
        assertThat(headers.get("X-Forwarded-User-Signature"))
                .isEqualTo("v2=" + IdentityPropagation.hmac(SECRET.getBytes(StandardCharsets.UTF_8), canonical));
    }

    @Test
    void doesNotDiscloseIdentityToUntrustedHostOrBootstrapIdentity() throws Exception {
        IdentityPropagation propagation = IdentityPropagation.forTest(
                Set.of("*.example.com"), SECRET, id -> Optional.of(USER), () -> 1_800_000_000L);
        Principal user = new Principal(USER.id(), CredentialType.OIDC, Set.of(), Set.of(), false);

        assertThat(propagation.headers(URI.create("https://example.net/mcp"), user)).isEmpty();
        assertThat(propagation.headers(URI.create("https://mcp.example.com/mcp"), Principal.bootstrap())).isEmpty();
    }

    @Test
    void wildcardDoesNotMatchBareParentDomain() throws Exception {
        IdentityPropagation propagation = IdentityPropagation.forTest(
                Set.of("*.example.com"), SECRET, id -> Optional.of(USER), () -> 1_800_000_000L);
        Principal user = new Principal(USER.id(), CredentialType.API_TOKEN, Set.of(), Set.of(), false);

        assertThat(propagation.headers(URI.create("https://example.com/mcp"), user)).isEmpty();
        assertThat(propagation.headers(URI.create("https://a.example.com/mcp"), user))
                .containsEntry("X-Forwarded-User-Id", USER.id());
    }

    @Test
    void globalScopeDoesNotExpandIntoInventedTeamMemberships() throws Exception {
        IdentityPropagation propagation = IdentityPropagation.forTest(
                Set.of("mcp.example.com"), SECRET, id -> Optional.of(USER), () -> 1_800_000_000L);
        Principal admin = new Principal(USER.id(), CredentialType.SESSION, Set.of("*"), null, true);

        Map<String, String> headers = propagation.headers(URI.create("https://mcp.example.com/mcp"), admin);

        assertThat(headers).containsEntry("X-Forwarded-User-Scope", "global")
                .doesNotContainKey("X-Forwarded-User-Teams");
    }

    @Test
    void failsClosedForMissingDisabledOrUnsafeAuthoritativeUser() {
        Principal principal = new Principal(USER.id(), CredentialType.SESSION, Set.of(), Set.of(), false);
        URI target = URI.create("https://mcp.example.com/mcp");

        IdentityPropagation missing = IdentityPropagation.forTest(
                Set.of("mcp.example.com"), SECRET, id -> Optional.empty(), () -> 1_800_000_000L);
        assertThatThrownBy(() -> missing.headers(target, principal))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no longer exists");

        UserRecord disabled = new UserRecord(USER.id(), USER.username(), USER.email(), USER.displayName(), null,
                false, false, 1, 1, 0);
        IdentityPropagation disabledUser = IdentityPropagation.forTest(
                Set.of("mcp.example.com"), SECRET, id -> Optional.of(disabled), () -> 1_800_000_000L);
        assertThatThrownBy(() -> disabledUser.headers(target, principal))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disabled");

        UserRecord injected = new UserRecord(USER.id(), "bad\r\nheader", USER.email(), USER.displayName(), null,
                true, false, 1, 1, 0);
        IdentityPropagation unsafe = IdentityPropagation.forTest(
                Set.of("mcp.example.com"), SECRET, id -> Optional.of(injected), () -> 1_800_000_000L);
        assertThatThrownBy(() -> unsafe.headers(target, principal))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unsafe character");
    }
}
