package icu.funkye.clever.oauth;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OAuthDiagnosticRedactionTest {
    @Test
    void credentialAndAuthorizationRecordsDoNotPrintSecrets() {
        var token = new GatewayOAuthToken(
                "gateway", "user", "access-secret", "refresh-secret", "Bearer", 100L, List.of(), 1, 2);
        var exchange = new GatewayOAuthExchangeToken(
                "gateway", "user", "audience-hash", "key-hash", "exchange-secret", 100, 1, 2);
        var state = new GatewayOAuthState(
                "state-hash", "gateway", 1, "user", "client", "pkce-secret", "https://example.test/callback", 100, 1);
        var client = new RegisteredOAuthClient(
                "gateway",
                "https://issuer.test",
                "client",
                "client-secret",
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null,
                null,
                "registration-secret",
                null,
                1,
                2);
        assertThat(token.toString()).doesNotContain("access-secret", "refresh-secret");
        assertThat(exchange.toString()).doesNotContain("exchange-secret");
        assertThat(state.toString()).doesNotContain("pkce-secret");
        assertThat(client.toString()).doesNotContain("client-secret", "registration-secret");
    }
}
