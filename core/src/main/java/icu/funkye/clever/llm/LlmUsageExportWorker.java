package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

/** Delivers a bounded, independent stream of committed LLM usage to one configured sink. */
final class LlmUsageExportWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmUsageExportWorker.class);
    static final int QUEUE_CAPACITY = 1024;
    private static final int BATCH_SIZE = 64;
    private static final int RESPONSE_LIMIT = 8192;
    private static final Duration DELIVERY_TIME = Duration.ofSeconds(2);
    private static final Duration CLOSE_TIME = Duration.ofSeconds(3);
    private static final long WARN_INTERVAL = Duration.ofMinutes(1).toNanos();

    interface Wire {
        ApacheLlmTransport.Request request(List<JdbcLlmUsageStore.SettledUsage> events) throws IOException;
    }

    interface TimedWire {
        ApacheLlmTransport.Request request(List<JdbcLlmUsageStore.SettledUsage> events, long deadline)
                throws IOException, InterruptedException;

        /** Forget a rejected credential for the next batch only. Never replay the failed upload. */
        default void onUnauthorized() {}
    }

    private final String name;
    private final ApacheLlmTransport transport;
    private final JdbcLlmUsageStore usage;
    private final TimedWire wire;
    private final PlatformRuntimeMetrics.UsageExport metrics;
    private final ArrayBlockingQueue<LlmUsageStore.Key> pending;
    private final Thread worker;
    private final Runnable detach;
    private volatile boolean running = true;
    private volatile boolean cancelled;
    private final AtomicBoolean overflow = new AtomicBoolean();
    private long lastWarning;

    LlmUsageExportWorker(
            String name,
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            int capacity,
            Wire wire,
            PlatformRuntimeMetrics.UsageExport metrics) {
        this(name, transport, usage, capacity, (events, deadline) -> wire.request(events), metrics);
    }

    LlmUsageExportWorker(
            String name,
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            int capacity,
            TimedWire wire,
            PlatformRuntimeMetrics.UsageExport metrics) {
        this.name = name;
        this.transport = java.util.Objects.requireNonNull(transport);
        this.usage = java.util.Objects.requireNonNull(usage);
        this.wire = wire;
        this.metrics = metrics;
        pending = new ArrayBlockingQueue<>(capacity);
        worker = Thread.ofVirtual().name("clever-llm-usage-export-" + name).start(this::run);
        detach = usage.subscribeSettledUsage(this::record);
    }

    static byte[] gzip(byte[] raw) throws IOException {
        var compressed = new ByteArrayOutputStream();
        try (var stream = new GZIPOutputStream(compressed)) {
            stream.write(raw);
        }
        return compressed.toByteArray();
    }

    private synchronized void record(LlmUsageStore.Key key) {
        if (!running || !pending.offer(key)) {
            metrics.dropped(1);
            overflow.set(true);
        }
    }

    private void run() {
        var keys = new ArrayList<LlmUsageStore.Key>(BATCH_SIZE);
        try {
            while ((running || !pending.isEmpty()) && !Thread.currentThread().isInterrupted()) {
                var first = pending.poll(250, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                keys.add(first);
                pending.drainTo(keys, BATCH_SIZE - 1);
                if (overflow.getAndSet(false)) reportFailure();
                try {
                    deliver(keys);
                } catch (InterruptedException stopping) {
                    metrics.dropped(keys.size());
                    throw stopping;
                } catch (SQLException | IOException | RuntimeException unavailable) {
                    metrics.failed(keys.size());
                    reportFailure();
                } finally {
                    keys.clear();
                }
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
    }

    private void deliver(List<LlmUsageStore.Key> keys) throws SQLException, IOException, InterruptedException {
        var events = usage.settledUsage(keys);
        // A JDBC read can outlive cancellation. GCS request preparation may itself send an OAuth request.
        if (cancelled) throw new InterruptedException();
        if (events.isEmpty()) {
            metrics.failed(keys.size());
            reportFailure();
            return;
        }
        // Credential exchange and the upload share one budget.
        long deadline = System.nanoTime() + DELIVERY_TIME.toNanos();
        var outgoing = wire.request(events, deadline);
        if (cancelled) throw new InterruptedException();
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new java.net.http.HttpTimeoutException("Usage delivery deadline exceeded");
        var reply = transport.send(outgoing, Duration.ofNanos(remaining), RESPONSE_LIMIT, RequestAbortSignal.NONE);
        if (reply.statusCode() == 401) wire.onUnauthorized();
        int delivered = reply.statusCode() >= 200 && reply.statusCode() < 300 ? events.size() : 0;
        metrics.delivered(delivered);
        if (delivered != keys.size()) {
            metrics.failed(keys.size() - delivered);
            reportFailure();
        }
    }

    private void reportFailure() {
        long now = System.nanoTime();
        if (lastWarning != 0 && now - lastWarning < WARN_INTERVAL) return;
        lastWarning = now;
        LOG.warn("{} LLM usage events could not be delivered", name);
    }

    @Override
    public void close() throws InterruptedException {
        detach.run();
        synchronized (this) {
            running = false;
        }
        try {
            if (!worker.join(CLOSE_TIME)) {
                cancelled = true;
                worker.interrupt();
                worker.join(Duration.ofMillis(250));
            }
        } finally {
            cancelled = true;
            worker.interrupt();
            metrics.dropped(pending.drainTo(new ArrayList<>()));
        }
    }
}
