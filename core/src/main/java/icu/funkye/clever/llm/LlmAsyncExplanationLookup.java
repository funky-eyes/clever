package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Nonblocking, bounded owner-scoped explanation reads with background JDBC lookup. */
final class LlmAsyncExplanationLookup implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

    private static final int CAPACITY = 8192; // Same bound as in-flight accounting attempts.
    private static final long RETENTION_NANOS = Duration.ofHours(24).toNanos();
    private static final long RETRY_NANOS = Duration.ofSeconds(1).toNanos();

    private record Key(String scope, String requestId, String identityKey) {}

    private record RequestKey(String scope, String requestId) {}

    private record Ownership(Key key, LlmUsageStore.ExplanationOwner owner) {}

    record View(LlmUsageStore.RouteExplanation explanation, List<LlmUsageStore.Attempt> attempts) {
        View {
            attempts = List.copyOf(attempts);
        }
    }

    private record Entry(View view, long expiresAt, long refreshAfter, boolean dirty) {}

    private final JdbcLlmUsageStore durable;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<RequestKey, Ownership> owners = new HashMap<>();
    private final Set<Key> pending = new HashSet<>();
    private boolean closed;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
            0,
            1,
            1,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256),
            Thread.ofVirtual().name("clever-llm-explanation-lookup").factory());

    LlmAsyncExplanationLookup(JdbcLlmUsageStore durable) {
        this.durable = durable;
    }

    void remember(String id, LlmUsageStore.ExplanationOwner owner, LlmUsageStore.RouteExplanation value) {
        lock.lock();
        try {
            if (closed || owner.identityKey() == null) return;
            long now = System.nanoTime();
            var key = new Key(owner.scope(), id, owner.identityKey());
            put(key, new Entry(new View(value, List.of()), now + RETENTION_NANOS, now, true));
            owners.put(new RequestKey(owner.scope(), id), new Ownership(key, owner));
        } finally {
            lock.unlock();
        }
    }

    void finish(LlmUsageStore.ExplanationOwner owner, String id, LlmUsageStore.GuardedStreamOutcome outcome) {
        lock.lock();
        try {
            var ownership = owners.get(new RequestKey(owner.scope(), id));
            if (ownership == null || !ownership.owner().equals(owner)) return;
            var key = ownership.key();
            var entry = key == null ? null : entries.get(key);
            if (entry == null || entry.view() == null) return;
            var value = entry.view().explanation();
            if (!LlmUsageStore.GUARDED_STREAM_PENDING.equals(value.reason())) return;
            var updated = new LlmUsageStore.RouteExplanation(
                    value.alias(),
                    value.strategy(),
                    value.status(),
                    outcome.reason(),
                    value.skips(),
                    value.attemptFailures());
            put(key, new Entry(new View(updated, entry.view().attempts()), entry.expiresAt(), System.nanoTime(), true));
        } finally {
            lock.unlock();
        }
    }

    LlmUsageStore.ExplanationOwner owner(String scope, String id) {
        lock.lock();
        try {
            var ownership = owners.get(new RequestKey(scope, id));
            return ownership == null ? null : ownership.owner();
        } finally {
            lock.unlock();
        }
    }

    View lookup(String scope, String id, String identity) {
        lock.lock();
        try {
            if (closed || identity == null) return null;
            var key = new Key(scope, id, identity);
            long now = System.nanoTime();
            var cached = entries.get(key);
            if (cached != null && cached.expiresAt() - now <= 0) {
                remove(key);
                cached = null;
            }
            if ((cached == null || cached.view() != null && cached.refreshAfter() - now <= 0) && pending.add(key)) {
                var expected = cached;
                try {
                    worker.execute(() -> load(key, expected));
                } catch (RejectedExecutionException unavailable) {
                    pending.remove(key);
                }
            }
            return cached == null ? null : cached.view();
        } finally {
            lock.unlock();
        }
    }

    private void load(Key key, Entry expected) {
        long started = System.nanoTime();
        Entry loaded = null;
        try {
            var saved = durable.ownedExplanation(key.scope(), key.requestId(), key.identityKey());
            if (expected != null
                    && expected.dirty()
                    && (saved == null || !expected.view().explanation().equals(saved.value()))) {
                // Do not replace a queued local explanation with an older database state.
                loaded = new Entry(expected.view(), expected.expiresAt(), started + RETRY_NANOS, true);
            } else if (saved == null) {
                loaded = new Entry(null, started + RETRY_NANOS, started + RETRY_NANOS, false);
            } else {
                var value = saved.value();
                var attempts = "stream_opened".equals(value.reason())
                        ? durable.explanationAttempts(key.scope(), key.requestId())
                        : List.<LlmUsageStore.Attempt>of();
                long life = TimeUnit.MILLISECONDS.toNanos(saved.remainingMillis());
                loaded = new Entry(new View(value, attempts), started + life, started + RETRY_NANOS, false);
            }
        } catch (SQLException | RuntimeException unavailable) {
            // Failed background reads remain misses; request handling never waits for JDBC.
        }
        lock.lock();
        try {
            pending.remove(key);
            if (!closed && loaded != null && entries.get(key) == expected && loaded.expiresAt() - System.nanoTime() > 0)
                put(key, loaded);
        } finally {
            lock.unlock();
        }
    }

    private void put(Key key, Entry value) {
        entries.put(key, value);
        while (entries.size() > CAPACITY) remove(entries.keySet().iterator().next());
    }

    private void remove(Key key) {
        entries.remove(key);
        owners.computeIfPresent(
                new RequestKey(key.scope(), key.requestId()),
                (ignored, owner) -> owner.key().equals(key) ? null : owner);
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            worker.shutdownNow();
            entries.clear();
            owners.clear();
            pending.clear();
        } finally {
            lock.unlock();
        }
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
