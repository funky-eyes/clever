package icu.funkye.clever.llm;

import icu.funkye.clever.observability.TelemetryTracer;

import java.util.concurrent.locks.ReentrantLock;

/** Per-attempt counters only. A timeout or disconnect can finish the span on another thread. */
final class LlmSseSummary {
    private final ReentrantLock lock = new ReentrantLock();

    private long events;
    private long dataBytes;
    private long projected;
    private long writesStarted;
    private long writes;
    private long bytes;

    void received(int length) {
        lock.lock();
        try {
            events++;
            dataBytes += length;
        } finally {
            lock.unlock();
        }
    }

    void projected() {
        lock.lock();
        try {
            projected++;
        } finally {
            lock.unlock();
        }
    }

    void writing() {
        lock.lock();
        try {
            writesStarted++;
        } finally {
            lock.unlock();
        }
    }

    void written(int length) {
        lock.lock();
        try {
            writes++;
            bytes += length;
        } finally {
            lock.unlock();
        }
    }

    void record(TelemetryTracer.SpanScope span) {
        lock.lock();
        try {
            span.setAttribute("clever.llm.sse.upstream.events", events);
            span.setAttribute("clever.llm.sse.upstream.data_bytes", dataBytes);
            // Includes filtered usage, deferred projections and invalid data. This is not a packet loss count.
            span.setAttribute("clever.llm.sse.upstream.no_output_events", events - projected);
            span.setAttribute("clever.llm.sse.downstream.writes", writes);
            span.setAttribute("clever.llm.sse.downstream.bytes", bytes);
            span.setAttribute("clever.llm.sse.downstream.unconfirmed_writes", writesStarted - writes);
        } finally {
            lock.unlock();
        }
    }
}
