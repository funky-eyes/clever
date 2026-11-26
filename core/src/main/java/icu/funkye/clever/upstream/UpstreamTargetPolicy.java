package icu.funkye.clever.upstream;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Runtime outbound-target validation for registered upstream MCP endpoints.
 *
 * <p>The policy resolves the hostname on every invocation and rejects special/private address classes unless
 * explicitly allowed. This closes straightforward SSRF and catches mixed public/private DNS answers. Java's
 * built-in HttpClient performs its own DNS lookup when connecting, however, so this class is intentionally not
 * described as DNS pinning; a future Netty upstream transport should connect to a validated resolved address while
 * retaining the original hostname for SNI/Host to eliminate that final DNS-rebinding TOCTOU window.</p>
 */
public final class UpstreamTargetPolicy {
    private final Set<String> allowedPrivateHosts;
    private final boolean allowPrivateNetworks;

    public UpstreamTargetPolicy(Set<String> allowedPrivateHosts, boolean allowPrivateNetworks) {
        this.allowedPrivateHosts = Set.copyOf(allowedPrivateHosts == null ? Set.of() : allowedPrivateHosts).stream()
                .map(UpstreamTargetPolicy::canonicalHostPattern)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.allowPrivateNetworks = allowPrivateNetworks;
    }

    /** Applies the same SSRF policy to non-HTTP upstreams addressed as host + port, such as gRPC. */
    public void validateHostPort(String host, int port) {
        resolveHostPort(host, port);
    }

