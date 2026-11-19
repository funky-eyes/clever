package icu.funkye.clever.upstream;

import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class VaultOnlyCredentialModeTest {
    @Test
    void vaultBearerRequiresPerUserCredentialAndNeverPersistsFallbackSecret() {
        GatewayRecord gateway = gateway(GatewayCredentialResolver.VAULT_BEARER, Map.of());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("https://example.com"));
        GatewayCredentialResolver.apply(builder, gateway, Map.of("Authorization", "Bearer per-user"));
        assertThat(builder.build().headers().firstValue("Authorization")).contains("Bearer per-user");

        assertThatThrownBy(() -> GatewayCredentialResolver.apply(
                        HttpRequest.newBuilder(URI.create("https://example.com")), gateway, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Missing Gateway credential header: Authorization");

        assertThatThrownBy(() -> GatewayCredentialResolver.validate(
                        gateway(GatewayCredentialResolver.VAULT_BEARER, Map.of("Authorization", "Bearer static"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not persist credential header");
    }

    @Test
    void vaultApiKeyRejectsMismatchedProtectedCredential() {
        GatewayRecord gateway = gateway(GatewayCredentialResolver.VAULT_API_KEY, Map.of());
        assertThatThrownBy(() -> GatewayCredentialResolver.apply(
                        HttpRequest.newBuilder(URI.create("https://example.com")),
                        gateway,
                        Map.of("X-API-Key", "per-user", "Authorization", "Bearer smuggled")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not permit header: Authorization");
    }

    private static GatewayRecord gateway(String authType, Map<String, String> headers) {
        long now = System.currentTimeMillis();
        return new GatewayRecord(
                "g1",
                "gateway",
                "https://example.com",
                "streamable-http",
                authType,
                null,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                headers,
                List.of(),
                now,
                now,
                0,
                0,
                0,
                0);
    }
}
