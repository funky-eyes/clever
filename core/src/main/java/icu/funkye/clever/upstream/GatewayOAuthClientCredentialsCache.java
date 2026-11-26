package icu.funkye.clever.upstream;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Per-replica client-credentials cache; keys are opaque configuration fingerprints. */
final class GatewayOAuthClientCredentialsCache implements OAuthCacheMaintenance.Cache {
    private static final long SKEW_SECONDS = 60;
    private static final Entry RETIRED = new Entry(null, 0, 0);
    private final ConcurrentHashMap<String, AtomicReference<Entry>> slots = new ConcurrentHashMap<>();

    GatewayOAuthClientCredentialsCache() {
        OAuthCacheMaintenance.register(this);
    }

    record Entry(String token, long startedNanos, long freshNanos) {
        boolean fresh(long now) {
            return token != null && freshNanos > 0 && now - startedNanos < freshNanos;
        }

        @Override
        public String toString() {
            return "Entry[redacted]";
        }
    }

    record Reservation(String key, AtomicReference<Entry> slot, Entry observed) {
        String cached(long now) {
            return observed != null && observed.fresh(now) ? observed.token() : null;
        }
    }

    Reservation reserve(String key, long now) {
        while (true) {
            AtomicReference<Entry> existing = slots.get(key);
            if (existing != null) {
                Entry observed = existing.get();
                if (observed == RETIRED) {
                    removeRetired(key, existing);
                    continue;
                }
                return new Reservation(key, existing, observed);
            }
            var initial = new Entry(null, now, 0);
            var slot = new AtomicReference<>(initial);
            if (slots.putIfAbsent(key, slot) == null) return new Reservation(key, slot, initial);
        }
    }

    void publish(Reservation reservation, String token, long now, long lifetimeSeconds) {
        if (reservation.slot() == null || lifetimeSeconds <= SKEW_SECONDS) return;
        long freshNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(lifetimeSeconds - SKEW_SECONDS);
        reservation.slot().compareAndSet(reservation.observed(), new Entry(token, now, freshNanos));
    }

    void invalidate(String key, String rejected) {
        if (key == null || rejected == null) return;
        AtomicReference<Entry> slot = slots.get(key);
        if (slot == null) return;
        while (true) {
            Entry current = slot.get();
            if (current == null
                    || current.token() == null
                    || !java.security.MessageDigest.isEqual(
                            current.token().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            rejected.getBytes(java.nio.charset.StandardCharsets.UTF_8))) return;
            if (slot.compareAndSet(current, RETIRED)) {
                removeRetired(key, slot);
                return;
            }
        }
    }

    void cleanExpired(long now) {
        slots.forEach((key, slot) -> {
            Entry observed = slot.get();
            if (observed == RETIRED || (!observed.fresh(now) && slot.compareAndSet(observed, RETIRED))) {
                removeRetired(key, slot);
            }
        });
    }

    @Override
    public void evictExpired() {
        cleanExpired(System.nanoTime());
    }

    int size() {
        return slots.size();
    }

    private void removeRetired(String key, AtomicReference<Entry> slot) {
        if (slot.get() == RETIRED) slots.remove(key, slot);
    }
}