    /** Returns the exact addresses that passed policy so transports can pin the connection and avoid DNS rebinding. */
    public ValidatedHostPort resolveHostPort(String host, int port) {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("Upstream host is required");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Upstream port must be between 1 and 65535");
        String value = canonicalHost(host);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == '\\' || c == '@' || c == '?' || c == '#') {
                throw new IllegalArgumentException("Upstream host is invalid");
            }
        }
        boolean explicitlyAllowed = matchesAllowedPrivateHost(value);
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(unbracket(value));
        } catch (UnknownHostException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/UpstreamTargetPolicy.java:52", e);
            throw new IllegalArgumentException("Upstream host could not be resolved", e);
        }
        if (addresses.length == 0) throw new IllegalArgumentException("Upstream host resolved to no addresses");
        for (InetAddress address : addresses) {
            AddressClass addressClass = classify(address);
            if (addressClass == AddressClass.PUBLIC) continue;
            if (addressClass == AddressClass.UNROUTABLE)
                throw new IllegalArgumentException("Upstream host resolves to an unroutable address");
            if (addressClass == AddressClass.EXPLICIT_ONLY && !explicitlyAllowed) {
                throw new IllegalArgumentException("Upstream host requires an exact private-host allowlist entry");
            }
            if (addressClass == AddressClass.PRIVATE && !allowPrivateNetworks && !explicitlyAllowed) {
                throw new IllegalArgumentException("Upstream host resolves to a private address that is not allowed");
            }
        }
        return new ValidatedHostPort(value, port, List.of(addresses));
    }

    public URI validate(String value) {
        return validate(value, false, -1);
    }

    /**
     * Validates an MCP gateway endpoint, allowing loopback targets for local and sidecar gateways unless they
     * target Clever's own TCP listener. Other upstream URL paths continue to use {@link #validate(String)} and its
     * strict policy.
     */
    public URI validateMcpGatewayUrl(String value, int cleverTcpPort) {
        return validate(value, true, cleverTcpPort);
    }

    private URI validate(String value, boolean allowLoopback, int cleverTcpPort) {
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/UpstreamTargetPolicy.java:90", e);
            throw new IllegalArgumentException("MCP gateway URL is invalid", e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!("http".equals(scheme) || "https".equals(scheme))) {
            throw new IllegalArgumentException("MCP gateway URL must use http or https");
        }
        if (!uri.isAbsolute() || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("MCP gateway URL must be absolute and contain a host");
        }
        if (uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("MCP gateway URL must not contain user-info or fragment");
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("MCP gateway URL contains an invalid port");
        }
        int targetPort = uri.getPort() < 0 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();

        String host = canonicalHost(uri.getHost());
        boolean explicitlyAllowed = matchesAllowedPrivateHost(host);
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(unbracket(host));
        } catch (UnknownHostException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/UpstreamTargetPolicy.java:115", e);
            throw new IllegalArgumentException("MCP gateway host could not be resolved", e);
        }
        if (addresses.length == 0) throw new IllegalArgumentException("MCP gateway host resolved to no addresses");

        for (InetAddress address : addresses) {
            if (allowLoopback && address.isLoopbackAddress()) {
                if (cleverTcpPort > 0 && targetPort == cleverTcpPort) {
                    throw new IllegalArgumentException("MCP gateway URL must not target Clever's TCP listener");
                }
                continue;
            }
            AddressClass addressClass = classify(address);
            if (addressClass == AddressClass.PUBLIC) continue;
            if (addressClass == AddressClass.UNROUTABLE) {
                throw new IllegalArgumentException(
                        "MCP gateway host resolves to an unroutable address: " + address.getHostAddress());
            }
            if (addressClass == AddressClass.EXPLICIT_ONLY && !explicitlyAllowed) {
                throw new IllegalArgumentException(
                        "MCP gateway host resolves to a loopback/link-local/special address; "
                                + "an exact private-host allowlist entry is required: " + address.getHostAddress());
            }
            if (addressClass == AddressClass.PRIVATE && !allowPrivateNetworks && !explicitlyAllowed) {
                throw new IllegalArgumentException("MCP gateway host resolves to a private address; "
                        + "configure CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS or CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS: "
                        + address.getHostAddress());
            }
        }
        return uri;
    }

    private boolean matchesAllowedPrivateHost(String host) {
        for (String pattern : allowedPrivateHosts) {
            if (pattern.startsWith("*.")) {
                String suffix = pattern.substring(1); // includes the leading dot
                if (host.endsWith(suffix) && host.length() > suffix.length()) return true;
            } else if (pattern.equals(host)) {
                return true;
            }
        }
        return false;
    }

    static AddressClass classify(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isMulticastAddress()) return AddressClass.UNROUTABLE;
        if (address.isLoopbackAddress() || address.isLinkLocalAddress()) return AddressClass.EXPLICIT_ONLY;
        if (address.isSiteLocalAddress()) return AddressClass.PRIVATE;
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address && bytes.length == 4) {
            int a = bytes[0] & 0xff;
            int b = bytes[1] & 0xff;
            int c = bytes[2] & 0xff;
            if (a == 0 || a >= 224) return AddressClass.UNROUTABLE;
            if (a == 10 || a == 127) return a == 127 ? AddressClass.EXPLICIT_ONLY : AddressClass.PRIVATE;
            if (a == 100 && b >= 64 && b <= 127) return AddressClass.PRIVATE; // RFC 6598 CGNAT
            if (a == 169 && b == 254) return AddressClass.EXPLICIT_ONLY;
            if (a == 172 && b >= 16 && b <= 31) return AddressClass.PRIVATE;
            if (a == 192 && b == 168) return AddressClass.PRIVATE;
            if (a == 192 && b == 0 && (c == 0 || c == 2)) return AddressClass.EXPLICIT_ONLY;
            if (a == 192 && b == 88 && c == 99) return AddressClass.EXPLICIT_ONLY;
            if (a == 198 && (b == 18 || b == 19)) return AddressClass.EXPLICIT_ONLY;
            if (a == 198 && b == 51 && c == 100) return AddressClass.EXPLICIT_ONLY;
            if (a == 203 && b == 0 && c == 113) return AddressClass.EXPLICIT_ONLY;
            return AddressClass.PUBLIC;
        }
        if (address instanceof Inet6Address && bytes.length == 16) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            if ((first & 0xfe) == 0xfc) return AddressClass.PRIVATE; // RFC 4193 ULA fc00::/7
            if (first == 0xfe && (second & 0xc0) == 0x80) return AddressClass.EXPLICIT_ONLY; // fe80::/10
            if (first == 0xff) return AddressClass.UNROUTABLE;
            if (first == 0x20 && second == 0x01 && (bytes[2] & 0xff) == 0x0d && (bytes[3] & 0xff) == 0xb8) {
                return AddressClass.EXPLICIT_ONLY; // documentation prefix 2001:db8::/32
            }
            return AddressClass.PUBLIC;
        }
        return AddressClass.EXPLICIT_ONLY;
    }

    private static String canonicalHostPattern(String pattern) {
        if (pattern == null || pattern.isBlank())
            throw new IllegalArgumentException("Empty upstream private-host pattern");
        String value = pattern.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("*.")) return "*." + canonicalHost(value.substring(2));
        return canonicalHost(value);
    }

    private static String canonicalHost(String host) {
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.length() >= 2 && value.charAt(0) == '[' && value.charAt(value.length() - 1) == ']') {
            value = value.substring(1, value.length() - 1);
        }
        while (value.endsWith(".") && value.length() > 1) value = value.substring(0, value.length() - 1);
        return value;
    }

    private static String unbracket(String host) {
        return host.length() >= 2 && host.charAt(0) == '[' && host.charAt(host.length() - 1) == ']'
                ? host.substring(1, host.length() - 1)
                : host;
    }

    public record ValidatedHostPort(String host, int port, List<InetAddress> addresses) {
        public ValidatedHostPort {
            addresses = List.copyOf(addresses);
        }
    }

    enum AddressClass {
        PUBLIC,
        PRIVATE,
        EXPLICIT_ONLY,
        UNROUTABLE
    }
}
