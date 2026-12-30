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
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;

/** Delivers a bounded, independent stream of committed LLM usage to one configured sink. */
final class LlmUsageExportWorker implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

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

    interface TimedWire extends AutoCloseable {
        ApacheLlmTransport.Request request(List<JdbcLlmUsageStore.SettledUsage> events, long deadline)
                throws IOException, InterruptedException;

        /** Only create-only object uploads may opt in after a transient HTTP reply. */
        default boolean retry(
                int attempt, ApacheLlmTransport.Request request, ApacheLlmTransport.Response response, long deadline)
                throws InterruptedException {
            return false;
        }

        /** Forget a rejected credential for the next batch only. Never replay the failed upload. */
        default void onUnauthorized() {}

        @Override
        default void close() {}
    }

    private final String name;
    private final ApacheLlmTransport transport;
    private final JdbcLlmUsageStore usage;
    private final TimedWire wire;
    private final PlatformRuntimeMetrics.UsageExport metrics;
    // One bounded queue per sink. Supplemental objects are always separate from the usage projection.
    private record Pending(LlmUsageStore.Key key, LlmUsageObjectEvents.Event extra) {
        String type() {
            return extra == null ? "" : extra.type();
        }
    }

    private final ArrayBlockingQueue<Pending> pending;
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
        var settlements = usage.subscribeSettledUsage(key -> record(new Pending(key, null)));
        if (wire instanceof LlmUsageObjectFormat.Upload upload) {
            var format = upload.format();
            var source = usage.objectEvents();
            Consumer<LlmUsageObjectEvents.Event> listener = event -> record(new Pending(null, event));
            var subscriptions = new ArrayList<Runnable>(3);
            if (format.cacheEvents()) subscriptions.add(source.subscribeCache(listener));
            if (format.jobEvents()) subscriptions.add(source.subscribeJobs(listener));
            subscriptions.add(settlements);
            detach = () -> subscriptions.forEach(Runnable::run);
        } else {
            detach = settlements;
        }
    }

    static byte[] gzip(byte[] raw) throws IOException {
        var compressed = new ByteArrayOutputStream();
        try (var stream = new GZIPOutputStream(compressed)) {
            stream.write(raw);
        }
        return compressed.toByteArray();
    }

    private void record(Pending event) {
        lock.lock();
        try {
            if (!running || !pending.offer(event)) {
                metrics.dropped(1);
                overflow.set(true);
            }
        } finally {
            lock.unlock();
        }
    }

    private void run() {
        var batch = new ArrayList<Pending>(BATCH_SIZE);
        try {
            while ((running || !pending.isEmpty()) && !Thread.currentThread().isInterrupted()) {
                var first = pending.poll(250, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.add(first);
                while (batch.size() < BATCH_SIZE) {
                    var next = pending.peek();
                    if (next == null || !first.type().equals(next.type())) break;
                    // Only close() can remove a pending entry concurrently, after cancellation.
                    var item = pending.poll();
                    if (item == null) break;
                    batch.add(item);
                }
                if (overflow.getAndSet(false)) reportFailure();
                try {
                    deliver(batch);
                } catch (InterruptedException stopping) {
                    metrics.dropped(batch.size());
                    throw stopping;
                } catch (SQLException | IOException | RuntimeException unavailable) {
                    metrics.failed(batch.size());
                    reportFailure();
                } finally {
                    batch.clear();
                }
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        } finally {
            wire.close();
        }
    }

    private void deliver(List<Pending> batch) throws SQLException, IOException, InterruptedException {
        boolean settled = batch.getFirst().key() != null;
        var events =
                settled ? usage.settledUsage(batch.stream().map(Pending::key).toList()) : null;
        // A JDBC read can outlive cancellation. Preparing a request may also contact an identity service.
        if (cancelled) throw new InterruptedException();
        int count = settled ? events.size() : batch.size();
        if (count == 0) {
            metrics.failed(batch.size());
            reportFailure();
            return;
        }
        // Credential exchange and the upload share one budget.
        long deadline = System.nanoTime() + DELIVERY_TIME.toNanos();
        var outgoing = settled
                ? wire.request(events, deadline)
                : ((LlmUsageObjectFormat.Upload) wire)
                        .supplemental(batch.stream().map(Pending::extra).toList(), deadline);
        ApacheLlmTransport.Response reply;
        int attempt = 0;
        do {
            if (cancelled) throw new InterruptedException();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new java.net.http.HttpTimeoutException("Usage delivery deadline exceeded");
            reply = transport.send(outgoing, Duration.ofNanos(remaining), RESPONSE_LIMIT, RequestAbortSignal.NONE);
        } while (wire.retry(++attempt, outgoing, reply, deadline));
        if (reply.statusCode() == 401) wire.onUnauthorized();
        int delivered = reply.statusCode() >= 200 && reply.statusCode() < 300 ? count : 0;
        metrics.delivered(delivered);
        if (delivered != batch.size()) {
            metrics.failed(batch.size() - delivered);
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
        lock.lock();
        try {
            running = false;
        } finally {
            lock.unlock();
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
