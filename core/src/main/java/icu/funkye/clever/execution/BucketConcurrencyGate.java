package icu.funkye.clever.execution;

import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;

import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;

/** Optional per-replica in-flight limit backed by a bucket whose clock never advances. */
public final class BucketConcurrencyGate {
    private static final TimeMeter FROZEN_TIME = new TimeMeter() {
        @Override
        public long currentTimeNanos() {
            return 0;
        }

        @Override
        public boolean isWallClockBased() {
            return false;
        }
    };

    private final Bucket bucket;
    private final ConcurrentLinkedQueue<Thread> waiters = new ConcurrentLinkedQueue<>();

    public BucketConcurrencyGate(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("concurrency capacity must be positive");
        // Bucket4j requires a refill rule; the frozen clock makes only release() restore a permit.
        bucket = Bucket.builder()
                .addLimit(limit -> limit.capacity(capacity).refillGreedy(1, Duration.ofSeconds(1)))
                .withCustomTimePrecision(FROZEN_TIME)
                .build();
    }

    public boolean tryAcquire() {
        return bucket.tryConsume(1);
    }

    public boolean tryAcquire(long timeoutNanos) throws InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        if (waiters.isEmpty() && tryAcquire()) return true;
        if (timeoutNanos <= 0) return false;
        long started = System.nanoTime();
        Thread thread = Thread.currentThread();
        waiters.add(thread);
        try {
            for (; ; ) {
                if (Thread.interrupted()) throw new InterruptedException();
                if (waiters.peek() == thread && tryAcquire()) return true;
                long remaining = timeoutNanos - (System.nanoTime() - started);
                if (remaining <= 0) return false;
                LockSupport.parkNanos(this, remaining);
            }
        } finally {
            boolean wasHead = waiters.peek() == thread;
            waiters.remove(thread);
            if (wasHead) wakeHead();
        }
    }

    public void release() {
        bucket.addTokens(1);
        wakeHead();
    }

    private void wakeHead() {
        Thread waiter = waiters.peek();
        if (waiter != null) LockSupport.unpark(waiter);
    }
}
