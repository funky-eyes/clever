package icu.funkye.clever.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Optional HMAC authentication and disclosure boundary for Clever-authenticated identity headers.
 *
 * <p>When configured, identity headers and MCP identity metadata are disclosed only to explicitly
 * allowlisted upstream hosts. The signature binds the exact emitted identity header set, request
 * target and issue timestamp; it never signs caller-provided identity material.</p>
 */
public final class IdentityPropagationSigner {
    public static final String SIGNATURE_HEADER = "X-Clever-Identity-Signature";
    public static final String TIMESTAMP_HEADER = "X-Clever-Identity-Timestamp";
    public static final String SECRET_ENV = "CLEVER_IDENTITY_PROPAGATION_SIGNING_SECRET";
    public static final String ALLOWED_HOSTS_ENV = "CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final byte[] secret;
    private final Set<String> allowedHosts;
    private final LongSupplier epochSeconds;

    private IdentityPropagationSigner(byte[] secret, Set<String> allowedHosts, LongSupplier epochSeconds) {
        this.secret = secret == null ? null : secret.clone();
        this.allowedHosts = Set.copyOf(allowedHosts);
        this.epochSeconds = epochSeconds;
    }

    public static IdentityPropagationSigner disabled() {
        return new IdentityPropagationSigner(null, Set.of(), () -> Instant.now().getEpochSecond());
    }

    public static IdentityPropagationSigner fromSystem() {
        return fromEnvironment(icu.funkye.clever.config.RuntimeSettings.getenv(), () -> Instant.now()
                .getEpochSecond());
    }

    /** Programmatic equivalent of the environment configuration, useful for explicit runtime wiring. */
    public static IdentityPropagationSigner configured(String secret, Set<String> allowedHosts) {
        return configured(secret, allowedHosts, () -> Instant.now().getEpochSecond());
    }

    static IdentityPropagationSigner fromEnvironment(Map<String, String> environment, LongSupplier epochSeconds) {
        String rawSecret = environment.get(SECRET_ENV);
        if (rawSecret == null || rawSecret.isBlank()) return disabled();
        Set<String> hosts = parseHosts(environment.get(ALLOWED_HOSTS_ENV));
        if (hosts.isEmpty()) {
            throw new IllegalArgumentException(ALLOWED_HOSTS_ENV + " is required when identity signing is enabled");
        }
        return configured(rawSecret, hosts, epochSeconds);
    }

    static IdentityPropagationSigner forTest(String secret, Set<String> hosts, LongSupplier epochSeconds) {
        return configured(secret, hosts, epochSeconds);
    }

    private static IdentityPropagationSigner configured(String secret, Set<String> hosts, LongSupplier epochSeconds) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(SECRET_ENV + " must contain at least 32 UTF-8 bytes");
        }
        Set<String> normalized = normalizeHosts(hosts);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(ALLOWED_HOSTS_ENV + " must contain at least one host");
        }
        return new IdentityPropagationSigner(secret.getBytes(StandardCharsets.UTF_8), normalized, epochSeconds);
    }

    public boolean enabled() {
        return secret != null;
    }

    /** Disabled signing preserves the existing propagation policy; enabled signing requires an allowlist match. */
    public boolean disclosureAllowed(URI target) {
        if (!enabled()) return true;
        if (target == null || target.getHost() == null) return false;
        String candidate = target.getHost().toLowerCase(Locale.ROOT);
        for (String rule : allowedHosts) {
            if (rule.startsWith("*.")) {
                String suffix = rule.substring(1);
                if (candidate.endsWith(suffix) && candidate.length() > suffix.length()) return true;
            } else if (candidate.equals(rule)) {
                return true;
            }
        }
        return false;
    }

    /** Returns the original immutable identity headers plus timestamp/signature when signing is enabled. */
    public Map<String, String> authenticate(URI target, Map<String, String> identityHeaders) {
        if (identityHeaders == null || identityHeaders.isEmpty()) return Map.of();
        if (!enabled()) return Map.copyOf(identityHeaders);
        if (!disclosureAllowed(target)) return Map.of();
        long issuedAt = epochSeconds.getAsLong();
        if (issuedAt <= 0) throw new IllegalStateException("Identity propagation clock returned an invalid timestamp");
        String timestamp = Long.toString(issuedAt);
        String canonical = canonical(target, timestamp, identityHeaders);
        LinkedHashMap<String, String> result = new LinkedHashMap<>(identityHeaders);
        result.put(TIMESTAMP_HEADER, timestamp);
        result.put(SIGNATURE_HEADER, "v1=" + hmac(secret, canonical));
        return Map.copyOf(result);
    }

    static String canonical(URI target, String timestamp, Map<String, String> identityHeaders) {
        List<Map.Entry<String, String>> sorted = new ArrayList<>(identityHeaders.entrySet());
        sorted.sort(Comparator.comparing(entry -> entry.getKey().toLowerCase(Locale.ROOT)));
        StringBuilder value = new StringBuilder("clever-identity-v2\nPOST\n")
                .append(targetBinding(target))
                .append('\n')
                .append(timestamp);
        for (Map.Entry<String, String> entry : sorted) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (SIGNATURE_HEADER.equalsIgnoreCase(name) || TIMESTAMP_HEADER.equalsIgnoreCase(name)) {
                throw new IllegalArgumentException("Identity headers must not contain signature metadata");
            }
            value.append('\n').append(name).append(':').append(entry.getValue());
        }
        return value.toString();
    }

    private static String targetBinding(URI target) {
        if (target == null || target.getScheme() == null || target.getHost() == null) {
            throw new IllegalArgumentException("Identity propagation target must be an absolute HTTP URI");
        }
        String scheme = target.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("Identity propagation target must use HTTP or HTTPS");
        }
        int port = target.getPort() >= 0 ? target.getPort() : ("https".equals(scheme) ? 443 : 80);
        String path = target.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        String query = target.getRawQuery();
        return scheme + "://" + target.getHost().toLowerCase(Locale.ROOT) + ":" + port + path
                + (query == null ? "" : "?" + query);
    }

    private static String hmac(byte[] secret, String canonical) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return B64.encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/IdentityPropagationSigner.java:155", e);
            throw new IllegalStateException("Unable to sign identity propagation envelope", e);
        }
    }

    private static Set<String> parseHosts(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : raw.split(",")) {
            String normalized = normalizeHost(value);
            if (normalized != null) result.add(normalized);
        }
        return Set.copyOf(result);
    }

    private static Set<String> normalizeHosts(Set<String> values) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : values == null ? Set.<String>of() : values) {
            String normalized = normalizeHost(value);
            if (normalized != null) result.add(normalized);
        }
        return Set.copyOf(result);
    }

    private static String normalizeHost(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("*.")) {
            String suffix = value.substring(2);
            if (!validHostname(suffix))
                throw new IllegalArgumentException("Invalid identity propagation wildcard: " + raw);
            return "*." + suffix;
        }
        if (!validHostname(value)) throw new IllegalArgumentException("Invalid identity propagation host: " + raw);
        return value;
    }

    private static boolean validHostname(String value) {
        if (value.isBlank() || value.length() > 253 || value.startsWith(".") || value.endsWith(".")) return false;
        String[] labels = value.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) return false;
            for (int i = 0; i < label.length(); i++) {
                char ch = label.charAt(i);
                if (!(ch >= 'a' && ch <= 'z') && !(ch >= '0' && ch <= '9') && ch != '-') return false;
            }
        }
        return true;
    }
}
