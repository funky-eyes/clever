package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** A bounded FIFO for usage writes. Only its worker waits on JDBC. */
public final class LlmUsageWriteQueue implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmUsageWriteQueue.class);
    private static final int CAPACITY = 8192;
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);
    private static final long MIN_RETRY_MS = 100;
    private static final long MAX_RETRY_MS = 2000;

    @FunctionalInterface
    public interface Write {
        void persist() throws SQLException;
    }

    private final int capacity;
    private final Duration shutdownTimeout;
    private final PlatformRuntimeMetrics metrics;
    private final ArrayDeque<Write> pending;
    private final Thread worker;
    private boolean accepting = true;
    private long dropped;

    public LlmUsageWriteQueue(PlatformRuntimeMetrics metrics) {
        this(metrics, CAPACITY, SHUTDOWN_TIMEOUT);
    }

    LlmUsageWriteQueue(PlatformRuntimeMetrics metrics, int capacity, Duration shutdownTimeout) {
        this.capacity = capacity;
        this.shutdownTimeout = shutdownTimeout;
        this.metrics = metrics;
        this.pending = new ArrayDeque<>(capacity);
        this.worker = Thread.ofVirtual().name("clever-llm-usage-writes").start(this::flush);
    }

    public synchronized boolean submit(Write write) {
        if (!accepting || pending.size() == capacity) {
            drop();
            return false;
        }
        pending.addLast(write);
        notifyAll();
        return true;
    }

    synchronized void drop() {
        metrics.llmUsageWriteFailed();
        dropped++;
        if (Long.bitCount(dropped) == 1) LOG.warn("LLM usage queue discarded {} writes", dropped);
    }

    synchronized int queued() {
        return pending.size();
    }

    private synchronized Write next() throws InterruptedException {
        while (pending.isEmpty() && accepting) wait();
        return pending.peekFirst();
    }

    private void flush() {
        long retryMillis = MIN_RETRY_MS;
        try {
            Write write;
            while ((write = next()) != null && !Thread.currentThread().isInterrupted()) {
                try {
                    write.persist();
                } catch (SQLException | RuntimeException failure) {
                    if (retryable(failure)) {
                        if (retryMillis == MIN_RETRY_MS)
                            LOG.warn("LLM usage writes are queued while storage is unavailable");
                        TimeUnit.MILLISECONDS.sleep(retryMillis);
                        retryMillis = Math.min(MAX_RETRY_MS, retryMillis * 2);
                        continue;
                    }
                    drop();
                }
                synchronized (this) {
                    pending.removeFirst();
                }
                retryMillis = MIN_RETRY_MS;
            }
        } catch (InterruptedException closing) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean retryable(Throwable failure) {
        // Drivers and pools can wrap the original exception in either a cause or
        // SQLException's next-exception chain. Bound traversal and guard cycles.
        var pending = new ArrayDeque<Throwable>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean sawSql = false;
        boolean recordFailure = false;
        pending.add(failure);
        while (!pending.isEmpty() && seen.size() < 128) {
            var current = pending.removeFirst();
            if (!seen.add(current)) continue;
            if (current instanceof SQLException sql) {
                sawSql = true;
                var state = sql.getSQLState();
                if (sql instanceof java.sql.SQLTransientException
                        || sql instanceof java.sql.SQLRecoverableException
                        || sql instanceof java.sql.SQLNonTransientConnectionException
                        || sql instanceof java.sql.SQLInvalidAuthorizationSpecException
                        || state != null
                                && (state.startsWith("08")
                                        || state.startsWith("28")
                                        || state.startsWith("3D")
                                        || "90067".equals(state)
                                        || "90121".equals(state)
                                        || state.startsWith("40")
                                        || state.startsWith("53")
                                        || state.startsWith("57")
                                        || state.startsWith("58")
                                        || "42501".equals(state))
                        || sql.getErrorCode() == 1044
                        || sql.getErrorCode() == 1045
                        || sql.getErrorCode() == 1142
                        || sql.getErrorCode() == 1143
                        || sql.getErrorCode() == 1205
                        || sql.getErrorCode() == 1213
                        || sql.getErrorCode() == 1227) return true;
                if (sql instanceof java.sql.SQLIntegrityConstraintViolationException
                        || sql instanceof java.sql.SQLDataException
                        || state != null && (state.startsWith("22") || state.startsWith("23"))) recordFailure = true;
                if (sql.getNextException() != null) pending.addLast(sql.getNextException());
            }
            if (current.getCause() != null) pending.addLast(current.getCause());
        }
        // A truncated chain can still conceal a storage failure; retain it.
        if (!pending.isEmpty()) return true;
        // Unknown SQL states may reflect a repairable database or configuration
        // fault. Only a confirmed record-specific data/constraint error is dropped.
        return sawSql && !recordFailure;
    }

    @Override
    public void close() throws InterruptedException {
        synchronized (this) {
            accepting = false;
            notifyAll();
        }
        boolean drained = false;
        try {
            drained = worker.join(shutdownTimeout);
        } finally {
            if (!drained) {
                worker.interrupt();
                synchronized (this) {
                    if (!pending.isEmpty()) LOG.warn("LLM usage shutdown left {} writes in memory", pending.size());
                }
            }
        }
    }
}
