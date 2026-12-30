package icu.funkye.clever.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReplicaTokenBucketContentionTest {
    private final ReplicaTokenBucketStore store = new ReplicaTokenBucketStore();
    private ConcurrentHashMap<Object, Object> entries;
    private Object key;
    private Object entry;
    private AtomicInteger users;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void exhaustBucket() throws Exception {
        assertThat(acquire(1_000, 1).allowed()).isTrue();
        entries = (ConcurrentHashMap<Object, Object>) read(store, "entries");
        key = entries.keys().nextElement();
        entry = entries.get(key);
        users = (AtomicInteger) read(entry, "users");
    }

    @Test
    void policyChangeWaitsForActiveRequestAndInterruptDoesNotMintTokens() throws Exception {
        try (var callers = Executors.newFixedThreadPool(2)) {
            Future<RateLimitResult> active;
            Future<RateLimitResult> change;
            var entryLock = (ReentrantLock) read(entry, "lock");
            entryLock.lock();
            try {
                active = awaitContender(callers, 1, Thread.State.WAITING);
                assertThat(users.get()).isOne();
                var interrupted = callers.submit(() -> {
                    Thread.currentThread().interrupt();
                    return acquire(1_000, 2);
                });
                assertThatThrownBy(() -> interrupted.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IllegalStateException.class)
                        .hasRootCauseMessage("rate-limit operation interrupted");
                assertThat(users.get()).isOne();
                change = awaitContender(callers, 2, Thread.State.TIMED_WAITING);
            } finally {
                entryLock.unlock();
            }
            assertThat(active.get(5, TimeUnit.SECONDS).allowed()).isFalse();
            assertThat(change.get(5, TimeUnit.SECONDS).allowed()).isFalse();
            assertThat(users.get()).isZero();
            assertThat(acquire(1_499, 2).allowed()).isFalse();
            assertThat(acquire(1_500, 2).allowed()).isTrue();
            assertThat(acquire(1_500, 2).allowed()).isFalse();
        }
    }

    @Test
    void admissionWaitsForExclusiveConfigurationUpdate() throws Exception {
        // Hold exactly the marker owned by configure() while it replaces the Bucket4j configuration.
        int updating = (int) read(store, "UPDATING");
        try (var callers = Executors.newSingleThreadExecutor()) {
            Future<RateLimitResult> pending;
            assertThat(users.compareAndSet(0, updating)).isTrue();
            try {
                pending = awaitContender(callers, 1, Thread.State.TIMED_WAITING);
            } finally {
                assertThat(users.getAndSet(0)).isEqualTo(updating);
            }
            assertThat(pending.get(5, TimeUnit.SECONDS).allowed()).isFalse();
            assertThat(users.get()).isZero();
            assertThat(acquire(2_000, 1).allowed()).isTrue();
        }
    }

    @Test
    void losingPublisherUsesAlreadyExhaustedWinner() throws Exception {
        entries.remove(key);
        try (var callers = Executors.newSingleThreadExecutor()) {
            var pending = new AtomicReference<Future<RateLimitResult>>();
            // Reserve the empty bin so get misses and putIfAbsent waits for the winner.
            entries.computeIfAbsent(key, ignored -> {
                pending.set(awaitContender(callers, 1, Thread.State.BLOCKED));
                return entry;
            });
            assertThat(pending.get().get(5, TimeUnit.SECONDS).allowed()).isFalse();
            assertThat(entries.get(key)).isSameAs(entry);
            assertThat(acquire(1_000, 1).allowed()).isFalse();
        }
    }

    private RateLimitResult acquire(long now, int limit) {
        return store.acquire("policy", "scope", now, limit, 1_000, 1);
    }

    private Future<RateLimitResult> awaitContender(ExecutorService callers, int limit, Thread.State expected) {
        var worker = new AtomicReference<Thread>();
        var result = callers.submit(() -> {
            worker.set(Thread.currentThread());
            return acquire(1_000, limit);
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!result.isDone() && System.nanoTime() < deadline) {
            var thread = worker.get();
            if (thread != null && thread.getState() == expected) {
                if (expected == Thread.State.TIMED_WAITING) return result;
                var info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
                if (info != null
                        && info.getLockOwnerId() == Thread.currentThread().threadId()) return result;
            }
            Thread.yield();
        }
        throw new AssertionError("Contender did not reach " + expected);
    }

    private static Object read(Object target, String name) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
