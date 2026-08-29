package icu.funkye.clever.observability;

import java.util.Map;

/** Bounded link to another valid W3C trace/span context. */
public record SpanLink(
        String traceId,
        String spanId,
        String traceState,
        Map<String, Object> attributes,
        int flags) {
    private static final int MAX_LINK_ATTRIBUTES = 8;

    public SpanLink(String traceId, String spanId, String traceState, Map<String, Object> attributes) {
        this(traceId, spanId, traceState, attributes, 0);
    }

    public SpanLink {
        if (flags < 0 || flags > 1) throw new IllegalArgumentException("Span link flags must be 0 or 1");
        TraceContext context = new TraceContext(traceId, spanId, (byte) flags, traceState);
        traceId = context.traceId();
        spanId = context.spanId();
        traceState = context.traceState();
        flags = context.traceFlags() & 0x01;
        attributes = SpanData.sanitizeAttributes(attributes, MAX_LINK_ATTRIBUTES);
    }
}
