package icu.funkye.clever.server;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.Protocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/** Logs completed writes through the configured async appender without recording request contents. */
final class AccessLog {
    private static final Logger LOG = LoggerFactory.getLogger("icu.funkye.clever.access");

    private AccessLog() {}

    static void record(
            PlatformRuntimeMetrics metrics,
            Protocol protocol,
            String method,
            int status,
            boolean success,
            long durationNanos) {
        if (!LOG.isInfoEnabled()) return;
        try {
            LOG.info(
                    "access protocol={} method={} status={} outcome={} duration_ms={}",
                    protocol.name().toLowerCase(Locale.ROOT),
                    safeMethod(method),
                    status,
                    success ? "complete" : "write_failed",
                    Math.max(0, durationNanos) / 1_000_000.0);
        } catch (RuntimeException ignored) {
            metrics.accessLogDropped();
        }
    }

    static String safeMethod(String value) {
        if (value == null) return "OTHER";
        return switch (value) {
            case "GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH" -> value;
            default -> "OTHER";
        };
    }
}
