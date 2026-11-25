package icu.funkye.clever.server;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.Protocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/** Logs completed writes through the configured async appender. */
final class AccessLog {
    private static final Logger LOG = LoggerFactory.getLogger("icu.funkye.clever.access");

    private AccessLog() {}

    static void record(
            PlatformRuntimeMetrics metrics,
            Protocol protocol,
            String method,
            String uri,
            int status,
            boolean success,
            long durationNanos) {
        if (!LOG.isInfoEnabled()) return;
        try {
            LOG.info(
                    "access protocol={} method={} uri={} status={} outcome={} duration_ms={}",
                    protocol.name().toLowerCase(Locale.ROOT),
                    safeMethod(method),
                    safeUri(uri),
                    status,
                    success ? "complete" : "write_failed",
                    Math.max(0, durationNanos) / 1_000_000.0);
        } catch (RuntimeException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/server/AccessLog.java:34", ignored);
            metrics.accessLogDropped();
        }
    }

    static String safeUri(String target) {
        if (target == null || target.isEmpty()) return "-";
        if (target.equals("*")) return target;
        // Reject absolute-form and authority-form targets rather than logging their credentials or host.
        if (target.charAt(0) != '/') return "-";
        int end = target.length();
        int query = target.indexOf('?');
        int fragment = target.indexOf('#');
        if (query >= 0) end = Math.min(end, query);
        if (fragment >= 0) end = Math.min(end, fragment);
        int limit = Math.min(end, 2048);
        StringBuilder path = new StringBuilder(limit + 3);
        for (int i = 0; i < limit; i++) {
            char c = target.charAt(i);
            path.append(c <= 0x20 || Character.isISOControl(c) || c == '\u2028' || c == '\u2029' ? '_' : c);
        }
        if (end > limit) path.append("...");
        return path.toString();
    }

    static String safeMethod(String value) {
        if (value == null) return "OTHER";
        return switch (value) {
            case "GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH" -> value;
            default -> "OTHER";
        };
    }
}
