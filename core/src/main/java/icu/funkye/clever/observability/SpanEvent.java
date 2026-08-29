package icu.funkye.clever.observability;

import java.util.Map;

/** Bounded OpenTelemetry span event. */
public record SpanEvent(long timeUnixNano, String name, Map<String, Object> attributes) {
    private static final int MAX_EVENT_ATTRIBUTES = 8;

    public SpanEvent {
        if (timeUnixNano <= 0) throw new IllegalArgumentException("Span event timestamp must be positive");
        name = name == null || name.isBlank() ? "event" : name.trim();
        if (name.length() > 128) name = name.substring(0, 128);
        attributes = SpanData.sanitizeAttributes(attributes, MAX_EVENT_ATTRIBUTES);
    }
}
