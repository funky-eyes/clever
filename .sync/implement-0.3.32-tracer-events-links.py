from pathlib import Path

root = Path('.')


def replace_once(path: str, old: str, new: str) -> None:
    p = root / path
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'{path}: expected one anchor, found {count}: {old[:120]!r}')
    p.write_text(text.replace(old, new, 1))


# Preserve the W3C sampled trace flag on OTLP links while retaining the original constructor.
replace_once(
    'core/src/main/java/icu/funkye/clever/observability/SpanLink.java',
    '''public record SpanLink(
        String traceId,
        String spanId,
        String traceState,
        Map<String, Object> attributes) {
''',
    '''public record SpanLink(
        String traceId,
        String spanId,
        String traceState,
        Map<String, Object> attributes,
        int flags) {
''')
replace_once(
    'core/src/main/java/icu/funkye/clever/observability/SpanLink.java',
    '''    public SpanLink {
        TraceContext context = new TraceContext(traceId, spanId, (byte) 0, traceState);
''',
    '''    public SpanLink(String traceId, String spanId, String traceState, Map<String, Object> attributes) {
        this(traceId, spanId, traceState, attributes, 0);
    }

    public SpanLink {
        if (flags < 0 || flags > 1) throw new IllegalArgumentException("Span link flags must be 0 or 1");
        TraceContext context = new TraceContext(traceId, spanId, (byte) flags, traceState);
''')
replace_once(
    'core/src/main/java/icu/funkye/clever/observability/SpanLink.java',
    '''        traceState = context.traceState();
        attributes = SpanData.sanitizeAttributes(attributes, MAX_LINK_ATTRIBUTES);
''',
    '''        traceState = context.traceState();
        flags = context.traceFlags() & 0x01;
        attributes = SpanData.sanitizeAttributes(attributes, MAX_LINK_ATTRIBUTES);
''')

replace_once(
    'core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java',
    '''                if (link.traceState() != null) {
                    out.append(",\\\"traceState\\\":\\\"").append(json(link.traceState())).append('"');
                }
                if (!link.attributes().isEmpty()) {
''',
    '''                if (link.traceState() != null) {
                    out.append(",\\\"traceState\\\":\\\"").append(json(link.traceState())).append('"');
                }
                if (link.flags() != 0) out.append(",\\\"flags\\\":").append(link.flags());
                if (!link.attributes().isEmpty()) {
''')

# SpanScope lifecycle: lazy bounded event/link accumulation, no allocation for unsampled spans.
replace_once(
    'core/src/main/java/icu/funkye/clever/observability/TelemetryTracer.java',
    '''import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
''',
    '''import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
''')
replace_once(
    'core/src/main/java/icu/funkye/clever/observability/TelemetryTracer.java',
    '''                    scope.context.traceState(), scope.name, scope.kind, scope.startedUnixNanos, ended,
                    scope.attributes, scope.error));
''',
    '''                    scope.context.traceState(), scope.name, scope.kind, scope.startedUnixNanos, ended,
                    scope.attributes, scope.events == null ? List.of() : scope.events,
                    scope.links == null ? List.of() : scope.links, scope.error));
''')
replace_once(
    'core/src/main/java/icu/funkye/clever/observability/TelemetryTracer.java',
    '''        private final Map<String, Object> attributes;
        private boolean error;
''',
    '''        private final Map<String, Object> attributes;
        private List<SpanEvent> events;
        private List<SpanLink> links;
        private boolean error;
''')
replace_once(
    'core/src/main/java/icu/funkye/clever/observability/TelemetryTracer.java',
    '''        public void setHttpStatus(int statusCode, boolean clientSpan) {
''',
    '''        /** Adds a bounded event to sampled spans. Invalid attributes are filtered by SpanEvent. */
        public void addEvent(String name, Map<String, ?> eventAttributes) {
            if (owner == null || closed || !context.sampled()) return;
            if (events != null && events.size() >= 16) return;
            long elapsed = Math.max(0L, System.nanoTime() - startedMonotonicNanos);
            long eventTime = safeAdd(startedUnixNanos, elapsed);
            SpanEvent event = new SpanEvent(eventTime, name,
                    eventAttributes == null ? Map.of() : new LinkedHashMap<>(eventAttributes));
            if (events == null) events = new ArrayList<>(4);
            events.add(event);
        }

        /**
         * Adds a bounded link from a W3C traceparent/tracestate pair. Invalid remote context is ignored
         * because telemetry enrichment must never change the business request result.
         */
        public void addLink(String traceparent, String tracestate, Map<String, ?> linkAttributes) {
            if (owner == null || closed || !context.sampled()) return;
            if (links != null && links.size() >= 8) return;
            TraceContext linked = TraceContext.parse(traceparent, tracestate);
            if (linked == null) return;
            SpanLink link = new SpanLink(linked.traceId(), linked.spanId(), linked.traceState(),
                    linkAttributes == null ? Map.of() : new LinkedHashMap<>(linkAttributes),
                    linked.traceFlags() & 0x01);
            if (links == null) links = new ArrayList<>(2);
            links.add(link);
        }

        public void setHttpStatus(int statusCode, boolean clientSpan) {
''')

