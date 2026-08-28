package icu.funkye.clever.observability;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.routing.GatewayRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TelemetryTracerTest {
    @Test
    void serverSpanContinuesRemoteTraceAndClientSpanIsItsChild() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, exporter);
        GatewayRequest request = request(Map.of(
                "traceparent", List.of("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"),
                "tracestate", List.of("vendor=value")));

        try (TelemetryTracer.SpanScope server = tracer.startServerSpan(request, "POST", "/mcp")) {
            assertThat(server.traceparent()).startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-").endsWith("-01");
            try (TelemetryTracer.SpanScope client = tracer.startClientSpan(
                    "MCP tools/list", Map.of("rpc.system", "mcp", "rpc.method", "tools/list"))) {
                assertThat(client.traceparent()).startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-").endsWith("-01");
            }
        }

        assertThat(exporter.spans).hasSize(2);
        SpanData client = exporter.spans.get(0);
        SpanData server = exporter.spans.get(1);
        assertThat(client.traceId()).isEqualTo(server.traceId());
        assertThat(client.parentSpanId()).isEqualTo(server.spanId());
        assertThat(server.parentSpanId()).isEqualTo("00f067aa0ba902b7");
        assertThat(server.traceState()).isEqualTo("vendor=value");
    }

    @Test
    void localSamplingCapCanTurnRemoteSampledTraceIntoPropagationOnly() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 0.0, exporter);
        GatewayRequest request = request(Map.of("traceparent", List.of(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")));

        try (TelemetryTracer.SpanScope server = tracer.startServerSpan(request, "POST", "/mcp")) {
            assertThat(server.traceparent()).endsWith("-00");
            try (TelemetryTracer.SpanScope client = tracer.startClientSpan("MCP tools/list", Map.of())) {
                assertThat(client.traceparent()).endsWith("-00");
            }
        }

        assertThat(exporter.spans).isEmpty();
    }

    @Test
    void invalidRemoteParentStartsACompletelyNewTrace() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, exporter);
        GatewayRequest request = request(Map.of("traceparent", List.of("invalid")));

        try (TelemetryTracer.SpanScope ignored = tracer.startServerSpan(request, "GET", "/health")) {}

        assertThat(exporter.spans).hasSize(1);
        assertThat(exporter.spans.getFirst().parentSpanId()).isNull();
        assertThat(exporter.spans.getFirst().traceId()).hasSize(32).doesNotContainOnlyWhitespaces();
    }

    @Test
    void sensitiveAttributesAreDroppedBeforeExport() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, exporter);

        try (TelemetryTracer.SpanScope span = tracer.startClientSpan("test", Map.of(
                "rpc.system", "mcp",
                "authorization", "Bearer secret",
                "gateway.id", "private-id",
                "http.request.method", "POST"))) {}

        assertThat(exporter.spans.getFirst().attributes())
                .containsEntry("rpc.system", "mcp")
                .containsEntry("http.request.method", "POST")
                .doesNotContainKeys("authorization", "gateway.id");
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/mcp", "", headers, new byte[0], null);
    }

    private static final class RecordingExporter implements TraceSpanExporter {
        private final List<SpanData> spans = new ArrayList<>();
        @Override public void export(SpanData span) { spans.add(span); }
    }
}
