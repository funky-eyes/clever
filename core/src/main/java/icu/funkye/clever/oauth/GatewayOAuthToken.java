package icu.funkye.clever.oauth;

import java.util.List;

/** User-scoped OAuth credential material for one upstream Gateway. */
public record GatewayOAuthToken(
        String gatewayId,
        String userId,
        String issuer,
        String accessToken,
        String refreshToken,
        String tokenType,
        Long expiresAt,
        List<String> scopes,
        long createdAt,
        long updatedAt,
        String endpointBinding,
        String storageRevision) {

    public GatewayOAuthToken {
        if (gatewayId == null || gatewayId.isBlank()) throw new IllegalArgumentException("gatewayId is required");
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        issuer = issuer == null || issuer.isBlank() ? null : issuer.trim();
        if (accessToken == null || accessToken.isBlank()) throw new IllegalArgumentException("accessToken is required");
        tokenType = tokenType == null || tokenType.isBlank() ? "Bearer" : tokenType.trim();
        scopes = List.copyOf(scopes == null ? List.of() : scopes);
        // A blank revision cannot fence two authorizations, regardless of the store implementation.
        storageRevision = storageRevision == null || storageRevision.isBlank() ? null : storageRevision;
    }

    @Override
    public String toString() {
        return "GatewayOAuthToken[redacted]";
    }

    /** A newly obtained credential has no durable revision until it has been persisted and read back. */
    public GatewayOAuthToken(
            String gatewayId,
            String userId,
            String issuer,
            String accessToken,
            String refreshToken,
            String tokenType,
            Long expiresAt,
            List<String> scopes,
            long createdAt,
            long updatedAt,
            String endpointBinding) {
        this(
                gatewayId,
                userId,
                issuer,
                accessToken,
                refreshToken,
                tokenType,
                expiresAt,
                scopes,
                createdAt,
                updatedAt,
                endpointBinding,
                null);
    }

    /** Legacy records lack a verified endpoint binding and require reauthorization before use. */
    public GatewayOAuthToken(
            String gatewayId,
            String userId,
            String issuer,
            String accessToken,
            String refreshToken,
            String tokenType,
            Long expiresAt,
            List<String> scopes,
            long createdAt,
            long updatedAt) {
        this(
                gatewayId,
                userId,
                issuer,
                accessToken,
                refreshToken,
                tokenType,
                expiresAt,
                scopes,
                createdAt,
                updatedAt,
                null);
    }

    /** Source compatibility for pre-issuer-binding callers. New authorization-code runtime always records issuer when known. */
    public GatewayOAuthToken(
            String gatewayId,
            String userId,
            String accessToken,
            String refreshToken,
            String tokenType,
            Long expiresAt,
            List<String> scopes,
            long createdAt,
            long updatedAt) {
        this(
                gatewayId,
                userId,
                null,
                accessToken,
                refreshToken,
                tokenType,
                expiresAt,
                scopes,
                createdAt,
                updatedAt,
                null);
    }
}
