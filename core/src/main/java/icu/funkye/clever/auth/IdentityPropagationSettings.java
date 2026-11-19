package icu.funkye.clever.auth;

import java.util.Locale;
import java.util.Map;

/** Secure-by-default process settings for downstream identity propagation. */
public record IdentityPropagationSettings(boolean mcpMetaEnabled, IdentityPropagationCodec.HeaderMode headerMode) {

    public static final String MCP_META_ENV = "CLEVER_IDENTITY_PROPAGATION_MCP_META";
    public static final String HEADERS_ENV = "CLEVER_IDENTITY_PROPAGATION_HEADERS";

    public IdentityPropagationSettings {
        headerMode = headerMode == null ? IdentityPropagationCodec.HeaderMode.NONE : headerMode;
    }

    public static IdentityPropagationSettings disabled() {
        return new IdentityPropagationSettings(false, IdentityPropagationCodec.HeaderMode.NONE);
    }

    public static IdentityPropagationSettings fromSystem() {
        return fromEnvironment(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static IdentityPropagationSettings fromEnvironment(Map<String, String> environment) {
        boolean meta = booleanValue(environment.get(MCP_META_ENV), false, MCP_META_ENV);
        String raw = environment.get(HEADERS_ENV);
        IdentityPropagationCodec.HeaderMode headers = raw == null || raw.isBlank()
                ? IdentityPropagationCodec.HeaderMode.NONE
                : switch (raw.trim().toLowerCase(Locale.ROOT)) {
                    case "off", "none" -> IdentityPropagationCodec.HeaderMode.NONE;
                    case "clever" -> IdentityPropagationCodec.HeaderMode.CLEVER;
                    case "forwarded", "x-forwarded" -> IdentityPropagationCodec.HeaderMode.FORWARDED_COMPATIBILITY;
                    case "both" -> IdentityPropagationCodec.HeaderMode.BOTH;
                    default ->
                        throw new IllegalArgumentException(
                                HEADERS_ENV + " must be one of off, clever, forwarded, both");
                };
        return new IdentityPropagationSettings(meta, headers);
    }

    public boolean enabled() {
        return mcpMetaEnabled || headerMode != IdentityPropagationCodec.HeaderMode.NONE;
    }

    private static boolean booleanValue(String raw, boolean fallback, String name) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw)) return true;
        if ("false".equalsIgnoreCase(raw)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }
}
