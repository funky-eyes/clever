package icu.funkye.clever.ratelimit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.TimeMeter;
import io.github.bucket4j.TokensInheritanceStrategy;
import io.github.bucket4j.local.SynchronizationStrategy;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/** Local Bucket4j token buckets. Entries are retired only after active requests have left. */
final class ReplicaTokenBucketStore {
    private static final long IDLE_GRACE_MILLIS = 120_000;
    private static final int RETIRED = -1;
    private static final int UPDATING = -2;

    private record Key(String policy, String scope) {}

    private record Config(int limit, long period, int burst) {
        BucketConfiguration configuration() {
            return BucketConfiguration.builder()
                    .addLimit(Bandwidth.builder()
                            .capacity(burst)
                            .refillGreedy(limit, Duration.ofMillis(period))
                            .build())
                    .build();
        }

        long retentionMillis() {
            long total = Math.multiplyExact((long) burst, period);
            long horizon = Math.addExact(total / limit, total % limit == 0 ? 0 : 1);
            return Math.addExact(Math.max(period, horizon), IDLE_GRACE_MILLIS);
        }
    }

    // Access is serialized with bucket operations and exclusive configuration updates.
    private static final class Clock implements TimeMeter {
        private long nanos;

        Clock(long millis) {
            nanos = TimeUnit.MILLISECONDS.toNanos(millis);
        }

        long advance(long millis) {
            nanos = Math.max(nanos, TimeUnit.MILLISECONDS.toNanos(millis));
            return nanos;
        }

        @Override
        public long currentTimeNanos() {
            return nanos;
        }

        @Override
        public boolean isWallClockBased() {
            return false;
        }
    }

    private static final class Entry {
        private final ReentrantLock lock = new ReentrantLock();

        final AtomicInteger users = new AtomicInteger();
        final AtomicLong expiresAt = new AtomicLong();
        final Clock clock;
        final Bucket bucket;
        volatile Config config;

        Entry(Config config, long now) {
            this.config = config;
            clock = new Clock(now);
            bucket = Bucket.builder()
                    .addLimit(Bandwidth.builder()
                            .capacity(config.burst())
                            .refillGreedy(config.limit(), Duration.ofMillis(config.period()))
                            .build())
                    .withCustomTimePrecision(clock)
                    .withSynchronizationStrategy(SynchronizationStrategy.NONE)
                    .build();
        }

        boolean enter() {
            for (; ; ) {
                int current = users.get();
                if (current == RETIRED) return false;
                if (current == UPDATING) {
                    pause();
                } else if (users.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }

        void configure(Config target, long now) {
            if (!users.compareAndSet(0, UPDATING)) {
                pause();
                return;
            }
            try {
                if (!config.equals(target)) {
                    // Account for elapsed time under the old policy before changing refill speed.
                    clock.advance(now);
                    bucket.replaceConfiguration(target.configuration(), TokensInheritanceStrategy.AS_IS);
                    config = target;
                }
            } finally {
                users.set(0);
            }
        }
    }

    private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();

    RateLimitResult acquire(String policy, String scope, long now, int limit, long period, int burst) {
        Key key = new Key(policy, scope);
        Config config = new Config(limit, period, burst);
        long expires = Math.addExact(now, config.retentionMillis());
        for (; ; ) {
            Entry entry = entries.get(key);
            if (entry == null) {
                Entry created = new Entry(config, now);
                Entry existing = entries.putIfAbsent(key, created);
                entry = existing == null ? created : existing;
            }
            if (!entry.enter()) {
                // The cleanup thread owns removal or reactivation after marking an entry retired.
                pause();
                continue;
            }
            if (!entry.config.equals(config)) {
                entry.users.decrementAndGet();
                entry.configure(config, now);
                continue;
            }
            try {
                entry.expiresAt.accumulateAndGet(expires, Math::max);
                ConsumptionProbe probe;
                long effectiveMillis;
                entry.lock.lock();
                try {
                    // Keep the probe's refill state and clock sample in the same order.
                    // Configuration updates already exclude active callers through users.
                    effectiveMillis = TimeUnit.NANOSECONDS.toMillis(entry.clock.advance(now));
                    probe = entry.bucket.tryConsumeAndReturnRemaining(1);
                } finally {
                    entry.lock.unlock();
                }
                long wait = probe.isConsumed() ? probe.getNanosToWaitForReset() : probe.getNanosToWaitForRefill();
                long waitMillis = TimeUnit.NANOSECONDS.toMillis(wait);
                if (wait % 1_000_000 != 0) waitMillis = Math.addExact(waitMillis, 1);
                long resetMillis = Math.addExact(effectiveMillis, waitMillis);
                return new RateLimitResult(
                        probe.isConsumed(),
                        probe.getRemainingTokens(),
                        Math.floorDiv(Math.addExact(resetMillis, 999), 1_000));
            } finally {
                entry.users.decrementAndGet();
            }
        }
    }

    int cleanup(long now) {
        AtomicInteger removed = new AtomicInteger();
        entries.forEach((key, entry) -> {
            if (now <= entry.expiresAt.get() || !entry.users.compareAndSet(0, RETIRED)) return;
            if (now <= entry.expiresAt.get()) {
                entry.users.set(0);
            } else if (entries.remove(key, entry)) {
                removed.incrementAndGet();
            }
        });
        return removed.get();
    }

    void clear() {
        entries.clear();
    }

    private static void pause() {
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("rate-limit operation interrupted");
        }
        // Do not busy-spin or pin a virtual-thread carrier during a rare policy change or eviction.
        LockSupport.parkNanos(1_000);
    }
}
