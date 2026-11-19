package icu.funkye.clever.upstream;

import java.net.URI;
import java.time.Duration;

/** Operator-owned HashiCorp Vault KV v2 settings for per-user non-OAuth credentials. */
public record VaultCredentialSettings(
        boolean enabled,
        URI address,
        String token,
        String namespace,
        String mount,
        String prefix,
        Duration connectTimeout,
        Duration requestTimeout,
        int maxResponseBytes) {

    public VaultCredentialSettings {
        mount = cleanSegment(mount, "mount");
        prefix = cleanPath(prefix, "prefix");
        namespace = namespace == null ? "" : namespace.trim();
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative())
            throw new IllegalArgumentException("Vault connect timeout must be positive");
        if (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative())
            throw new IllegalArgumentException("Vault request timeout must be positive");
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("Vault max response bytes must be positive");
        if (enabled) {
            if (address == null
                    || !("https".equalsIgnoreCase(address.getScheme()) || "http".equalsIgnoreCase(address.getScheme())))
                throw new IllegalArgumentException("CLEVER_VAULT_ADDR must use http or https");
            String rawPath = address.getRawPath();
            if (address.getHost() == null
                    || address.getUserInfo() != null
                    || address.getQuery() != null
                    || address.getFragment() != null
                    || (rawPath != null && !rawPath.isEmpty() && !"/".equals(rawPath)))
                throw new IllegalArgumentException(
                        "CLEVER_VAULT_ADDR must be an origin URL without path, user-info, query, or fragment");
            if (token == null || token.isBlank())
                throw new IllegalArgumentException("CLEVER_VAULT_TOKEN is required when Vault credentials are enabled");
        }
    }

    public static VaultCredentialSettings fromSystem() {
        boolean enabled = bool("CLEVER_VAULT_CREDENTIALS_ENABLED", false);
        String raw = value("CLEVER_VAULT_ADDR", "http://127.0.0.1:8200");
        URI address = enabled ? URI.create(raw.trim()) : URI.create("http://127.0.0.1:8200");
        return new VaultCredentialSettings(
                enabled,
                address,
                icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_VAULT_TOKEN"),
                value("CLEVER_VAULT_NAMESPACE", ""),
                value("CLEVER_VAULT_KV_MOUNT", "secret"),
                value("CLEVER_VAULT_KV_PATH_PREFIX", "contextforge/oauth"),
                Duration.ofMillis(integer("CLEVER_VAULT_CONNECT_TIMEOUT_MS", 3000)),
                Duration.ofMillis(integer("CLEVER_VAULT_REQUEST_TIMEOUT_MS", 5000)),
                integer("CLEVER_VAULT_MAX_RESPONSE_BYTES", 1024 * 1024));
    }

    private static String value(String key, String fallback) {
        String v = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static int integer(String key, int fallback) {
        String v = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        return v == null || v.isBlank() ? fallback : Integer.parseInt(v.trim());
    }

    private static boolean bool(String key, boolean fallback) {
        return parseBooleanSetting(key, icu.funkye.clever.config.RuntimeSettings.getenv(key), fallback);
    }

    static boolean parseBooleanSetting(String key, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(key + " must be true or false");
    }

    private static String cleanSegment(String value, String label) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty() || v.contains("/") || v.contains("\\") || v.contains(".."))
            throw new IllegalArgumentException("Vault " + label + " must be one path segment");
        return v;
    }

    private static String cleanPath(String value, String label) {
        String v = value == null ? "" : value.trim();
        while (v.startsWith("/")) v = v.substring(1);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        if (v.isEmpty() || v.contains("..") || v.contains("\\"))
            throw new IllegalArgumentException("Vault " + label + " must be a safe relative path");
        for (String part : v.split("/"))
            if (part.isBlank())
                throw new IllegalArgumentException("Vault " + label + " contains an empty path segment");
        return v;
    }
}
