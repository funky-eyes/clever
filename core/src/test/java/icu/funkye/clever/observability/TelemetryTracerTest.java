package icu.funkye.clever.observability;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetryTracerTest {
    @Test
    void serverSpanContinuesRemoteTraceAndClientSpanIsItsChild() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, exporter);
        GatewayRequest request = request(Map.of(
                "traceparent", List.of("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"),
                "tracestate", List.of("vendor=value")));

        try (TelemetryTracer.SpanScope server = tracer.startServerSpan(request, "POST", "/mcp")) {
            assertThat(server.traceparent())
                    .startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-")
                    .endsWith("-01");
            try (TelemetryTracer.SpanScope client =
                    tracer.startClientSpan("MCP tools/list", Map.of("rpc.system", "mcp", "rpc.method", "tools/list"))) {
                assertThat(client.traceparent())
                        .startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-")
                        .endsWith("-01");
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
        GatewayRequest request =
                request(Map.of("traceparent", List.of("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")));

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
                .containsKey("retry.attempt")
                .doesNotContainKey("authorization"));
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
        GatewayRequest request =
                request(Map.of("traceparent", List.of("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")));

        try (TelemetryTracer.SpanScope span = tracer.startServerSpan(request, "POST", "/mcp")) {
            span.addEvent("retry", Map.of("retry.attempt", 1));
            span.addLink("00-11111111111111111111111111111111-2222222222222222-01", null, Map.of());
        }

        assertThat(exporter.spans).isEmpty();
    }

    @Test
    void sensitiveAttributesAreDroppedBeforeExport() {
        RecordingExporter exporter = new RecordingExporter();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, exporter);

        try (TelemetryTracer.SpanScope span = tracer.startClientSpan(
                "test",
                Map.of(
                        "rpc.system", "mcp",
                        "authorization", "Bearer secret",
                        "gateway.id", "private-id",
                        "gen_ai.usage.input_tokens", "private-token",
                        "gen_ai.usage.output_tokens", -1L,
                        "http.request.method", "POST"))) {
            span.setAttribute("gen_ai.usage.output_tokens", 0L);
        }

        assertThat(exporter.spans.getFirst().attributes())
                .containsEntry("rpc.system", "mcp")
                .containsEntry("http.request.method", "POST")
                .containsEntry("gen_ai.usage.output_tokens", 0L)
                .doesNotContainKeys("authorization", "gateway.id", "gen_ai.usage.input_tokens");
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/mcp", "", headers, new byte[0], null);
    }

    private static final class RecordingExporter implements TraceSpanExporter {
        private final List<SpanData> spans = new ArrayList<>();

        @Override
        public void export(SpanData span) {
            spans.add(span);
        }
    }
}