# Tests: tracer lifecycle, sampling no-op, invalid link no-op, flag preservation.
replace_once(
    'core/src/test/java/icu/funkye/clever/observability/TelemetryTracerTest.java',
    '''    @Test
    void sensitiveAttributesAreDroppedBeforeExport() {
''',
    '''    @Test
    void sampledSpanExportsBoundedEventsAndValidatedLinks() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, exporter);

        try (TelemetryTracer.SpanScope span = tracer.startInternalSpan("batch", Map.of())) {
            for (int i = 0; i < 20; i++) {
                span.addEvent("retry", Map.of("retry.attempt", i + 1, "authorization", "secret"));
            }
            span.addLink(
                    "00-11111111111111111111111111111111-2222222222222222-01",
                    "vendor=linked",
                    Map.of("messaging.operation", "receive", "task.id", "private"));
            span.addLink("invalid", null, Map.of("ignored", true));
        }

        SpanData exported = exporter.spans.getFirst();
        assertThat(exported.events()).hasSize(16);
        assertThat(exported.events()).allSatisfy(event -> assertThat(event.attributes())
                .containsKey("retry.attempt").doesNotContainKey("authorization"));
        assertThat(exported.links()).hasSize(1);
        assertThat(exported.links().getFirst().traceId()).isEqualTo("11111111111111111111111111111111");
        assertThat(exported.links().getFirst().spanId()).isEqualTo("2222222222222222");
        assertThat(exported.links().getFirst().traceState()).isEqualTo("vendor=linked");
        assertThat(exported.links().getFirst().flags()).isEqualTo(1);
        assertThat(exported.links().getFirst().attributes())
                .containsEntry("messaging.operation", "receive")
                .doesNotContainKey("task.id");
    }

    @Test
    void propagationOnlySpanIgnoresEventAndLinkEnrichment() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 0.0, exporter);
        GatewayRequest request = request(Map.of("traceparent", List.of(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")));

        try (TelemetryTracer.SpanScope span = tracer.startServerSpan(request, "POST", "/mcp")) {
            span.addEvent("retry", Map.of("retry.attempt", 1));
            span.addLink("00-11111111111111111111111111111111-2222222222222222-01", null, Map.of());
        }

        assertThat(exporter.spans).isEmpty();
    }

    @Test
    void sensitiveAttributesAreDroppedBeforeExport() {
''')

replace_once(
    'core/src/test/java/icu/funkye/clever/observability/OtlpHttpTraceExporterTest.java',
    '''        SpanLink link = new SpanLink(
                "11111111111111111111111111111111",
                "2222222222222222",
                "vendor=linked",
                Map.of("messaging.operation", "receive", "gateway.id", "private"));
''',
    '''        SpanLink link = new SpanLink(
                "11111111111111111111111111111111",
                "2222222222222222",
                "vendor=linked",
                Map.of("messaging.operation", "receive", "gateway.id", "private"),
                1);
''')
replace_once(
    'core/src/test/java/icu/funkye/clever/observability/OtlpHttpTraceExporterTest.java',
    '''                .contains("\\\"traceState\\\":\\\"vendor=linked\\\"")
                .contains("\\\"messaging.operation\\\"")
''',
    '''                .contains("\\\"traceState\\\":\\\"vendor=linked\\\"")
                .contains("\\\"flags\\\":1")
                .contains("\\\"messaging.operation\\\"")
''')
