package icu.funkye.clever.upstream;

import icu.funkye.clever.registry.GatewayRecord;

import java.net.http.HttpRequest;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves explicitly typed, encrypted-at-rest Gateway credentials into outbound headers.
 * Generic addHeaders never gets authority to set protected authentication headers.
 */
public final class GatewayCredentialResolver {
    public static final String STATIC_BEARER = "static-bearer";
    public static final String STATIC_API_KEY = "static-api-key";
    public static final String VAULT_BEARER = "vault-bearer";
    public static final String VAULT_API_KEY = "vault-api-key";

    private GatewayCredentialResolver() {}

    public static void validate(GatewayRecord gateway) {
        if (gateway == null) throw new IllegalArgumentException("Gateway is required");
        String type = normalize(gateway.authType());
        if (STATIC_BEARER.equals(type)) {
            String value = exactCredential(gateway.addHeaders(), "Authorization");
            if (!value.regionMatches(true, 0, "Bearer ", 0, 7)
                    || value.substring(7).trim().isEmpty()) {
                throw new IllegalArgumentException(
                        "static-bearer Gateway requires a non-empty Bearer Authorization credential");
            }
            rejectOtherCredentialHeaders(gateway.addHeaders(), "authorization");
        } else if (STATIC_API_KEY.equals(type)) {
            String value = exactCredential(gateway.addHeaders(), "X-API-Key");
            if (value.isBlank())
                throw new IllegalArgumentException("static-api-key Gateway requires a non-empty X-API-Key credential");
            rejectOtherCredentialHeaders(gateway.addHeaders(), "x-api-key");
        } else if (VAULT_BEARER.equals(type) || VAULT_API_KEY.equals(type)) {
            rejectCredentialHeaders(gateway.addHeaders());
        }
    }

    public static void apply(HttpRequest.Builder builder, GatewayRecord gateway) {
        apply(builder, gateway, Map.of());
    }

    /** Per-user typed credentials take precedence; missing/empty values fall back to encrypted static gateway auth. */
    public static void apply(HttpRequest.Builder builder, GatewayRecord gateway, Map<String, String> perUserHeaders) {
        String type = normalize(gateway.authType());
        Map<String, String> scoped = perUserHeaders == null ? Map.of() : perUserHeaders;
        if (STATIC_BEARER.equals(type)) {
            String value = optionalCredential(scoped, "Authorization");
            if (value == null) {
                validate(gateway);
                value = exactCredential(gateway.addHeaders(), "Authorization");
            }
            if (!value.regionMatches(true, 0, "Bearer ", 0, 7)
                    || value.substring(7).trim().isEmpty())
                throw new IllegalArgumentException(
                        "per-user static-bearer credential must be a non-empty Bearer Authorization value");
            rejectOtherCredentialHeaders(scoped, "authorization");
            builder.setHeader("authorization", value);
        } else if (STATIC_API_KEY.equals(type)) {
            String value = optionalCredential(scoped, "X-API-Key");
            if (value == null) {
                validate(gateway);
                value = exactCredential(gateway.addHeaders(), "X-API-Key");
            }
            if (value.isBlank())
                throw new IllegalArgumentException("per-user static-api-key credential must be non-empty");
            rejectOtherCredentialHeaders(scoped, "x-api-key");
            builder.setHeader("X-API-Key", value);
        } else if (VAULT_BEARER.equals(type)) {
            validate(gateway);
            String value = exactCredential(scoped, "Authorization");
            if (!value.regionMatches(true, 0, "Bearer ", 0, 7)
                    || value.substring(7).trim().isEmpty())
                throw new IllegalArgumentException(
                        "vault-bearer requires a non-empty per-user Bearer Authorization credential");
            rejectOtherCredentialHeaders(scoped, "authorization");
            builder.setHeader("authorization", value);
        } else if (VAULT_API_KEY.equals(type)) {
            validate(gateway);
            String value = exactCredential(scoped, "X-API-Key");
            rejectOtherCredentialHeaders(scoped, "x-api-key");
            builder.setHeader("X-API-Key", value);
        }
    }

    public static boolean isStaticCredential(String authType) {
        String type = normalize(authType);
        return STATIC_BEARER.equals(type) || STATIC_API_KEY.equals(type);
    }

    public static boolean isPerUserCredential(String authType) {
        String type = normalize(authType);
        return VAULT_BEARER.equals(type) || VAULT_API_KEY.equals(type);
    }

    private static String optionalCredential(Map<String, String> headers, String required) {
        String found = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(required)) {
                if (found != null) throw new IllegalArgumentException("Duplicate credential header: " + required);
                found = e.getValue();
            }
        }
        return found == null || found.isBlank() ? null : found.trim();
    }

    private static String exactCredential(Map<String, String> headers, String required) {
        String found = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(required)) {
                if (found != null) throw new IllegalArgumentException("Duplicate credential header: " + required);
                found = e.getValue();
            }
        }
        if (found == null || found.isBlank())
            throw new IllegalArgumentException("Missing Gateway credential header: " + required);
        return found.trim();
    }

    private static void rejectCredentialHeaders(Map<String, String> headers) {
        for (String key : headers.keySet()) {
            String lower = key.toLowerCase(Locale.ROOT);
            if ("authorization".equals(lower) || "x-api-key".equals(lower))
                throw new IllegalArgumentException("Vault-only Gateway must not persist credential header: " + key);
        }
    }

    private static void rejectOtherCredentialHeaders(Map<String, String> headers, String allowedLower) {
        for (String key : headers.keySet()) {
            String lower = key.toLowerCase(Locale.ROOT);
            if (("authorization".equals(lower) || "x-api-key".equals(lower)) && !allowedLower.equals(lower)) {
                throw new IllegalArgumentException("Gateway credential type does not permit header: " + key);
            }
        }
    }

    private static String normalize(String value) {
        return value == null ? "open" : value.trim().toLowerCase(Locale.ROOT);
    }
}
