package icu.funkye.clever.mcpapps;

/** Short-lived AppBridge security binding. The MCP session id is a host correlation value, not legacy MCP state. */
public record AppBridgeSession(
        String id,
        String principalSubject,
        String workloadId,
        String mcpSessionId,
        String serverId,
        String resourceUri,
        long createdAt,
        long expiresAt,
        AppBridgeLifecycleState lifecycleState) {

    public AppBridgeSession {
        if (lifecycleState == null) throw new IllegalArgumentException("AppBridge lifecycle state is required");
    }

    /** Compatibility constructor for human-only sessions and pre-workload test fixtures. */
    public AppBridgeSession(
            String id,
            String principalSubject,
            String mcpSessionId,
            String serverId,
            String resourceUri,
            long createdAt,
            long expiresAt,
            AppBridgeLifecycleState lifecycleState) {
        this(id, principalSubject, null, mcpSessionId, serverId, resourceUri, createdAt, expiresAt, lifecycleState);
    }

    AppBridgeSession withLifecycleState(AppBridgeLifecycleState state) {
        return new AppBridgeSession(
                id, principalSubject, workloadId, mcpSessionId, serverId, resourceUri, createdAt, expiresAt, state);
    }
}
