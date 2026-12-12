package icu.funkye.clever.llm;

import icu.funkye.clever.observability.TelemetryTracer;

/** Per-attempt counters only. A timeout or disconnect can finish the span on another thread. */
final class LlmSseSummary {
    private long events;
    private long dataBytes;
    private long projected;
    private long writesStarted;
    private long writes;
    private long bytes;

    synchronized void received(int length) {
        events++;
        dataBytes += length;
    }

    synchronized void projected() {
        projected++;
    }

    synchronized void writing() {
        writesStarted++;
    }

    synchronized void written(int length) {
        writes++;
        bytes += length;
    }

    synchronized void record(TelemetryTracer.SpanScope span) {
        span.setAttribute("clever.llm.sse.upstream.events", events);
        span.setAttribute("clever.llm.sse.upstream.data_bytes", dataBytes);
        // Includes filtered usage, deferred projections and invalid data. This is not a packet loss count.
        span.setAttribute("clever.llm.sse.upstream.no_output_events", events - projected);
        span.setAttribute("clever.llm.sse.downstream.writes", writes);
        span.setAttribute("clever.llm.sse.downstream.bytes", bytes);
        span.setAttribute("clever.llm.sse.downstream.unconfirmed_writes", writesStarted - writes);
    }
}
