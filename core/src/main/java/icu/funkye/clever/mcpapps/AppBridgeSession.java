package icu.funkye.clever.mcpapps;

/** Short-lived AppBridge security binding. The MCP session id is a host correlation value, not legacy MCP state. */
public record AppBridgeSession(
        String id,
        String principalSubject,
        String mcpSessionId,
        String serverId,
        String resourceUri,
        long createdAt,
        long expiresAt) {
}
