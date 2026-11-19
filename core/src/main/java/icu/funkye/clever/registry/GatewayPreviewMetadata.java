package icu.funkye.clever.registry;

/**
 * Non-secret, immutable Gateway authorization projection for Tool Preview.
 *
 * <p>Deliberately excludes URLs, transport settings, OAuth configuration,
 * static headers and other secrets. A preview can authorize and describe
 * a registered Gateway without decrypting those fields.</p>
 */
public record GatewayPreviewMetadata(
        String id,
        String name,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long version,
        GatewayMode mode) {
    public GatewayPreviewMetadata(
            String id,
            String name,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            long version) {
        this(id, name, enabled, visibility, teamId, ownerId, version, GatewayMode.CATALOG);
    }

    public GatewayPreviewMetadata {
        mode = mode == null ? GatewayMode.CATALOG : mode;
    }

    public static GatewayPreviewMetadata from(GatewayRecord gateway) {
        return new GatewayPreviewMetadata(
                gateway.id(),
                gateway.name(),
                gateway.enabled(),
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                gateway.version(),
                gateway.mode());
    }
}
