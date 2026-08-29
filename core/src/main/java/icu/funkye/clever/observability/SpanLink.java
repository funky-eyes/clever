package icu.funkye.clever.observability;

import java.util.Map;

/** Bounded link to another valid W3C trace/span context. */
public record SpanLink(
        String traceId,
        String spanId,
        String traceState,
        Map<String, Object> attributes) {
    private static final int MAX_LINK_ATTRIBUTES = 8;

    public SpanLink {
        TraceContext context = new TraceContext(traceId, spanId, (byte) 0, traceState);
        traceId = context.traceId();
        spanId = context.spanId();
        traceState = context.traceState();
        attributes = SpanData.sanitizeAttributes(attributes, MAX_LINK_ATTRIBUTES);
    }
}
