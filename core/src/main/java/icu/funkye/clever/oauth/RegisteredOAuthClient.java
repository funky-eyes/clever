package icu.funkye.clever.oauth;

import java.util.List;

/** Durable Dynamic Client Registration result. Secret fields are encrypted by the concrete store. */
public record RegisteredOAuthClient(
        String gatewayId,
        String issuer,
        String clientId,
        String clientSecret,
        List<String> redirectUris,
        List<String> grantTypes,
        List<String> responseTypes,
        List<String> scopes,
        String tokenEndpointAuthMethod,
        String registrationClientUri,
        String registrationAccessToken,
        Long clientSecretExpiresAt,
        long createdAt,
        long updatedAt) {

    public RegisteredOAuthClient {
        if (gatewayId == null || gatewayId.isBlank()) throw new IllegalArgumentException("gatewayId is required");
        if (issuer == null || issuer.isBlank()) throw new IllegalArgumentException("issuer is required");
        if (clientId == null || clientId.isBlank()) throw new IllegalArgumentException("clientId is required");
        redirectUris = List.copyOf(redirectUris == null ? List.of() : redirectUris);
        grantTypes = List.copyOf(grantTypes == null ? List.of() : grantTypes);
        responseTypes = List.copyOf(responseTypes == null ? List.of() : responseTypes);
        scopes = List.copyOf(scopes == null ? List.of() : scopes);
        tokenEndpointAuthMethod = tokenEndpointAuthMethod == null || tokenEndpointAuthMethod.isBlank()
                ? "client_secret_basic"
                : tokenEndpointAuthMethod;
    }

    public boolean clientSecretExpired(long nowEpochSeconds) {
        return clientSecretExpiresAt != null && clientSecretExpiresAt > 0 && clientSecretExpiresAt <= nowEpochSeconds;
    }

    @Override
    public String toString() {
        return "RegisteredOAuthClient[gatewayId=" + gatewayId + ", issuer=" + issuer + ", clientId=" + clientId
                + ", clientSecret=<redacted>, redirectUris=" + redirectUris + ", grantTypes=" + grantTypes
                + ", responseTypes=" + responseTypes + ", scopes=" + scopes + ", tokenEndpointAuthMethod="
                + tokenEndpointAuthMethod + ", registrationClientUri=" + registrationClientUri
                + ", registrationAccessToken=<redacted>, clientSecretExpiresAt=" + clientSecretExpiresAt
                + ", createdAt=" + createdAt + ", updatedAt=" + updatedAt + "]";
    }
}
