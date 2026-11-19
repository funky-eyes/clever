package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

public record GatewayRecord(
        String id,
        String name,
        String url,
        String transport,
        String authType,
        JsonNode oauthConfig,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        Map<String, String> addHeaders,
        List<String> removeHeaders,
        long createdAt,
        long updatedAt,
        long version,
        int toolCount,
        int promptCount,
        int resourceCount,
        GatewayMode mode) {

    /** Compatibility constructor for previously persisted/configured Gateways. */
    public GatewayRecord(
            String id,
            String name,
            String url,
            String transport,
            String authType,
            JsonNode oauthConfig,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            Map<String, String> addHeaders,
            List<String> removeHeaders,
            long createdAt,
            long updatedAt,
            long version,
            int toolCount,
            int promptCount,
            int resourceCount) {
        this(
                id,
                name,
                url,
                transport,
                authType,
                oauthConfig,
                enabled,
                visibility,
                teamId,
                ownerId,
                addHeaders,
                removeHeaders,
                createdAt,
                updatedAt,
                version,
                toolCount,
                promptCount,
                resourceCount,
                GatewayMode.CATALOG);
    }

    public GatewayRecord {
        mode = mode == null ? GatewayMode.CATALOG : mode;
        authType = authType == null || authType.isBlank()
                ? "open"
                : authType.trim().toLowerCase(java.util.Locale.ROOT);
        oauthConfig = oauthConfig == null || oauthConfig.isNull() ? null : oauthConfig.deepCopy();
        addHeaders = Map.copyOf(addHeaders == null ? Map.of() : addHeaders);
        removeHeaders = List.copyOf(removeHeaders == null ? List.of() : removeHeaders);
    }

    public GatewayRecord withoutCounts() {
        return new GatewayRecord(
                id,
                name,
                url,
                transport,
                authType,
                oauthConfig,
                enabled,
                visibility,
                teamId,
                ownerId,
                addHeaders,
                removeHeaders,
                createdAt,
                updatedAt,
                version,
                0,
                0,
                0,
                mode);
    }

    public boolean requiresOauthConfiguration() {
        return !enabled && "oauth".equals(authType) && (oauthConfig == null || oauthConfig.isEmpty());
    }
}
