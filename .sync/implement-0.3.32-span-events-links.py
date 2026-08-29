from pathlib import Path

root = Path('.')


def replace_once(path: str, old: str, new: str) -> None:
    p = root / path
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'{path}: expected one anchor, found {count}: {old[:120]!r}')
    p.write_text(text.replace(old, new, 1))


def write_new(path: str, content: str) -> None:
    p = root / path
    if p.exists():
        raise SystemExit(f'{path}: already exists')
    p.write_text(content)


(root / 'core/src/main/java/icu/funkye/clever/observability/SpanData.java').write_text('''package icu.funkye.clever.observability;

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
        this(traceId, spanId, parentSpanId, traceState, name, kind, startTimeUnixNano, endTimeUnixNano,
                attributes, List.of(), List.of(), error);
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
            if (key.isEmpty() || key.length() > MAX_KEY_LENGTH || isSensitiveKey(key)) continue;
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
''')

write_new('core/src/main/java/icu/funkye/clever/observability/SpanEvent.java', '''package icu.funkye.clever.observability;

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
''')

write_new('core/src/main/java/icu/funkye/clever/observability/SpanLink.java', '''package icu.funkye.clever.observability;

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
''')

replace_once(
    'core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java',
    '''        if (!span.attributes().isEmpty()) {
            out.append(",\\\"attributes\\\":[");
            int index = 0;
            for (Map.Entry<String, Object> entry : span.attributes().entrySet()) {
                if (index++ > 0) out.append(',');
                out.append("{\\\"key\\\":\\\"").append(json(entry.getKey())).append("\\\",\\\"value\\\":{");
                appendAnyValue(out, entry.getValue());
                out.append("}}");
            }
            out.append(']');
        }
        if (span.error()) out.append(",\\\"status\\\":{\\\"code\\\":2}");
''',
    '''        if (!span.attributes().isEmpty()) {
            out.append(',');
            appendAttributes(out, span.attributes());
        }
        if (!span.events().isEmpty()) {
            out.append(",\\\"events\\\":[");
            for (int i = 0; i < span.events().size(); i++) {
                if (i > 0) out.append(',');
                SpanEvent event = span.events().get(i);
                out.append("{\\\"timeUnixNano\\\":\\\"").append(event.timeUnixNano())
                        .append("\\\",\\\"name\\\":\\\"").append(json(event.name())).append('"');
                if (!event.attributes().isEmpty()) {
                    out.append(',');
                    appendAttributes(out, event.attributes());
                }
                out.append('}');
            }
            out.append(']');
        }
        if (!span.links().isEmpty()) {
            out.append(",\\\"links\\\":[");
            for (int i = 0; i < span.links().size(); i++) {
                if (i > 0) out.append(',');
                SpanLink link = span.links().get(i);
                out.append("{\\\"traceId\\\":\\\"").append(link.traceId())
                        .append("\\\",\\\"spanId\\\":\\\"").append(link.spanId()).append('"');
                if (link.traceState() != null) {
                    out.append(",\\\"traceState\\\":\\\"").append(json(link.traceState())).append('"');
                }
                if (!link.attributes().isEmpty()) {
                    out.append(',');
                    appendAttributes(out, link.attributes());
                }
                out.append('}');
            }
            out.append(']');
        }
        if (span.error()) out.append(",\\\"status\\\":{\\\"code\\\":2}");
''')

replace_once(
    'core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java',
    '''    private static void appendAnyValue(StringBuilder out, Object value) {
''',
    '''    private static void appendAttributes(StringBuilder out, Map<String, Object> attributes) {
        out.append("\\\"attributes\\\":[");
        int index = 0;
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            if (index++ > 0) out.append(',');
            out.append("{\\\"key\\\":\\\"").append(json(entry.getKey())).append("\\\",\\\"value\\\":{");
            appendAnyValue(out, entry.getValue());
            out.append("}}");
        }
        out.append(']');
    }

    private static void appendAnyValue(StringBuilder out, Object value) {
''')

