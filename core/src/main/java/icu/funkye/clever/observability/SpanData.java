package icu.funkye.clever.observability;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
        List<SpanEvent> events,
        List<SpanLink> links,
        boolean error) {

    private static final int MAX_ATTRIBUTES = 32;
    private static final int MAX_EVENTS = 16;
    private static final int MAX_LINKS = 8;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 512;

    /** Compatibility constructor for spans that do not yet emit events or links. */
    public SpanData(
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
        this(
                traceId,
                spanId,
                parentSpanId,
                traceState,
                name,
                kind,
                startTimeUnixNano,
                endTimeUnixNano,
                attributes,
                List.of(),
                List.of(),
                error);
    }

    public SpanData {
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(spanId, "spanId");
        // Reuse TraceContext's strict W3C identifier validation without changing the span's sampling state.
        TraceContext validated = new TraceContext(traceId, spanId, (byte) 0, traceState);
        traceId = validated.traceId();
        spanId = validated.spanId();
        traceState = validated.traceState();
        if (parentSpanId != null && parentSpanId.isBlank()) parentSpanId = null;
        if (parentSpanId != null) {
            // Validate the parent span ID with the same lowercase/non-zero contract.
            new TraceContext(traceId, parentSpanId, (byte) 0, traceState);
        }
        name = bounded(name == null || name.isBlank() ? "operation" : name.trim(), 128);
        if (kind < 1 || kind > 5) throw new IllegalArgumentException("Invalid OpenTelemetry span kind");
        if (startTimeUnixNano <= 0 || endTimeUnixNano < startTimeUnixNano) {
            throw new IllegalArgumentException("Invalid span timestamps");
        }
        attributes = sanitizeAttributes(attributes);
        events = sanitizeEvents(events, startTimeUnixNano, endTimeUnixNano);
        links = sanitizeLinks(links);
    }

    static Map<String, Object> sanitizeAttributes(Map<String, ?> source) {
        return sanitizeAttributes(source, MAX_ATTRIBUTES);
    }

    static Map<String, Object> sanitizeAttributes(Map<String, ?> source, int maxAttributes) {
        if (source == null || source.isEmpty() || maxAttributes <= 0) return Map.of();
        int limit = Math.min(MAX_ATTRIBUTES, maxAttributes);
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : source.entrySet()) {
            if (safe.size() >= limit) break;
            String key = entry.getKey();
            if (key == null) continue;
            key = key.trim();
            if (key.isEmpty() || key.length() > MAX_KEY_LENGTH) continue;
            if (isSensitiveKey(key)
                    && (!isGenAiTokenCountKey(key) || !(entry.getValue() instanceof Long count) || count < 0)) continue;
            Object value = normalizeValue(entry.getValue());
            if (value != null) safe.put(key, value);
        }
        return Map.copyOf(safe);
    }

    private static List<SpanEvent> sanitizeEvents(List<SpanEvent> source, long start, long end) {
        if (source == null || source.isEmpty()) return List.of();
        ArrayList<SpanEvent> safe = new ArrayList<>(Math.min(source.size(), MAX_EVENTS));
        for (SpanEvent event : source) {
            if (safe.size() >= MAX_EVENTS) break;
            if (event == null) continue;
            if (event.timeUnixNano() < start || event.timeUnixNano() > end) {
                throw new IllegalArgumentException("Span event timestamp must be within the span interval");
            }
            safe.add(event);
        }
        return List.copyOf(safe);
    }

    private static List<SpanLink> sanitizeLinks(List<SpanLink> source) {
        if (source == null || source.isEmpty()) return List.of();
        ArrayList<SpanLink> safe = new ArrayList<>(Math.min(source.size(), MAX_LINKS));
        for (SpanLink link : source) {
            if (safe.size() >= MAX_LINKS) break;
            if (link != null) safe.add(link);
        }
        return List.copyOf(safe);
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

    private static boolean isGenAiTokenCountKey(String key) {
        return "gen_ai.usage.input_tokens".equals(key) || "gen_ai.usage.output_tokens".equals(key);
    }

    private static boolean isSensitiveKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("authorization")
                || lower.contains("cookie")
                || lower.contains("password")
                || lower.contains("secret")
                || lower.contains("token")
                || lower.contains("credential")
                || lower.contains("api_key")
                || lower.contains("apikey")
                || lower.contains("request.body")
                || lower.contains("response.body")
                || lower.contains("query")
                || lower.contains("url")
                || lower.contains("uri")
                || lower.equals("user.id")
                || lower.startsWith("enduser.")
                || lower.equals("gateway.id")
                || lower.equals("task.id");
    }

    private static String bounded(String value, int maxLength) {
        if (value.length() <= maxLength) return value;
        return value.substring(0, maxLength);
    }
}
