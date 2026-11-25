package icu.funkye.clever.grpc;

import java.util.Locale;

/** Strict parser for ContextForge-compatible gRPC host:port targets. */
public record GrpcTarget(String host, int port) {
    private static final int MAX_TARGET_LENGTH = 2048;

    public GrpcTarget {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("gRPC target host is required");
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("gRPC target port must be between 1 and 65535");
        host = canonicalHost(host);
    }

    public static GrpcTarget parse(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("target is required");
        String value = raw.trim();
        if (value.length() > MAX_TARGET_LENGTH) throw new IllegalArgumentException("target is too long");
        if (value.contains("://") || containsForbidden(value)) {
            throw new IllegalArgumentException(
                    "gRPC target must be host:port without scheme, path, credentials, query, or fragment");
        }

        String host;
        String portText;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close <= 1
                    || close + 2 > value.length()
                    || close + 1 >= value.length()
                    || value.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("IPv6 gRPC targets must use [host]:port");
            }
            host = value.substring(1, close);
            portText = value.substring(close + 2);
            if (portText.isEmpty()) throw new IllegalArgumentException("gRPC target port is required");
        } else {
            int colon = value.lastIndexOf(':');
            if (colon <= 0 || colon == value.length() - 1) {
                throw new IllegalArgumentException("gRPC target must be host:port");
            }
            host = value.substring(0, colon);
            if (host.indexOf(':') >= 0) throw new IllegalArgumentException("IPv6 gRPC targets must use [host]:port");
            portText = value.substring(colon + 1);
        }
        if (!portText.chars().allMatch(Character::isDigit)) {
            throw new IllegalArgumentException("gRPC target port must be numeric");
        }
        final int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcTarget.java:53", e);
            throw new IllegalArgumentException("gRPC target port is invalid", e);
        }
        return new GrpcTarget(host, port);
    }

    public String authority() {
        return host.indexOf(':') >= 0 ? "[" + host + "]:" + port : host + ":" + port;
    }

    private static boolean containsForbidden(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == '\\' || c == '@' || c == '?' || c == '#') return true;
        }
        return false;
    }

    private static String canonicalHost(String raw) {
        String value = raw.trim().toLowerCase(Locale.ROOT);
        while (value.endsWith(".") && value.length() > 1) value = value.substring(0, value.length() - 1);
        if (value.isBlank() || containsForbidden(value) || value.indexOf('[') >= 0 || value.indexOf(']') >= 0) {
            throw new IllegalArgumentException("gRPC target host is invalid");
        }
        return value;
    }
}
