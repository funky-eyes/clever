package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Bounded process-local delivery with parallel consumers and per-key ordering.
 * Writes are discarded when the queue is full or their configured retry budget is exhausted.
 */
public final class LlmUsageWriteQueue implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmUsageWriteQueue.class);
    private static final int DEFAULT_CAPACITY = 10_000;
    private static final int CONSUMERS = 4;
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);
    private static final int DEFAULT_MAX_RETRIES = 3;
    private static final int DEFAULT_RETRY_INTERVAL_MS = 1000;
    private static final Object DEFAULT_GROUP = new Object();

    @FunctionalInterface
    public interface Write {
        void persist() throws SQLException;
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
                RetrySettings.from(RuntimeSettings.getenv()));
    }

    static int capacityFrom(Map<String, String> settings) {
        int value = RetrySettings.integer(settings, "CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY", DEFAULT_CAPACITY);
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
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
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

    synchronized boolean submitLocal(Object groupKey, Write write) {
        Objects.requireNonNull(groupKey);
        Objects.requireNonNull(write);
        if (!accepting || !slots.tryAcquire()) {
            drop();
            return false;
        }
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
    }

    synchronized void drop() {
        metrics.llmUsageWriteFailed();
        dropped++;
        if (Long.bitCount(dropped) == 1) LOG.warn("LLM usage queue discarded {} writes", dropped);
    }

    int queued() {
        return capacity - slots.availablePermits();
    }

    private void flush() {
        try {
            while (accepting || queued() != 0) {
                var group = ready.poll(100, TimeUnit.MILLISECONDS);
                if (group == null) continue;
                Write write;
                synchronized (this) {
                    write = group.writes.peekFirst();
                }
                Throwable failure = null;
                try {
                    write.persist();
                } catch (SQLException | RuntimeException e) {
                    failure = e;
                }
                var kind = classify(failure);
                synchronized (this) {
                    if (kind == FailureKind.RETRY && group.retries < retrySettings.maxRetries()) {
                        // The initial write is not a retry; each event gets its own bounded budget.
                        group.retries++;
                        long next = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retrySettings.intervalMillis());
                        delayed.add(new DelayedGroup(group, next));
                    } else {
                        if (kind != FailureKind.SUCCESS) drop();
                        group.writes.removeFirst();
                        slots.release();
                        group.retries = 0;
                        if (group.writes.isEmpty()) groups.remove(group.key);
                        else ready.add(group);
                    }
                }
            }
        } catch (InterruptedException closing) {
            Thread.currentThread().interrupt();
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
        synchronized (this) {
            accepting = false;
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
