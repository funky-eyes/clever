package icu.funkye.clever.oauth;

/**
 * Durable RFC 8693 token-exchange cache entry. Key material is pre-hashed by the runtime so subject tokens,
 * client secrets and other exchange credentials never need to be persisted as lookup keys.
 */
public record GatewayOAuthExchangeToken(
        String gatewayId,
        String userId,
        String audienceHash,
        String exchangeKeyHash,
        String accessToken,
        long expiresAt,
        long createdAt,
        long updatedAt) {
    @Override
    public String toString() {
        return "GatewayOAuthExchangeToken[redacted]";
    }
}
