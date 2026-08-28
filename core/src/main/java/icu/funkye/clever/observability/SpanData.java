package icu.funkye.clever.observability;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Immutable, bounded span payload suitable for OTLP export. */
public record SpanData(
        String traceId,
        String spanId,
        String parentSpanId,
        String traceState,
        String name,
        int kind,
        long startTimeUnixNano,
        long endTimeUnixNano,
        Map<String, Object> attributes,
        boolean error) {

    private static final int MAX_ATTRIBUTES = 32;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 512;

    public SpanData {
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(spanId, "spanId");
        if (parentSpanId != null && parentSpanId.isBlank()) parentSpanId = null;
        name = bounded(name == null || name.isBlank() ? "operation" : name.trim(), 128);
        if (kind < 1 || kind > 5) throw new IllegalArgumentException("Invalid OpenTelemetry span kind");
        if (startTimeUnixNano <= 0 || endTimeUnixNano < startTimeUnixNano) {
            throw new IllegalArgumentException("Invalid span timestamps");
        }
        traceState = TraceContext.sanitizeTraceState(traceState);
        attributes = sanitizeAttributes(attributes);
    }

    static Map<String, Object> sanitizeAttributes(Map<String, ?> source) {
        if (source == null || source.isEmpty()) return Map.of();
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : source.entrySet()) {
            if (safe.size() >= MAX_ATTRIBUTES) break;
            String key = entry.getKey();
            if (key == null) continue;
            key = key.trim();
            if (key.isEmpty() || key.length() > MAX_KEY_LENGTH || isSensitiveKey(key)) continue;
            Object value = normalizeValue(entry.getValue());
            if (value != null) safe.put(key, value);
        }
        return Map.copyOf(safe);
    }

    private static Object normalizeValue(Object value) {
        if (value instanceof String text) return bounded(text, MAX_VALUE_LENGTH);
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof Float || value instanceof Double) {
            double number = ((Number) value).doubleValue();
            return Double.isFinite(number) ? number : null;
        }
        return null;
    }

    private static boolean isSensitiveKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("authorization") || lower.contains("cookie") || lower.contains("password")
                || lower.contains("secret") || lower.contains("token") || lower.contains("credential")
                || lower.contains("api_key") || lower.contains("apikey") || lower.contains("request.body")
                || lower.contains("response.body") || lower.contains("query") || lower.contains("url")
                || lower.contains("uri") || lower.equals("user.id") || lower.startsWith("enduser.")
                || lower.equals("gateway.id") || lower.equals("task.id");
    }

    private static String bounded(String value, int maxLength) {
        if (value.length() <= maxLength) return value;
        return value.substring(0, maxLength);
    }
}
