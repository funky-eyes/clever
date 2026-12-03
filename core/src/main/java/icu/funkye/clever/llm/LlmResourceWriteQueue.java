package icu.funkye.clever.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Bounded ordered resource writes, with capacity reserved before upstream mutation. */
public final class LlmResourceWriteQueue implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmResourceWriteQueue.class);
    private final int capacity;
    private final Duration shutdownTimeout;
    private final ArrayDeque<Write> pending = new ArrayDeque<>();
    private final Thread worker;
    private boolean accepting = true;
    private boolean terminated;
    private int occupied;

    @FunctionalInterface
    interface Write {
        /** Must be safe to retry after an unknown database commit result. */
        void persist() throws SQLException;
    }

    public LlmResourceWriteQueue(int capacity, Duration shutdownTimeout) {
        if (capacity < 1 || shutdownTimeout.isNegative() || shutdownTimeout.isZero())
            throw new IllegalArgumentException("Invalid queue settings");
        this.capacity = capacity;
        this.shutdownTimeout = shutdownTimeout;
        worker = Thread.ofVirtual().name("clever-llm-resource-writes").start(this::flush);
    }

    synchronized Reservation reserve() {
        if (!accepting || occupied == capacity) return null;
        occupied++;
        return new Reservation();
    }

    final class Reservation implements AutoCloseable {
        private boolean completed;

        void submit(Write write) {
            Objects.requireNonNull(write);
            synchronized (LlmResourceWriteQueue.this) {
                if (completed) throw new IllegalStateException("Reservation already completed");
                if (terminated) throw new IllegalStateException("Resource writer has stopped");
                completed = true;
                pending.addLast(write);
                LlmResourceWriteQueue.this.notifyAll();
            }
        }

        @Override
        public void close() {
            synchronized (LlmResourceWriteQueue.this) {
                if (!completed) {
                    completed = true;
                    occupied--;
                    LlmResourceWriteQueue.this.notifyAll();
                }
            }
        }
    }

    /** A constraint failure cannot be repaired by retrying the same invalid binding. */
    static boolean rejectedBinding(SQLException failure) {
        String state = failure.getSQLState();
        return state != null && state.startsWith("23");
    }

    static void reportRejectedBinding() {
        LOG.warn("LLM resource write rejected by durable ownership or binding checks");
    }

    private synchronized Write next() throws InterruptedException {
        while (pending.isEmpty() && (accepting || occupied > 0)) wait();
        return pending.peekFirst();
    }

    private void flush() {
        long delay = 100;
        try {
            Write write;
            while ((write = next()) != null) {
                try {
                    write.persist();
                } catch (SQLException | RuntimeException failure) {
                    if (delay == 100) LOG.warn("LLM resource write is pending; background persistence will retry");
                    TimeUnit.MILLISECONDS.sleep(delay);
                    delay = Math.min(2000, delay * 2);
                    continue;
                }
                synchronized (this) {
                    pending.removeFirst();
                    occupied--;
                    notifyAll();
                }
                delay = 100;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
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
                synchronized (this) {
                    terminated = true;
                    if (occupied > 0)
                        LOG.warn("LLM resource shutdown left {} reservations or writes in memory", occupied);
                }
                worker.interrupt();
            }
        }
    }
}
