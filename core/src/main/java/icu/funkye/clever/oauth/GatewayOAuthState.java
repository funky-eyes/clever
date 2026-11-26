package icu.funkye.clever.oauth;

/** Durable, single-use Authorization Code transaction. The external random state is stored only as a SHA-256 hash. */
public record GatewayOAuthState(
        String stateHash,
        String gatewayId,
        long gatewayVersion,
        String userId,
        String clientId,
        String codeVerifier,
        String redirectUri,
        String expectedIssuer,
        boolean authorizationResponseIssuerRequired,
        long expiresAt,
        long createdAt) {

    public GatewayOAuthState {
        if (stateHash == null || stateHash.isBlank()) throw new IllegalArgumentException("stateHash is required");
        if (gatewayId == null || gatewayId.isBlank()) throw new IllegalArgumentException("gatewayId is required");
        if (gatewayVersion < 0) throw new IllegalArgumentException("gatewayVersion must not be negative");
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        if (clientId == null || clientId.isBlank()) throw new IllegalArgumentException("clientId is required");
        if (codeVerifier == null || codeVerifier.isBlank())
            throw new IllegalArgumentException("codeVerifier is required");
        if (redirectUri == null || redirectUri.isBlank()) throw new IllegalArgumentException("redirectUri is required");
        if (authorizationResponseIssuerRequired && (expectedIssuer == null || expectedIssuer.isBlank())) {
            throw new IllegalArgumentException(
                    "expectedIssuer is required when authorization response issuer validation is required");
        }
    }

    @Override
    public String toString() {
        return "GatewayOAuthState[redacted]";
    }

    /** Source compatibility for pre-RFC9207 callers/tests; new authorization flows always record discovery issuer data. */
    public GatewayOAuthState(
            String stateHash,
            String gatewayId,
            long gatewayVersion,
            String userId,
            String clientId,
            String codeVerifier,
            String redirectUri,
            long expiresAt,
            long createdAt) {
        this(
                stateHash,
                gatewayId,
                gatewayVersion,
                userId,
                clientId,
                codeVerifier,
                redirectUri,
                null,
                false,
                expiresAt,
                createdAt);
    }
}
