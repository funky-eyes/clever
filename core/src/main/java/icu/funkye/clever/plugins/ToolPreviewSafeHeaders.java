package icu.funkye.clever.plugins;

import icu.funkye.clever.routing.GatewayRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Preview-only caller-supplied, informational request metadata.
 *
 * <p>Not an authentication or tenancy channel. Do not forward arbitrary X-*
 * fields, cookie values, access tokens or other credential-bearing headers.
 * Duplicate HTTP field values are dropped instead of choosing one of them.</p>
 */
public final class ToolPreviewSafeHeaders {
    private static final List<String> ALLOWED = List.of(
            "x-request-id", "x-correlation-id", "traceparent", "x-custom-tenant");
    private static final Pattern OPAQUE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}");
    private static final Pattern TRACEPARENT = Pattern.compile(
            "[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");

    private ToolPreviewSafeHeaders() {}

    public static Map<String, String> fromRequest(GatewayRequest request) {
        Map<String, String> selected = new LinkedHashMap<>();
        for (String name : ALLOWED) {
            List<String> values = request.headerValues(name);
            if (values.size() != 1) continue;
            String value = values.getFirst();
            if (valid(name, value)) selected.put(name, value);
        }
        return Map.copyOf(selected);
    }

    /** Recheck internal callers too, so bypassing HTTP cannot inject credentials. */
    public static Map<String, String> sanitize(Map<String, String> supplied) {
        if (supplied == null || supplied.isEmpty()) return Map.of();
        Map<String, String> selected = new LinkedHashMap<>();
        for (String name : ALLOWED) {
            String value = supplied.get(name);
            if (valid(name, value)) selected.put(name, value);
        }
        return Map.copyOf(selected);
    }

    private static boolean valid(String name, String value) {
        if (value == null) return false;
        if ("traceparent".equals(name)) {
            if (!TRACEPARENT.matcher(value).matches() || value.startsWith("ff-")) return false;
            return !value.substring(3, 35).equals("0".repeat(32))
                    && !value.substring(36, 52).equals("0".repeat(16));
        }
        return OPAQUE.matcher(value).matches();
    }
}
