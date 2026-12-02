package icu.funkye.clever.server;

import io.netty.handler.codec.http.QueryStringDecoder;

/** Shared request-target parsing for HTTP/1.x, HTTP/2, and HTTP/3 adapters. */
final class RequestTargetParser {
    private RequestTargetParser() {}

    static Parsed parse(String requestTarget) {
        // URI fragments are not part of an HTTP request target. QueryStringDecoder treats '#' as a path terminator,
        // which would otherwise let a non-conformant target such as /mcp#x route as /mcp. Reject it before decoding so
        // reverse proxies, security policy, and Clever cannot disagree about the resource being addressed.
        if (requestTarget == null
                || requestTarget.isBlank()
                || requestTarget.indexOf('#') >= 0
                || !validPercentEncoding(requestTarget)) {
            throw invalidTarget(null);
        }
        try {
            QueryStringDecoder decoder = new QueryStringDecoder(requestTarget);
            String path = decoder.path();
            if (path.isEmpty()) throw invalidTarget(null);
            return new Parsed(path, decoder.rawQuery(), decoder.rawPath());
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/server/RequestTargetParser.java:24", e);
            if ("invalid request target".equals(e.getMessage())) throw e;
            throw invalidTarget(e);
        }
    }

    private static boolean validPercentEncoding(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) != '%') continue;
            if (i + 2 >= value.length() || hex(value.charAt(i + 1)) < 0 || hex(value.charAt(i + 2)) < 0) {
                return false;
            }
            i += 2;
        }
        return true;
    }

    private static int hex(char value) {
        if (value >= '0' && value <= '9') return value - '0';
        if (value >= 'a' && value <= 'f') return value - 'a' + 10;
        if (value >= 'A' && value <= 'F') return value - 'A' + 10;
        return -1;
    }

    private static IllegalArgumentException invalidTarget(Throwable cause) {
        return cause == null
                ? new IllegalArgumentException("invalid request target")
                : new IllegalArgumentException("invalid request target", cause);
    }

    record Parsed(String path, String query, String rawPath) {}
}
