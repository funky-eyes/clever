package icu.funkye.clever.routing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/** Immutable response metadata with either a bounded byte body or a streaming body producer. */
public final class GatewayResponse {
    private final int status;
    private final Map<String, String> headers;
    private final byte[] body;
    private final GatewayBodyStream stream;
    private final Runnable streamAbort;

    public GatewayResponse(int status, Map<String, String> headers, byte[] body) {
        this(status, headers, body, null, null);
    }

    private GatewayResponse(
            int status, Map<String, String> headers, byte[] body, GatewayBodyStream stream, Runnable streamAbort) {
        if (status < 100 || status > 999) throw new IllegalArgumentException("invalid HTTP status: " + status);
        this.status = status;
        this.headers = Map.copyOf(headers == null ? Map.of() : headers);
        this.body = body == null ? new byte[0] : body.clone();
        this.stream = stream;
        this.streamAbort = streamAbort;
        if (stream != null && this.body.length != 0) {
            throw new IllegalArgumentException("streaming response cannot also have a buffered body");
        }
    }

    public int status() {
        return status;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public byte[] body() {
        return body;
    }

    public boolean streaming() {
        return stream != null;
    }

    public GatewayBodyStream stream() {
        return stream;
    }

    public void abortStream() {
        if (streamAbort != null) streamAbort.run();
    }

    public GatewayResponse withHeaders(Map<String, String> value) {
        return new GatewayResponse(status, value, body, stream, streamAbort);
    }

    /** Avoid storing identity, credential and authorization responses in HTTP caches. */
    public GatewayResponse withNoStore() {
        // Remove case variants before enforcing the canonical singleton fields:
        // caches must never see both "Cache-Control: public" and "cache-control: no-store".
        java.util.LinkedHashMap<String, String> safeHeaders = new java.util.LinkedHashMap<>();
        headers.forEach((name, value) -> {
            if (!"cache-control".equalsIgnoreCase(name) && !"pragma".equalsIgnoreCase(name)) {
                safeHeaders.put(name, value);
            }
        });
        safeHeaders.put("cache-control", "no-store");
        safeHeaders.put("pragma", "no-cache");
        return withHeaders(safeHeaders);
    }

    public static GatewayResponse empty(int status) {
        return new GatewayResponse(status, Map.of(), new byte[0]);
    }

    public static GatewayResponse json(int status, String json) {
        return of(status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    /** Build a safe RFC 9457 problem response for transport and security failures. */
    public static GatewayResponse problem(int status, String code, String title, String detail) {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("problem code must not be blank");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("problem title must not be blank");
        StringBuilder json = new StringBuilder(128)
                .append("{\"type\":\"about:blank\",\"title\":")
                .append(jsonString(title))
                .append(",\"status\":")
                .append(status)
                .append(",\"code\":")
                .append(jsonString(code));
        if (detail != null) json.append(",\"detail\":").append(jsonString(detail));
        json.append('}');
        return of(
                status,
                "application/problem+json; charset=utf-8",
                json.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static GatewayResponse text(int status, String text) {
        return of(status, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    public static GatewayResponse of(int status, String contentType, byte[] body) {
        return new GatewayResponse(status, Map.of("content-type", contentType), body);
    }

    public static GatewayResponse stream(int status, Map<String, String> headers, GatewayBodyStream stream) {
        Objects.requireNonNull(stream, "stream");
        for (String name : headers.keySet()) {
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if ("content-length".equals(lower) || "transfer-encoding".equals(lower)) {
                throw new IllegalArgumentException("streaming response must not set " + name);
            }
        }
        return new GatewayResponse(status, headers, new byte[0], stream, null);
    }

    public static GatewayResponse stream(
            int status, Map<String, String> headers, GatewayBodyStream stream, Runnable onAbort) {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(onAbort, "onAbort");
        for (String name : headers.keySet()) {
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if ("content-length".equals(lower) || "transfer-encoding".equals(lower)) {
                throw new IllegalArgumentException("streaming response must not set " + name);
            }
        }
        return new GatewayResponse(status, headers, new byte[0], stream, onAbort);
    }

    public static GatewayResponse redirect(String location) {
        return new GatewayResponse(302, Map.of("location", location), new byte[0]);
    }

    public static GatewayResponse classpathAsset(String requestPath, String resourceRoot) {
        String relative = requestPath.substring("/console/".length());
        if (relative.isBlank()) relative = "index.html";
        if (relative.contains("..") || relative.startsWith("/")) {
            return problem(400, "invalid_asset_path", "Bad Request", "Invalid console asset path");
        }
        String resource = resourceRoot + relative;
        try (InputStream in = GatewayResponse.class.getResourceAsStream(resource)) {
            if (in == null) {
                try (InputStream index = GatewayResponse.class.getResourceAsStream(resourceRoot + "index.html")) {
                    if (index == null) {
                        return problem(404, "console_not_built", "Not Found", "Console assets are unavailable");
                    }
                    return of(200, "text/html; charset=utf-8", index.readAllBytes());
                }
            }
            return of(200, contentType(relative), in.readAllBytes());
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/routing/GatewayResponse.java:134", e);
            return problem(500, "asset_read_failure", "Internal Server Error", "Unable to read console asset");
        }
    }

    private static String jsonString(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (Character.isHighSurrogate(c)
                            && i + 1 < value.length()
                            && Character.isLowSurrogate(value.charAt(i + 1))) {
                        escaped.append(c).append(value.charAt(++i));
                    } else if (c < 0x20 || Character.isSurrogate(c)) {
                        escaped.append("\\u");
                        appendHex4(escaped, c);
                    } else {
                        escaped.append(c);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }

    private static void appendHex4(StringBuilder target, char value) {
        final char[] hex = "0123456789abcdef".toCharArray();
        target.append(hex[(value >>> 12) & 0xf]);
        target.append(hex[(value >>> 8) & 0xf]);
        target.append(hex[(value >>> 4) & 0xf]);
        target.append(hex[value & 0xf]);
    }

    private static String contentType(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".json")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }
}
