package icu.funkye.clever.logging;

import icu.funkye.clever.mcp.McpServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

/** Writes bounded diagnostics for exceptions handled by Clever without logging exception messages. */
public final class CaughtExceptionLogger {
    private static final Logger LOG = LoggerFactory.getLogger("icu.funkye.clever.caught-exceptions");
    private static final int MAX_CAUSES = 8;
    private static final int MAX_INTERNAL_FRAMES = 32;

    private CaughtExceptionLogger() {}

    public static void error(String catchSite, Throwable failure) {
        if (failure == null) return;

        List<Throwable> causes = causes(failure);
        LOG.error(
                "Caught exception: catchSite={}, category={}, exceptionTypes={}, errorCodes={}, internalStack={}",
                safe(catchSite),
                category(causes),
                exceptionTypes(causes),
                errorCodes(causes),
                internalStack(causes));
    }

    private static List<Throwable> causes(Throwable failure) {
        List<Throwable> result = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure;
                current != null && result.size() < MAX_CAUSES && seen.add(current);
                current = current.getCause()) {
            result.add(current);
        }
        return result;
    }

    private static String category(List<Throwable> causes) {
        for (Throwable failure : causes) {
            if (failure instanceof java.net.http.HttpTimeoutException
                    || failure instanceof java.net.SocketTimeoutException) return "timeout";
            if (failure instanceof java.net.UnknownHostException) return "dns";
            if (failure instanceof java.net.ConnectException) return "connect";
            if (failure instanceof javax.net.ssl.SSLException) return "tls";
            if (failure instanceof McpServiceException) return "upstream_mcp";
            if (failure instanceof SQLException) return "storage";
            if (failure instanceof java.io.IOException) return "io";
            if (failure instanceof InterruptedException) return "interrupted";
        }
        return "internal";
    }

    private static String exceptionTypes(List<Throwable> causes) {
        StringJoiner types = new StringJoiner(" <- ");
        causes.forEach(failure -> types.add(failure.getClass().getName()));
        return types.length() == 0 ? "unknown" : types.toString();
    }

    private static String errorCodes(List<Throwable> causes) {
        StringJoiner codes = new StringJoiner(",");
        for (Throwable failure : causes) {
            if (failure instanceof McpServiceException mcp) codes.add("mcp=" + mcp.code());
            if (failure instanceof SQLException sql) {
                String state = safe(sql.getSQLState());
                if (!"none".equals(state)) codes.add("sqlState=" + state);
                codes.add("sqlVendor=" + sql.getErrorCode());
            }
        }
        return codes.length() == 0 ? "none" : codes.toString();
    }

    private static String internalStack(List<Throwable> causes) {
        StringJoiner frames = new StringJoiner(" <- ");
        int recorded = 0;
        for (Throwable failure : causes) {
            for (StackTraceElement frame : failure.getStackTrace()) {
                String className = frame.getClassName();
                if (className.startsWith("icu.funkye.clever.")) {
                    frames.add(className + "#" + frame.getMethodName() + ":" + frame.getLineNumber());
                    if (++recorded >= MAX_INTERNAL_FRAMES) return frames.toString();
                }
            }
        }
        return frames.length() == 0 ? "unknown" : frames.toString();
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) return "unknown";
        String sanitized = value.replaceAll("[\\p{Cc}]", "?");
        return sanitized.length() <= 256 ? sanitized : sanitized.substring(0, 256);
    }
}
