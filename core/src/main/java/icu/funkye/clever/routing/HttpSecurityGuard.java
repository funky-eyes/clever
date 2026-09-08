package icu.funkye.clever.routing;

import icu.funkye.clever.config.CleverConfig;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/** Transport-neutral Host/Origin validation used before route dispatch. */
public final class HttpSecurityGuard {
    private static final String APPBRIDGE_SESSION_PREFIX = "/appbridge/sessions/";
    private static final String APPBRIDGE_RPC_SUFFIX = "/rpc";

    private final Set<String> allowedOrigins;
    private final Set<String> allowedHosts;

    public HttpSecurityGuard(CleverConfig config) {
        this(config.allowedOrigins(), config.allowedHosts());
    }

    HttpSecurityGuard(Set<String> allowedOrigins, Set<String> allowedHosts) {
        this.allowedOrigins = Set.copyOf(allowedOrigins == null ? Set.of() : allowedOrigins);
        this.allowedHosts = Set.copyOf(allowedHosts == null ? Set.of() : allowedHosts);
    }

    public GatewayResponse validate(GatewayRequest request) {
        // All supported HTTP adapters preserve duplicate field values. Never choose an arbitrary first Host value:
        // HTTP/3 additionally normalizes :authority into this same Host view, so :authority + regular Host is also
        // rejected here if both are present. This removes proxy/intermediary first-vs-last routing ambiguity.
        if (request.headerValues("host").size() > 1) {
            return GatewayResponse.text(400, "Host must appear at most once");
        }

        // AppBridge session identity is cryptographically opaque but transported in a single MCP-Session-Id field.
        // Netty preserves duplicate HTTP header fields as separate values. Reject ambiguity before routing so HTTP/1,
        // HTTP/2 and HTTP/3 cannot disagree with an intermediary that chooses first-vs-last value semantics.
        if (appBridgeSessionEndpoint(request.path()) && request.headerValues("mcp-session-id").size() > 1) {
            return GatewayResponse.text(400, "Mcp-Session-Id must appear at most once");
        }

        String host = request.header("host");
        if (!allowedHosts.isEmpty() && (host == null || !hostAllowed(host))) {
            return GatewayResponse.text(421, "misdirected request");
        }

        String origin = request.header("origin");
        if (origin == null || origin.isBlank()) return null;
        if (allowedOrigins.contains("*") || allowedOrigins.contains(origin)) return null;
        if ("null".equals(origin)) return GatewayResponse.text(403, "origin not allowed");
        if (sameOrigin(origin, host)) return null;
        return GatewayResponse.text(403, "origin not allowed");
    }

    private static boolean appBridgeSessionEndpoint(String path) {
        if ("/appbridge/sessions".equals(path)) return true;
        if (path == null || !path.startsWith(APPBRIDGE_SESSION_PREFIX) || !path.endsWith(APPBRIDGE_RPC_SUFFIX)) {
            return false;
        }
        String id = path.substring(APPBRIDGE_SESSION_PREFIX.length(), path.length() - APPBRIDGE_RPC_SUFFIX.length());
        return !id.isBlank() && id.indexOf('/') < 0;
    }

    private boolean hostAllowed(String hostHeader) {
        HostPort host = parseHost(hostHeader);
        if (host == null) return false;
        for (String allowed : allowedHosts) {
            if ("*".equals(allowed)) return true;
            HostPort candidate = parseHost(allowed);
            if (candidate != null && host.host().equalsIgnoreCase(candidate.host())
                    && (candidate.port() < 0 || candidate.port() == host.port())) return true;
        }
        return false;
    }

    private static boolean sameOrigin(String origin, String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) return false;
        try {
            URI uri = URI.create(origin);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getFragment() != null) return false;
            HostPort requestHost = parseHost(hostHeader);
            if (requestHost == null || !uri.getHost().equalsIgnoreCase(requestHost.host())) return false;
            int originPort = uri.getPort() >= 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
            int requestPort = requestHost.port();
            return requestPort < 0 ? originPort == 80 || originPort == 443 : requestPort == originPort;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static HostPort parseHost(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) return null;
        try {
            URI uri = URI.create("http://" + hostHeader.trim());
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getPath() == null || !uri.getPath().isEmpty()) {
                return null;
            }
            return new HostPort(uri.getHost().toLowerCase(Locale.ROOT), uri.getPort());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private record HostPort(String host, int port) {}
}
