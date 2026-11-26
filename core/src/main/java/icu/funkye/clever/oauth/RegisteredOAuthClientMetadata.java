package icu.funkye.clever.oauth;

import java.util.List;

/** Non-secret projection of a durable DCR client for management APIs and diagnostics. */
public record RegisteredOAuthClientMetadata(
        String gatewayId,
        String issuer,
        String clientId,
        boolean clientSecretSet,
        List<String> redirectUris,
        List<String> grantTypes,
        List<String> responseTypes,
        List<String> scopes,
        String tokenEndpointAuthMethod,
        String registrationClientUri,
        boolean registrationAccessTokenSet,
        Long clientSecretExpiresAt,
        long createdAt,
        long updatedAt) {

    public RegisteredOAuthClientMetadata {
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

    public static RegisteredOAuthClientMetadata from(RegisteredOAuthClient client) {
        return new RegisteredOAuthClientMetadata(
                client.gatewayId(),
                client.issuer(),
                client.clientId(),
                client.clientSecret() != null && !client.clientSecret().isBlank(),
                client.redirectUris(),
                client.grantTypes(),
                client.responseTypes(),
                client.scopes(),
                client.tokenEndpointAuthMethod(),
                client.registrationClientUri(),
                client.registrationAccessToken() != null
                        && !client.registrationAccessToken().isBlank(),
                client.clientSecretExpiresAt(),
                client.createdAt(),
                client.updatedAt());
    }
}
