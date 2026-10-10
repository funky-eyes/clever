package icu.funkye.clever.routing;

/** Shared request-path semantics for routing and path-sensitive security predicates. */
final class RequestPathSemantics {
    private RequestPathSemantics() {}

    /**
     * Match Router's historical behavior: blank paths map to root and exactly one trailing slash is ignored.
     * Deliberately do not collapse repeated separators, resolve dot segments, or perform percent decoding here;
     * transport adapters own URI decoding and Router must not silently broaden the set of routable paths.
     */
    static String normalizeForRouting(String path) {
        if (path == null || path.isBlank()) return "/";
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }
}
