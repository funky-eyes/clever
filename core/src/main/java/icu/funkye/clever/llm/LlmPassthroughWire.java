package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.JsonContentType;
import org.apache.hc.core5.http.ContentType;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpHeaders;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiApi.Failure;

final class LlmPassthroughWire {
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final List<String> REQUEST_MEDIA =
            List.of("application/json", "application/x-ndjson", "application/octet-stream", "text/plain");
    private static final List<String> RESPONSE_MEDIA = List.of(
            "application/json", "application/x-ndjson", "application/octet-stream", "text/plain", "text/event-stream");
    private static final Pattern QUERY_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    static final String ACCEPT = String.join(", ", RESPONSE_MEDIA);

    private LlmPassthroughWire() {}

    record Operation(String method, String path) {
        static Operation parse(String value) {
            if (value == null || value.length() > 255) return null;
            int space = value.indexOf(' ');
            if (space < 0 || !METHODS.contains(value.substring(0, space))) return null;
            String path = value.substring(space + 1);
            if (path.length() < 2 || !LlmPassthroughMatch.canonicalPath(path, 255)) return null;
            return new Operation(value.substring(0, space), path.substring(1));
        }

        String mountedPath(String remainder) {
            if (remainder.isEmpty()) return path;
            return (path.endsWith("/") ? path.substring(0, path.length() - 1) : path) + remainder;
        }
    }

    static boolean validQueryName(String name) {
        if (name == null || !QUERY_NAME.matcher(name).matches()) return false;
        String compact = name.replaceAll("[_.-]", "").toLowerCase(Locale.ROOT);
        return !compact.equals("authorization")
                && !compact.equals("cookie")
                && !compact.equals("key")
                && !compact.endsWith("token")
                && !compact.endsWith("apikey")
                && !compact.endsWith("secret")
                && !compact.endsWith("signature")
                && !compact.endsWith("credential");
    }

    static String query(String raw, List<String> allowed) {
        if (raw == null || raw.isEmpty()) return "";
        if (allowed.isEmpty() || raw.length() > 2048)
            throw Failure.invalid(null, "This operation does not accept the query parameters.");
        var result = new StringJoiner("&", "?", "");
        var seen = new HashSet<String>();
        for (String part : raw.split("&", -1)) {
            int eq = part.indexOf('=');
            if (eq <= 0) throw Failure.invalid(null, "Invalid passthrough query parameter.");
            String name = part.substring(0, eq);
            if (!allowed.contains(name) || !seen.add(name))
                throw Failure.invalid(null, "Unexpected or repeated passthrough query parameter.");
            String value;
            try {
                value = URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException invalid) {
                throw Failure.invalid(null, "Invalid passthrough query parameter.");
            }
            if (value.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0xfffd))
                throw Failure.invalid(null, "Invalid passthrough query parameter.");
            result.add(name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
        }
        return result.toString();
    }

    static ContentType requestType(GatewayRequest request, int limit) {
        if (request.body().length > limit) throw Failure.tooLarge();
        var encodings = request.headerValues("content-encoding");
        if (!identityEncoding(encodings)) throw unsupportedType();
        var types = request.headerValues("content-type");
        boolean bodyless = "GET".equals(request.method()) || "DELETE".equals(request.method());
        if (bodyless && request.body().length != 0)
            throw Failure.invalid(null, "This operation does not accept a request body.");
        if (types.isEmpty()) {
            if (request.body().length != 0) throw unsupportedType();
            return bodyless ? null : ContentType.APPLICATION_OCTET_STREAM;
        }
        String type = mediaType(types, REQUEST_MEDIA);
        if (type == null) throw unsupportedType();
        try {
            return bodyless ? null : ContentType.parse(type);
        } catch (IllegalArgumentException invalid) {
            throw unsupportedType();
        }
    }

    static void checkStatus(int status, HttpHeaders headers) throws HttpTimeoutException {
        if (status >= 200 && status < 300 && status != 206) return;
        OpenAiChatAdapter.checkStatus(status, headers);
        throw Failure.provider();
    }

    static int responseLength(HttpHeaders headers, int limit) {
        if (!identityEncoding(headers.allValues("content-encoding"))) throw Failure.provider();
        var lengths = headers.allValues("content-length");
        if (lengths.isEmpty()) return -1;
        String value = lengths.getFirst();
        if (lengths.size() != 1 || value.isEmpty() || !value.chars().allMatch(c -> c >= '0' && c <= '9'))
            throw Failure.provider();
        try {
            int length = Integer.parseInt(value);
            if (length > limit) throw Failure.provider();
            return length;
        } catch (NumberFormatException invalid) {
            throw Failure.provider();
        }
    }

    static Map<String, String> responseHeaders(HttpHeaders headers) {
        String media = mediaType(headers.allValues("content-type"), RESPONSE_MEDIA);
        if (media == null) throw Failure.provider();
        return Map.of(
                "content-type", media,
                "cache-control", "no-store",
                "pragma", "no-cache",
                "x-content-type-options", "nosniff");
    }

    private static String mediaType(List<String> types, List<String> allowed) {
        if (types.size() != 1) return null;
        String type = types.getFirst();
        if (type.length() > 128 || !type.chars().allMatch(c -> c == '\t' || c >= 0x20 && c <= 0x7e)) return null;
        for (String media : allowed) {
            if (JsonContentType.matches(type, media)) return type;
        }
        return null;
    }

    private static boolean identityEncoding(List<String> values) {
        return values.isEmpty() || values.size() == 1 && "identity".equalsIgnoreCase(values.getFirst());
    }

    private static Failure unsupportedType() {
        return new Failure(
                415,
                "invalid_request_error",
                "unsupported_media_type",
                null,
                "This operation requires a supported singleton media type and identity encoding.");
    }
}