# Add an exporter contract test without disturbing the existing compatibility-constructor test.
replace_once(
    'core/src/test/java/icu/funkye/clever/observability/OtlpHttpTraceExporterTest.java',
    '''    @Test
    void recognizesNumericRetryAfterAndCapsIt() {
''',
    '''    @Test
    void encodesBoundedEventsAndLinksInOtlpJson() {
        SpanEvent event = new SpanEvent(1_700_000_000_000_500_000L, "retry", Map.of(
                "retry.attempt", 2,
                "authorization", "Bearer must-not-export"));
        SpanLink link = new SpanLink(
                "11111111111111111111111111111111",
                "2222222222222222",
                "vendor=linked",
                Map.of("messaging.operation", "receive", "gateway.id", "private"));
        SpanData span = new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736",
                "00f067aa0ba902b7",
                null,
                null,
                "linked-operation",
                TelemetryTracer.SPAN_KIND_INTERNAL,
                1_700_000_000_000_000_000L,
                1_700_000_000_001_000_000L,
                Map.of("rpc.system", "mcp"),
                List.of(event),
                List.of(link),
                false);

        String json = OtlpHttpTraceExporter.encodeJson("clever", List.of(span));

        assertThat(json)
                .contains("\\\"events\\\":[{")
                .contains("\\\"timeUnixNano\\\":\\\"1700000000000500000\\\"")
                .contains("\\\"name\\\":\\\"retry\\\"")
                .contains("\\\"retry.attempt\\\"")
                .contains("\\\"links\\\":[{")
                .contains("\\\"traceId\\\":\\\"11111111111111111111111111111111\\\"")
                .contains("\\\"spanId\\\":\\\"2222222222222222\\\"")
                .contains("\\\"traceState\\\":\\\"vendor=linked\\\"")
                .contains("\\\"messaging.operation\\\"")
                .doesNotContain("Bearer must-not-export", "gateway.id", "private");
    }

    @Test
    void recognizesNumericRetryAfterAndCapsIt() {
''')

write_new('core/src/test/java/icu/funkye/clever/observability/SpanDataTest.java', '''package icu.funkye.clever.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SpanDataTest {
    @Test
    void compatibilityConstructorKeepsEventsAndLinksEmpty() {
        SpanData span = new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", null, null,
                "operation", TelemetryTracer.SPAN_KIND_INTERNAL, 100L, 200L, Map.of(), false);

        assertThat(span.events()).isEmpty();
        assertThat(span.links()).isEmpty();
    }

    @Test
    void boundsEventsLinksAndTheirAttributes() {
        List<SpanEvent> events = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            events.add(new SpanEvent(110L + i, "event-" + i,
                    Map.of("event.index", i, "authorization", "secret")));
        }
        List<SpanLink> links = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            links.add(new SpanLink(
                    String.format("%032x", i + 1L),
                    String.format("%016x", i + 1L),
                    "vendor=value",
                    Map.of("link.index", i, "task.id", "private")));
        }

        SpanData span = new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", null, null,
                "operation", TelemetryTracer.SPAN_KIND_INTERNAL, 100L, 200L, Map.of(), events, links, false);

        assertThat(span.events()).hasSize(16);
        assertThat(span.links()).hasSize(8);
        assertThat(span.events()).allSatisfy(event -> assertThat(event.attributes())
                .containsKey("event.index").doesNotContainKey("authorization"));
        assertThat(span.links()).allSatisfy(link -> assertThat(link.attributes())
                .containsKey("link.index").doesNotContainKey("task.id"));
    }

    @Test
    void rejectsAnEventOutsideTheSpanIntervalAndInvalidLinkContext() {
        SpanEvent outside = new SpanEvent(201L, "late", Map.of());
        assertThatThrownBy(() -> new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", null, null,
                "operation", TelemetryTracer.SPAN_KIND_INTERNAL, 100L, 200L, Map.of(),
                List.of(outside), List.of(), false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("within the span interval");

        assertThatThrownBy(() -> new SpanLink(
                "00000000000000000000000000000000", "2222222222222222", null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
''')
