package icu.funkye.clever.observability;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpanDataTest {
    @Test
    void compatibilityConstructorKeepsEventsAndLinksEmpty() {
        SpanData span = new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736",
                "00f067aa0ba902b7",
                null,
                null,
                "operation",
                TelemetryTracer.SPAN_KIND_INTERNAL,
                100L,
                200L,
                Map.of(),
                false);

        assertThat(span.events()).isEmpty();
        assertThat(span.links()).isEmpty();
    }

    @Test
    void boundsEventsLinksAndTheirAttributes() {
        List<SpanEvent> events = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            events.add(new SpanEvent(110L + i, "event-" + i, Map.of("event.index", i, "authorization", "secret")));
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
                "4bf92f3577b34da6a3ce929d0e0e4736",
                "00f067aa0ba902b7",
                null,
                null,
                "operation",
                TelemetryTracer.SPAN_KIND_INTERNAL,
                100L,
                200L,
                Map.of(),
                events,
                links,
                false);

        assertThat(span.events()).hasSize(16);
        assertThat(span.links()).hasSize(8);
        assertThat(span.events()).allSatisfy(event -> assertThat(event.attributes())
                .containsKey("event.index")
                .doesNotContainKey("authorization"));
        assertThat(span.links())
                .allSatisfy(link ->
                        assertThat(link.attributes()).containsKey("link.index").doesNotContainKey("task.id"));
    }

    @Test
    void rejectsAnEventOutsideTheSpanIntervalAndInvalidLinkContext() {
        SpanEvent outside = new SpanEvent(201L, "late", Map.of());
        assertThatThrownBy(() -> new SpanData(
                        "4bf92f3577b34da6a3ce929d0e0e4736",
                        "00f067aa0ba902b7",
                        null,
                        null,
                        "operation",
                        TelemetryTracer.SPAN_KIND_INTERNAL,
                        100L,
                        200L,
                        Map.of(),
                        List.of(outside),
                        List.of(),
                        false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("within the span interval");

        assertThatThrownBy(() -> new SpanLink("00000000000000000000000000000000", "2222222222222222", null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
