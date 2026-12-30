package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Reserve before dispatch. The completion path persists only the sealed accounting envelope.
 * Independent attempts retry until both idempotent JDBC operations have returned.
 */
final class LlmUsageJournal implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

    private static final Logger LOG = LoggerFactory.getLogger(LlmUsageJournal.class);
    private static final String PREFIX = "CLEVER_LLM_USAGE_JOURNAL_";
    private final LlmUsageJournalFiles files;

    @FunctionalInterface
    interface Delivery {
        void accept(LlmUsageEventCodec.Receipt receipt) throws SQLException;
    }

    private final Delivery consumer;
    private final LlmEstimatedQuota estimates;
    private final LlmBillingHealth health;
    private final PlatformRuntimeMetrics metrics;
    private final int retryMillis;
    private final Semaphore slots;
    private final DelayQueue<Entry> pending = new DelayQueue<>();
    private final ArrayBlockingQueue<Submission> writes;
    private final Thread writer;
    private int failedEntries;
    private final AtomicInteger unwritten = new AtomicInteger();
    private final Thread worker;
    private volatile boolean closing;

    // Keep a bounded in-memory copy only if a disk failure prevented sealing the event.
    private record Submission(String name, LlmUsageEventCodec.Receipt event, CompletableFuture<Boolean> sealed) {}

    private record Entry(String name, LlmUsageEventCodec.Receipt unsaved, int failures, long due) implements Delayed {
        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(due - System.nanoTime(), TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(due, ((Entry) other).due);
        }
    }

    static LlmUsageJournal open(
            Map<String, String> settings,
            String backend,
            Delivery consumer,
            LlmBillingHealth health,
            PlatformRuntimeMetrics metrics)
            throws IOException {
        String path = settings.get(PREFIX + "DIR");
        String secret = settings.get(PREFIX + "KEY");
        String limit = settings.get(PREFIX + "CAPACITY");
        if ((path == null || path.isBlank())
                && (secret == null || secret.isBlank())
                && (limit == null || limit.isBlank())) return null;
        if (path == null || path.isBlank() || secret == null || secret.isBlank())
            throw new IllegalArgumentException("Usage journal requires both an absolute directory and a dedicated key");
        byte[] key;
        int capacity;
        try {
            key = Base64.getDecoder().decode(secret);
            capacity = limit == null || limit.isBlank() ? 10_000 : Integer.parseInt(limit.trim());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid usage journal key or capacity");
        }
        if (key.length != 32
                || !Base64.getEncoder().encodeToString(key).equals(secret)
                || capacity < 1
                || capacity > 100_000)
            throw new IllegalArgumentException("Usage journal requires a 32-byte Base64 key and capacity 1 to 100000");
        var retry = LlmUsageWriteQueue.RetrySettings.from(settings);
        var files = new LlmUsageJournalFiles(Path.of(path), key, backend);
        try {
            return new LlmUsageJournal(
                    files,
                    capacity,
                    retry.intervalMillis(),
                    consumer,
                    health,
                    metrics,
                    LlmEstimatedQuota.from(settings));
        } catch (IOException | RuntimeException failure) {
            files.close();
            throw new IOException("Cannot recover usage journal");
        }
    }

    private LlmUsageJournal(
            LlmUsageJournalFiles files,
            int capacity,
            int retryMillis,
            Delivery consumer,
            LlmBillingHealth health,
            PlatformRuntimeMetrics metrics,
            LlmEstimatedQuota estimates)
            throws IOException {
        this.files = files;
        this.consumer = consumer;
        this.estimates = estimates;
        this.health = health;
        this.metrics = metrics;
        this.retryMillis = retryMillis;
        writes = new ArrayBlockingQueue<>(capacity);
        for (var name : files.recover(capacity)) pending.add(new Entry(name, null, 0, System.nanoTime()));
        slots = new Semaphore(capacity - pending.size());
        this.writer = Thread.ofVirtual().name("clever-llm-usage-seal").start(this::write);
        this.worker = Thread.ofVirtual().name("clever-llm-usage-journal").start(this::deliver);
    }

    boolean reserve() {
        return !closing && unwritten.get() == 0 && slots.tryAcquire();
    }

    void cancel() {
        slots.release();
    }

    boolean publish(LlmUsageEvent.AttemptCompleted event) {
        var sealed = new CompletableFuture<Boolean>();
        lock.lock();
        try {
            if (closing) {
                failed();
                return false;
            }
            // Every submission already owns a slot, including during retries and shutdown.
            writes.add(new Submission(files.next(), LlmUsageEventCodec.Receipt.capture(event, estimates), sealed));
        } finally {
            lock.unlock();
        }
        try {
            return sealed.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException unavailable) {
            // The writer still owns the reservation and may complete later.
        }
        if (!sealed.isDone()) {
            unwritten.incrementAndGet();
            sealed.whenComplete((ignored, failure) -> unwritten.decrementAndGet());
            metrics.llmUsageWriteFailed();
            // The caller stopped waiting. Only the writer or delivery worker knows the result.
            LOG.error("Cannot confirm local usage journal write");
        }
        return false;
    }

    private void write() {
        var batch = new ArrayList<Submission>(64);
        try {
            while (!closing || !writes.isEmpty()) {
                var next = writes.poll(100, TimeUnit.MILLISECONDS);
                if (next == null) continue;
                batch.add(next);
                writes.drainTo(batch, 63);
                try {
                    for (var item : batch) files.stage(item.name(), item.event());
                    files.syncDirectory();
                    for (var item : batch) {
                        pending.add(new Entry(item.name(), null, 0, System.nanoTime()));
                        item.sealed().complete(true);
                    }
                } catch (IOException | RuntimeException unavailable) {
                    // Even a failed directory sync leaves the whole batch recoverable in memory.
                    unwritten.addAndGet(batch.size());
                    LOG.error("Usage journal append failed. Admission suspended pending local recovery.");
                    for (var item : batch) {
                        failed();
                        pending.add(new Entry(item.name(), item.event(), 1, System.nanoTime()));
                        item.sealed().complete(false);
                    }
                }
                batch.clear();
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            closing = true;
        }
    }

    private void failed() {
        lock.lock();
        try {
            if (++failedEntries == 1) LOG.warn("Usage journal delivery deferred. Retaining unacknowledged entries.");
            health.failed();
            metrics.llmUsageWriteFailed();
        } finally {
            lock.unlock();
        }
    }

    private void delivered(boolean recovered) {
        lock.lock();
        try {
            if (recovered) failedEntries--;
            if (failedEntries == 0) health.delivered();
        } finally {
            lock.unlock();
        }
    }

    private void deliver() {
        try {
            while (true) {
                var entry = pending.poll(100, TimeUnit.MILLISECONDS);
                if (entry == null) {
                    if (closing && !writer.isAlive()) {
                        var next = pending.peek();
                        if (next == null || next.getDelay(TimeUnit.NANOSECONDS) > 0) return;
                    }
                    continue;
                }
                var unsaved = entry.unsaved();
                try {
                    if (unsaved != null) {
                        files.stage(entry.name(), unsaved);
                        files.syncDirectory();
                        unwritten.decrementAndGet();
                        unsaved = null;
                    }
                    consumer.accept(files.read(entry.name()));
                    files.acknowledge(entry.name());
                    slots.release();
                    delivered(entry.failures() != 0);
                } catch (SQLException | IOException | RuntimeException failure) {
                    if (entry.failures() == 0) failed();
                    if (!closing) {
                        long delay = Math.min(30_000L, (long) retryMillis << Math.min(entry.failures(), 10));
                        pending.add(new Entry(
                                entry.name(),
                                unsaved,
                                entry.failures() + 1,
                                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay)));
                    }
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            closing = true;
            // Keep exclusive ownership if a filesystem or JDBC call outlives the close deadline.
            while (writer.isAlive()) {
                try {
                    writer.join();
                } catch (InterruptedException stopped) {
                    writer.interrupt();
                }
            }
            try {
                files.close();
            } catch (IOException failure) {
                LOG.error("Usage journal close failed");
            }
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closing = true;
        } finally {
            lock.unlock();
        }
        try {
            if (!worker.join(Duration.ofSeconds(2))) {
                worker.interrupt();
                if (!worker.join(Duration.ofSeconds(1))) LOG.warn("Usage journal still closing");
            }
        } catch (InterruptedException interrupted) {
            worker.interrupt();
            Thread.currentThread().interrupt();
        }
        if (unwritten.get() > 0) LOG.error("Usage journal stopped with {} unwritten events", unwritten.get());
    }
}
