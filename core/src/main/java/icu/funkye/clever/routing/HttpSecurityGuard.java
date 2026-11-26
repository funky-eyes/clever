package icu.funkye.clever.routing;

import icu.funkye.clever.config.CleverConfig;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Transport-neutral Host/Origin and singleton security-header validation used before route dispatch. */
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
        return validate(request, null);
    }

    /**
     * Validate wire-level HTTP security invariants. requestScheme is the scheme of the transport that delivered the
     * request (http or https); callers that cannot prove it must pass null, which disables implicit same-origin
     * authorization and leaves only the explicit CLEVER_ALLOWED_ORIGINS policy.
     */
    public GatewayResponse validate(GatewayRequest request, String requestScheme) {
        // All supported HTTP adapters preserve duplicate field values. Headers that select routing, browser origin,
        // or either authenticated security principal are singleton inputs; never let downstream code silently choose
        // the first value while an intermediary/WAF might choose the last one.
        GatewayResponse duplicate = rejectDuplicate(request, "host", "Host");
        if (duplicate != null) return duplicate;
        duplicate = rejectDuplicate(request, "authorization", "Authorization");
        if (duplicate != null) return duplicate;
        duplicate = rejectDuplicate(request, "clever-workload-authorization", "Clever-Workload-Authorization");
        if (duplicate != null) return duplicate;
        duplicate = rejectDuplicate(request, "origin", "Origin");
        if (duplicate != null) return duplicate;

        // AppBridge session identity is cryptographically opaque but transported in a single MCP-Session-Id field.
        // Reject ambiguity only on the custom AppBridge endpoints; current core MCP transport intentionally ignores
        // legacy session headers and must not gain new semantics here.
        if (appBridgeSessionEndpoint(request.path())
                && request.headerValues("mcp-session-id").size() > 1) {
            return GatewayResponse.problem(
                    400, "duplicate_header", "Bad Request", "Mcp-Session-Id must appear at most once");
        }

        String host = request.header("host");
        // Host is routing/security metadata even when no allowlist is configured. Never allow malformed authorities to
        // reach plugins/handlers just because CLEVER_ALLOWED_HOSTS is empty; an upstream proxy may have parsed them
        // under
        // different rules. A non-null scheme means this is a real network request rather than a transport-free unit
        // call,
        // so require the Host/:authority view there as well.
        if (requestScheme != null && host == null) {
            return GatewayResponse.problem(400, "host_required", "Bad Request", "Host header required");
        }
        if (host != null && parseHost(host) == null) {
            return GatewayResponse.problem(400, "invalid_host", "Bad Request", "Invalid Host header");
        }
        if (!allowedHosts.isEmpty() && (host == null || !hostAllowed(host))) {
            return GatewayResponse.problem(
                    421, "misdirected_request", "Misdirected Request", "Request Host is not allowed");
        }

        String origin = request.header("origin");
        if (origin != null && !origin.isBlank()) {
            // Optional whitespace around an HTTP field value is transport syntax, not part of the serialized Origin.
            // Normalize it before all policy checks so Netty/proxy whitespace handling cannot change an opaque origin
            // into
            // a wildcard-authorized value.
            origin = origin.trim();
            // An opaque browser origin (sandboxed iframe, data/file URL, etc.) has no trustworthy origin tuple to
            // compare.
            // It must remain rejected even when the administrator uses '*' for ordinary network origins.
            if ("null".equals(origin)) {
                return GatewayResponse.problem(403, "origin_not_allowed", "Forbidden", "origin not allowed");
            }
            // The policy model authorizes one origin tuple. RFC 6454 permits an Origin field to carry an origin-list,
            // but
            // treating that semantic list as one wildcard-authorized string would reintroduce multi-value ambiguity
            // after
            // the duplicate-header check. Reject lists and malformed pseudo-origins before consulting '*' or exact
            // values.
            if (!validSerializedOrigin(origin)) {
                return GatewayResponse.problem(400, "invalid_origin", "Bad Request", "invalid Origin");
            }
            if (!(allowedOrigins.contains("*")
                    || allowedOrigins.contains(origin)
                    || sameOrigin(origin, host, requestScheme))) {
                return GatewayResponse.problem(403, "origin_not_allowed", "Forbidden", "origin not allowed");
            }
        }

        // AppBridge create/RPC bodies are JSON by definition. Content-Type is representation metadata, not a list
        // field:
        // choosing one value from duplicate fields (or accepting malformed parameters that another HTTP stack parses
        // differently) can make a proxy/WAF and Clever disagree about the same bytes. Validate raw and post-plugin
        // requests through this same strict media-type parser.
        if ("POST".equals(request.method()) && appBridgeSessionEndpoint(request.path())) {
            List<String> contentTypes = request.headerValues("content-type");
            if (contentTypes.size() != 1 || !HttpMediaTypes.isApplicationJson(contentTypes.getFirst())) {
                return GatewayResponse.problem(
                        415,
                        "unsupported_media_type",
                        "Unsupported Media Type",
                        "AppBridge requests must use application/json");
            }
        }
        return null;
    }

    private static GatewayResponse rejectDuplicate(GatewayRequest request, String headerName, String displayName) {
        return request.headerValues(headerName).size() > 1
                ? GatewayResponse.problem(
                        400, "duplicate_header", "Bad Request", displayName + " must appear at most once")
                : null;
    }

    private static boolean appBridgeSessionEndpoint(String path) {
        String normalized = RequestPathSemantics.normalizeForRouting(path);
        if ("/appbridge/sessions".equals(normalized)) return true;
        if (!normalized.startsWith(APPBRIDGE_SESSION_PREFIX) || !normalized.endsWith(APPBRIDGE_RPC_SUFFIX)) {
            return false;
        }
        String id = normalized.substring(
                APPBRIDGE_SESSION_PREFIX.length(), normalized.length() - APPBRIDGE_RPC_SUFFIX.length());
        return !id.isBlank() && id.indexOf('/') < 0;
    }

    private boolean hostAllowed(String hostHeader) {
        HostPort host = parseHost(hostHeader);
        if (host == null) return false;
        for (String allowed : allowedHosts) {
            if ("*".equals(allowed)) return true;
            HostPort candidate = parseHost(allowed);
            if (candidate != null
                    && host.host().equalsIgnoreCase(candidate.host())
                    && (candidate.port() < 0 || candidate.port() == host.port())) return true;
        }
        return false;
    }

    private static boolean validSerializedOrigin(String origin) {
        try {
            URI uri = URI.create(origin);
            if (uri.getScheme() == null
                    || uri.getScheme().isBlank()
                    || uri.getHost() == null
                    || uri.getHost().isBlank()
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                return false;
            }
            String path = uri.getRawPath();
            if (path != null && !path.isEmpty()) return false;
            String authority = uri.getRawAuthority();
            if (authority == null || authority.isBlank() || authority.endsWith(":")) return false;
            return uri.getPort() <= 65_535;
        } catch (IllegalArgumentException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/routing/HttpSecurityGuard.java:160", ignored);
            return false;
        }
    }

    private static boolean sameOrigin(String origin, String hostHeader, String requestScheme) {
        if (hostHeader == null || hostHeader.isBlank() || requestScheme == null) return false;
        String effectiveScheme = requestScheme.trim().toLowerCase(Locale.ROOT);
        if (!("http".equals(effectiveScheme) || "https".equals(effectiveScheme))) return false;
        try {
            URI uri = URI.create(origin);
            String originScheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!effectiveScheme.equals(originScheme)
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null) return false;
            HostPort requestHost = parseHost(hostHeader);
            if (requestHost == null || !uri.getHost().equalsIgnoreCase(requestHost.host())) return false;
            int defaultPort = "https".equals(effectiveScheme) ? 443 : 80;
            int originPort = uri.getPort() >= 0 ? uri.getPort() : defaultPort;
            int requestPort = requestHost.port() >= 0 ? requestHost.port() : defaultPort;
            return requestPort == originPort;
        } catch (IllegalArgumentException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/routing/HttpSecurityGuard.java:184", ignored);
            return false;
        }
    }

    private static HostPort parseHost(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) return null;
        try {
            String value = hostHeader.trim();
            URI uri = URI.create("http://" + value);
            String authority = uri.getRawAuthority();
            if (uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getPath() == null
                    || !uri.getPath().isEmpty()
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || uri.getPort() > 65_535
                    || authority == null
                    || authority.isBlank()
                    || authority.endsWith(":")) {
                return null;
            }
            return new HostPort(uri.getHost().toLowerCase(Locale.ROOT), uri.getPort());
        } catch (IllegalArgumentException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/routing/HttpSecurityGuard.java:210", ignored);
            return null;
        }
    }

    private record HostPort(String host, int port) {}
}
