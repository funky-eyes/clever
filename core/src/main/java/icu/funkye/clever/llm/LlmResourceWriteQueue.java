package icu.funkye.clever.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Bounded ordered resource writes, with capacity reserved before upstream mutation. */
public final class LlmResourceWriteQueue implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition workChanged = lock.newCondition();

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

    Reservation reserve() {
        lock.lock();
        try {
            if (!accepting || occupied == capacity) return null;
            occupied++;
            return new Reservation();
        } finally {
            lock.unlock();
        }
    }

    final class Reservation implements AutoCloseable {
        private boolean completed;

        void submit(Write write) {
            Objects.requireNonNull(write);
            LlmResourceWriteQueue.this.lock.lock();
            try {
                if (completed) throw new IllegalStateException("Reservation already completed");
                if (terminated) throw new IllegalStateException("Resource writer has stopped");
                completed = true;
                pending.addLast(write);
                workChanged.signalAll();
            } finally {
                LlmResourceWriteQueue.this.lock.unlock();
            }
        }

        @Override
        public void close() {
            LlmResourceWriteQueue.this.lock.lock();
            try {
                if (!completed) {
                    completed = true;
                    occupied--;
                    workChanged.signalAll();
                }
            } finally {
                LlmResourceWriteQueue.this.lock.unlock();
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

    private Write next() throws InterruptedException {
        lock.lock();
        try {
            while (pending.isEmpty() && (accepting || occupied > 0)) workChanged.await();
            return pending.peekFirst();
        } finally {
            lock.unlock();
        }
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
                lock.lock();
                try {
                    pending.removeFirst();
                    occupied--;
                    workChanged.signalAll();
                } finally {
                    lock.unlock();
                }
                delay = 100;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() throws InterruptedException {
        lock.lock();
        try {
            accepting = false;
            workChanged.signalAll();
        } finally {
            lock.unlock();
        }
        boolean drained = false;
        try {
            drained = worker.join(shutdownTimeout);
        } finally {
            if (!drained) {
                lock.lock();
                try {
                    terminated = true;
                    if (occupied > 0)
                        LOG.warn("LLM resource shutdown left {} reservations or writes in memory", occupied);
                } finally {
                    lock.unlock();
                }
                worker.interrupt();
            }
        }
    }
}
