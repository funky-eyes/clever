package icu.funkye.clever.oauth;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayOAuthApiTest {
    @Test
    void registeredClientJsonNeverReturnsDcrSecrets() {
        RegisteredOAuthClient client = new RegisteredOAuthClient(
                "gateway-1",
                "https://issuer.example",
                "client-1",
                "super-secret",
                List.of("https://clever.example/oauth/callback"),
                List.of("authorization_code", "refresh_token"),
                List.of("code"),
                List.of("mcp:read"),
                "client_secret_basic",
                "https://issuer.example/register/client-1",
                "registration-secret",
                null,
                1,
                2);

        String json = GatewayOAuthApi.registeredClientJson(RegisteredOAuthClientMetadata.from(client))
                .toString();
        assertThat(json)
                .contains("\"client_secret_set\":true", "\"registration_access_token_set\":true")
                .doesNotContain(
                        "super-secret", "registration-secret", "client_secret\":", "registration_access_token\":");
        assertThat(client.toString()).contains("<redacted>").doesNotContain("super-secret", "registration-secret");
    }

    @Test
    void registeredClientAdminRejectsNarrowedOrNonAdminIdentity() {
        Principal teamNarrowedAdminToken =
                new Principal("admin", CredentialType.API_TOKEN, Set.of("*"), Map.of(), Set.of("team-1"), false);
        assertThat(GatewayOAuthApi.registeredClientAdminDenied(teamNarrowedAdminToken, "admin.oauth_clients:read")
                        .status())
                .isEqualTo(403);

        Principal ordinarySession = new Principal(
                "user", CredentialType.SESSION, Set.of("admin.oauth_clients:read"), Map.of(), Set.of("team-1"), false);
        assertThat(GatewayOAuthApi.registeredClientAdminDenied(ordinarySession, "admin.oauth_clients:read")
                        .status())
                .isEqualTo(403);
    }

    @Test
    void registeredClientAdminAcceptsUnnarrowedAdminPermission() {
        Principal adminToken = new Principal(
                "admin", CredentialType.API_TOKEN, Set.of("admin.oauth_clients:read"), Map.of(), null, true);
        assertThat(GatewayOAuthApi.registeredClientAdminDenied(adminToken, "admin.oauth_clients:read"))
                .isNull();
        assertThat(GatewayOAuthApi.registeredClientAdminDenied(adminToken, "admin.oauth_clients:delete")
                        .status())
                .isEqualTo(403);
    }

    @Test
    void registeredClientListProjectionDoesNotDuplicateEntries() {
        RegisteredOAuthClient one = new RegisteredOAuthClient(
                "gateway-1",
                "https://issuer.example",
                "client-1",
                "secret-1",
                List.of("https://clever.example/oauth/callback"),
                List.of("authorization_code"),
                List.of("code"),
                List.of("mcp:read"),
                "client_secret_basic",
                null,
                null,
                null,
                1,
                2);
        RegisteredOAuthClient two = new RegisteredOAuthClient(
                "gateway-2",
                "https://issuer.example",
                "client-2",
                "secret-2",
                List.of("https://clever.example/oauth/callback"),
                List.of("authorization_code"),
                List.of("code"),
                List.of("mcp:read"),
                "client_secret_basic",
                null,
                null,
                null,
                1,
                2);

        var projected = GatewayOAuthApi.registeredClientsJson(
                List.of(RegisteredOAuthClientMetadata.from(one), RegisteredOAuthClientMetadata.from(two)));

        assertThat(projected).hasSize(2);
        assertThat(projected.get(0).path("client_id").asText()).isEqualTo("client-1");
        assertThat(projected.get(1).path("client_id").asText()).isEqualTo("client-2");
    }

    @Test
    void tokenExchangeFetchToolsUsesOnDemandRefreshInsteadOfInteractiveAuthorizationStatus() {
        var json = JsonMapper.builderWithJackson2Defaults().build().createObjectNode();
        json.put("grant_type", "token-exchange");
        GatewayRecord tokenExchange = gateway("tx", json);
        assertThat(GatewayOAuthApi.gatewayGrantType(tokenExchange)).isEqualTo("token-exchange");
        assertThat(GatewayOAuthApi.requiresStoredAuthorization(tokenExchange)).isFalse();

        var authCodeJson = JsonMapper.builderWithJackson2Defaults().build().createObjectNode();
        authCodeJson.put("grant_type", "authorization_code");
        GatewayRecord authCode = gateway("code", authCodeJson);
        assertThat(GatewayOAuthApi.requiresStoredAuthorization(authCode)).isTrue();
    }

    private static GatewayRecord gateway(String id, tools.jackson.databind.JsonNode oauthConfig) {
        return new GatewayRecord(
                id,
                id,
                "https://mcp.example/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauthConfig,
                true,
                Visibility.PRIVATE,
                null,
                "alice",
                Map.of(),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
    }
}
