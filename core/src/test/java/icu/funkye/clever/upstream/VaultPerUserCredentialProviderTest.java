package icu.funkye.clever.upstream;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class VaultPerUserCredentialProviderTest {
    private static VaultCredentialSettings settings() {
        return new VaultCredentialSettings(
                true,
                URI.create("https://vault.example:8200"),
                "vault-token",
                "ns",
                "secret",
                "contextforge/oauth",
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                65536);
    }

    @Test
    void pathMatchesContextForgeKvV2ContractAndEncodesIdentity() throws Exception {
        VaultPerUserCredentialProvider p = new VaultPerUserCredentialProvider(settings());
        GatewayRecord g = gateway("https://mcp.example.com/path", "team-a");
        Principal caller = principal("alice@example.com", Set.of("team-a"));
        assertThat(p.vaultUri(g.url(), VaultPerUserCredentialProvider.teamFor(g, caller), caller.subject())
                        .toString())
                .isEqualTo(
                        "https://vault.example:8200/v1/secret/data/contextforge/oauth/team-a/e951c63c7f42f0af/alice%40example.com");
    }

    @Test
    void teamSelectionNeverDependsOnSetIterationOrder() {
        GatewayRecord publicGateway = gateway("https://mcp.example.com", null);
        assertThat(VaultPerUserCredentialProvider.teamFor(publicGateway, principal("u", Set.of("a"))))
                .isEqualTo("a");
        assertThat(VaultPerUserCredentialProvider.teamFor(publicGateway, principal("u", Set.of("a", "b"))))
                .isNull();
        GatewayRecord teamGateway = gateway("https://mcp.example.com", "b");
        assertThat(VaultPerUserCredentialProvider.teamFor(teamGateway, principal("u", Set.of("a", "b"))))
                .isEqualTo("b");
    }

    private static Principal principal(String subject, Set<String> teams) {
        return new Principal(subject, CredentialType.API_TOKEN, Set.of("tools.invoke"), teams, false);
    }

    private static GatewayRecord gateway(String url, String team) {
        return new GatewayRecord(
                "g",
                "g",
                url,
                "streamable-http",
                GatewayCredentialResolver.STATIC_BEARER,
                null,
                true,
                team == null ? Visibility.PUBLIC : Visibility.TEAM,
                team,
                "owner",
                Map.of("Authorization", "Bearer static"),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
    }
}
