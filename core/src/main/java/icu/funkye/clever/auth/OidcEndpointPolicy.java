package icu.funkye.clever.auth;

import java.net.IDN;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Trust policy for endpoints learned dynamically from OIDC discovery metadata. */
final class OidcEndpointPolicy {
    private OidcEndpointPolicy() {}

    static Set<String> normalizeAllowedHosts(Set<String> configured) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : configured) result.add(normalizeConfiguredHost(value));
        return Set.copyOf(result);
    }

    static boolean trustedDiscoveredJwksHost(URI issuer, URI jwks, Set<String> allowedHosts) {
        String issuerHost = normalizeUriHost(issuer);
        String jwksHost = normalizeUriHost(jwks);
        return issuerHost.equals(jwksHost) || allowedHosts.contains(jwksHost);
    }

    static String normalizeConfiguredHost(String value) {
        if (value == null) throw new IllegalArgumentException("OIDC JWKS allowlist host must not be null");
        String host = value.trim();
        if (host.isEmpty() || host.contains("/") || host.contains("@") || host.contains("?") || host.contains("#")) {
            throw new IllegalArgumentException(
                    "CLEVER_OIDC_ALLOWED_JWKS_HOSTS entries must be exact host names or IP literals");
        }
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        return normalizeHost(host);
    }

    private static String normalizeUriHost(URI uri) {
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("OIDC endpoint has no host");
        return normalizeHost(host);
    }

    private static String normalizeHost(String value) {
        String host = value;
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isBlank()) throw new IllegalArgumentException("OIDC endpoint host must not be blank");
        // URI#getHost returns IPv6 literals without brackets. IDN only applies to DNS names.
        if (host.indexOf(':') >= 0) return host.toLowerCase(Locale.ROOT);
        return IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
    }
}
