package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Bounded process-local delivery with parallel consumers and per-key ordering.
 * Writes are discarded when the queue is full or their configured retry budget is exhausted.
 */
public final class LlmUsageWriteQueue implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

    private static final Logger LOG = LoggerFactory.getLogger(LlmUsageWriteQueue.class);
    private static final int DEFAULT_MEMORY_CAPACITY = 131_072;
    private static final int DEFAULT_DATABASE_CAPACITY = 10_000;
    private static final int CONSUMERS = 4;
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);
    private static final int DEFAULT_MAX_RETRIES = 3;
    private static final int DEFAULT_RETRY_INTERVAL_MS = 1000;
    private static final Object DEFAULT_GROUP = new Object();

    @FunctionalInterface
    public interface Write {
        void persist() throws SQLException;
    }

    private static final int BATCH_SIZE = 128;
    private static final int DEFAULT_BATCH_WINDOW_MS = 1_000;
    private static final long CLOSE_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    @FunctionalInterface
    interface Batch {
        /** False means nothing committed and the ordinary per-record path must be used. */
        boolean persist(List<LlmUsageEvent> events) throws SQLException;
    }

    private record Batched(LlmUsageEvent event, LlmUsageEventConsumer consumer, Batch batch, long deadlineNanos)
            implements Write {
        @Override
        public void persist() throws SQLException {
            consumer.accept(event);
        }
    }

    LlmUsageEventPublisher batchPublisher(LlmUsageEventConsumer consumer, Batch batch) {
        return event -> submitLocal(
                event.requestId(), new Batched(event, consumer, batch, System.nanoTime() + batchWindowNanos));
    }

    private static final class Group {
        final Object key;
        final ArrayDeque<Write> writes = new ArrayDeque<>();
        int retries;

        Group(Object key) {
            this.key = key;
        }
    }

    private record DelayedGroup(Group group, long dueNanos) implements Delayed {
        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(dueNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(dueNanos, ((DelayedGroup) other).dueNanos);
        }
    }

    private final long batchWindowNanos;
    private final int capacity;
    private final Duration shutdownTimeout;
    private final RetrySettings retrySettings;
    private final PlatformRuntimeMetrics metrics;
    private final Semaphore slots;
    private final Map<Object, Group> groups = new HashMap<>();
    private final ArrayBlockingQueue<Group> ready;
    // The semaphore bounds all events, so at most capacity groups can be delayed.
    private final DelayQueue<DelayedGroup> delayed = new DelayQueue<>();
    private final Thread[] workers;
    private final Thread retryWorker;
    private volatile boolean accepting = true;
    private long dropped;

    public LlmUsageWriteQueue(PlatformRuntimeMetrics metrics) {
        this(
                metrics,
                capacityFrom(RuntimeSettings.getenv()),
                SHUTDOWN_TIMEOUT,
                RetrySettings.from(RuntimeSettings.getenv()),
                batchWindowMillisFrom(RuntimeSettings.getenv()));
    }

    static int batchWindowMillisFrom(Map<String, String> settings) {
        String key = "CLEVER_LLM_USAGE_WRITE_BATCH_WINDOW_MS";
        int millis = RetrySettings.integer(settings, key, DEFAULT_BATCH_WINDOW_MS);
        if (millis < 0) throw new IllegalArgumentException(key + " must be nonnegative");
        return millis;
    }

    static int capacityFrom(Map<String, String> settings) {
        int defaultCapacity = "memory".equals(RuntimeSettings.llmAccountingMode(settings))
                ? DEFAULT_MEMORY_CAPACITY
                : DEFAULT_DATABASE_CAPACITY;
        int value = RetrySettings.integer(settings, "CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY", defaultCapacity);
        if (value <= 0) throw new IllegalArgumentException("CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY must be positive");
        return value;
    }

    LlmUsageWriteQueue(PlatformRuntimeMetrics metrics, int capacity, Duration shutdownTimeout) {
        this(metrics, capacity, shutdownTimeout, new RetrySettings(DEFAULT_MAX_RETRIES, DEFAULT_RETRY_INTERVAL_MS));
    }

    record RetrySettings(int maxRetries, int intervalMillis) {
        RetrySettings {
            if (maxRetries < 0 || intervalMillis <= 0)
                throw new IllegalArgumentException(
                        "usage retry count must be nonnegative and interval must be positive");
        }

        static RetrySettings from(Map<String, String> settings) {
            return new RetrySettings(
                    integer(settings, "CLEVER_LLM_USAGE_WRITE_MAX_RETRIES", DEFAULT_MAX_RETRIES),
                    integer(settings, "CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS", DEFAULT_RETRY_INTERVAL_MS));
        }

        private static int integer(Map<String, String> settings, String key, int fallback) {
            String value = settings.get(key);
            if (value == null || value.isBlank()) return fallback;
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException(key + " must be an integer", invalid);
            }
        }
    }

    LlmUsageWriteQueue(
            PlatformRuntimeMetrics metrics, int capacity, Duration shutdownTimeout, RetrySettings retrySettings) {
        this(metrics, capacity, shutdownTimeout, retrySettings, DEFAULT_BATCH_WINDOW_MS);
    }

    private LlmUsageWriteQueue(
            PlatformRuntimeMetrics metrics,
            int capacity,
            Duration shutdownTimeout,
            RetrySettings retrySettings,
            int batchWindowMillis) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.batchWindowNanos = TimeUnit.MILLISECONDS.toNanos(batchWindowMillis);
        this.capacity = capacity;
        this.shutdownTimeout = Objects.requireNonNull(shutdownTimeout);
        this.retrySettings = Objects.requireNonNull(retrySettings);
        this.metrics = Objects.requireNonNull(metrics);
        this.slots = new Semaphore(capacity);
        this.ready = new ArrayBlockingQueue<>(capacity);
        this.workers = new Thread[CONSUMERS];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = Thread.ofVirtual().name("clever-llm-usage-writes").start(this::flush);
        }
        this.retryWorker = Thread.ofVirtual().name("clever-llm-usage-retries").start(this::releaseRetries);
    }

    public boolean submit(Write write) {
        return submitLocal(DEFAULT_GROUP, write);
    }

    /** The typed publisher contains data only; the local queue binds it to its consumer. */
    public LlmUsageEventPublisher publisher(LlmUsageEventConsumer consumer) {
        Objects.requireNonNull(consumer);
        return event -> submitLocal(event.requestId(), () -> consumer.accept(event));
    }

    boolean submitLocal(Object groupKey, Write write) {
        lock.lock();
        try {
            Objects.requireNonNull(groupKey);
            Objects.requireNonNull(write);
            if (!accepting || !slots.tryAcquire()) {
                drop();
                return false;
            }
            metrics.llmUsagePendingChange(1);
            var group = groups.get(groupKey);
            if (group == null) {
                group = new Group(groupKey);
                groups.put(groupKey, group);
                group.writes.addLast(write);
                ready.add(group);
            } else {
                group.writes.addLast(write);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    void drop() {
        lock.lock();
        try {
            metrics.llmUsageWriteFailed();
            dropped++;
            if (Long.bitCount(dropped) == 1) LOG.warn("LLM usage queue discarded {} writes", dropped);
        } finally {
            lock.unlock();
        }
    }

    int queued() {
        return capacity - slots.availablePermits();
    }

    private void flush() {
        try {
            while (accepting || queued() != 0) {
                var group = ready.poll(100, TimeUnit.MILLISECONDS);
                if (group == null) continue;
                var write = head(group);
                if (write instanceof Batched first) flushBatch(group, first);
                else persistOne(group, write);
            }
        } catch (InterruptedException closing) {
            Thread.currentThread().interrupt();
        }
    }

    private Write head(Group group) {
        lock.lock();
        try {
            return group.writes.getFirst();
        } finally {
            lock.unlock();
        }
    }

    // Only one head per key can be ready. Keep its permit through the entire commit or retry.
    private void flushBatch(Group firstGroup, Batched first) throws InterruptedException {
        var batch = new ArrayList<Group>();
        var events = new ArrayList<LlmUsageEvent>();
        batch.add(firstGroup);
        events.add(first.event());
        // A retry or a second event for the same request may already have waited behind its predecessor.
        long deadline = first.deadlineNanos();
        while (batch.size() < BATCH_SIZE) {
            long left = deadline - System.nanoTime();
            Group next;
            if (accepting && left > 0) {
                // Recheck shutdown without interrupting a worker that might already be in a JDBC transaction.
                next = ready.poll(Math.min(left, CLOSE_CHECK_NANOS), TimeUnit.NANOSECONDS);
                if (next == null) continue;
            } else {
                next = ready.poll();
                if (next == null) break;
            }
            if (!(head(next) instanceof Batched item) || item.batch() != first.batch()) {
                ready.add(next);
                break;
            }
            batch.add(next);
            events.add(item.event());
            if (item.deadlineNanos() - deadline < 0) deadline = item.deadlineNanos();
        }
        try {
            if (first.batch().persist(events)) {
                for (var group : batch) complete(group, FailureKind.SUCCESS);
                return;
            }
        } catch (SQLException | RuntimeException failure) {
            if (classify(failure) == FailureKind.RETRY) {
                for (var group : batch) complete(group, FailureKind.RETRY);
                return;
            }
            // A duplicate or invalid record must not discard unrelated writes.
        }
        for (var group : batch) persistOne(group, head(group));
    }

    private void persistOne(Group group, Write write) {
        try {
            write.persist();
        } catch (SQLException | RuntimeException failure) {
            complete(group, classify(failure));
            return;
        }
        complete(group, FailureKind.SUCCESS);
    }

    private void complete(Group group, FailureKind kind) {
        lock.lock();
        try {
            if (kind == FailureKind.RETRY && group.retries < retrySettings.maxRetries()) {
                group.retries++;
                long next = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retrySettings.intervalMillis());
                delayed.add(new DelayedGroup(group, next));
            } else {
                if (kind != FailureKind.SUCCESS) drop();
                group.writes.removeFirst();
                metrics.llmUsagePendingChange(-1);
                slots.release();
                group.retries = 0;
                if (group.writes.isEmpty()) groups.remove(group.key);
                else ready.add(group);
            }
        } finally {
            lock.unlock();
        }
    }

    private void releaseRetries() {
        try {
            while (accepting || queued() != 0) {
                var next = delayed.poll(100, TimeUnit.MILLISECONDS);
                if (next != null) ready.add(next.group());
            }
        } catch (InterruptedException closing) {
            Thread.currentThread().interrupt();
        }
    }

    private enum FailureKind {
        SUCCESS,
        RETRY,
        DISCARD
    }

    private static FailureKind classify(Throwable failure) {
        if (failure == null) return FailureKind.SUCCESS;
        var pending = new ArrayDeque<Throwable>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(failure);
        boolean sawSql = false;
        boolean recordFailure = false;
        while (!pending.isEmpty() && seen.size() < 128) {
            var current = pending.removeFirst();
            if (!seen.add(current)) continue;
            if (current instanceof SQLException sql) {
                sawSql = true;
                String state = sql.getSQLState();
                if (sql instanceof java.sql.SQLTransientConnectionException
                        || sql instanceof java.sql.SQLNonTransientConnectionException
                        || sql instanceof java.sql.SQLInvalidAuthorizationSpecException
                        || state != null && (state.startsWith("08") || state.startsWith("28"))
                        || sql.getErrorCode() == 1044
                        || sql.getErrorCode() == 1045) return FailureKind.RETRY;
                if (sql instanceof java.sql.SQLDataException
                        || sql instanceof java.sql.SQLIntegrityConstraintViolationException
                        || state != null && (state.startsWith("22") || state.startsWith("23"))) recordFailure = true;
                if (sql.getNextException() != null) pending.addLast(sql.getNextException());
            }
            if (current.getCause() != null) pending.addLast(current.getCause());
        }
        if (!pending.isEmpty()) return FailureKind.RETRY;
        if (recordFailure) return FailureKind.DISCARD;
        return sawSql ? FailureKind.RETRY : FailureKind.DISCARD;
    }

    @Override
    public void close() throws InterruptedException {
        lock.lock();
        try {
            accepting = false;
        } finally {
            lock.unlock();
        }
        long deadline = System.nanoTime() + shutdownTimeout.toNanos();
        try {
            for (var worker : workers) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                worker.join(Duration.ofNanos(remaining));
            }
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) retryWorker.join(Duration.ofNanos(remaining));
        } finally {
            boolean alive = false;
            for (var worker : workers) {
                if (worker.isAlive()) {
                    alive = true;
                    worker.interrupt();
                }
            }
            if (retryWorker.isAlive()) {
                alive = true;
                retryWorker.interrupt();
            }
            if (alive && queued() > 0) LOG.warn("LLM usage shutdown left {} writes in memory", queued());
        }
    }
}
