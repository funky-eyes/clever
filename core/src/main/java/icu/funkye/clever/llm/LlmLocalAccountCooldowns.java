package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;

import java.util.LinkedHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/** Short-lived account cooldowns applied before asynchronous persistence. */
final class LlmLocalAccountCooldowns {
    private final ReentrantLock lock = new ReentrantLock();

    private static final int MAX_ENTRIES = 8192;

    private record Key(String provider, long providerVersion, String account, long accountVersion, boolean primary) {}

    private final LinkedHashMap<Key, Long> deadlines = new LinkedHashMap<>(16, 0.75f, true);
    private final LongSupplier clock;
    private Object generation;

    LlmLocalAccountCooldowns() {
        this(System::nanoTime);
    }

    LlmLocalAccountCooldowns(LongSupplier clock) {
        this.clock = clock;
    }

    void limited(Object snapshot, LlmRegistry.Route route, LlmProviderAccountStore.Selection account, long millis) {
        lock.lock();
        try {
            use(snapshot);
            if (millis <= 0) return;
            long now = clock.getAsLong();
            long until = now + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis);
            deadlines.merge(key(route, account), until, Math::max);
            if (deadlines.size() > MAX_ENTRIES) deadlines.pollFirstEntry();
        } finally {
            lock.unlock();
        }
    }

    LlmProviderAccountStore.Plan apply(Object snapshot, LlmRegistry.Route route, LlmProviderAccountStore.Plan plan) {
        lock.lock();
        try {
            use(snapshot);
            long now = clock.getAsLong();
            return new LlmProviderAccountStore.Plan(
                    plan.pooled(),
                    plan.choices().stream()
                            .map(account -> {
                                var key = key(route, account);
                                Long until = deadlines.get(key);
                                long remaining = until == null
                                        ? 0
                                        : Math.max(
                                                0, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(until - now) + 1);
                                if (until != null && until - now <= 0) {
                                    deadlines.remove(key);
                                    remaining = 0;
                                }
                                return new LlmProviderAccountStore.Selection(
                                        account.id(),
                                        account.version(),
                                        account.primary(),
                                        Math.max(account.cooldownRemainingMillis(), remaining));
                            })
                            .toList());
        } finally {
            lock.unlock();
        }
    }

    private void use(Object snapshot) {
        if (generation != snapshot) {
            if (generation instanceof JdbcLlmCompositeSnapshotLoader.Snapshot oldSnapshot
                    && snapshot instanceof JdbcLlmCompositeSnapshotLoader.Snapshot newSnapshot) {
                deadlines.keySet().removeIf(key -> !newSnapshot
                        .routes()
                        .sameAccountCredential(oldSnapshot.routes(), key.provider()));
            } else deadlines.clear();
            generation = snapshot;
        }
    }

    private static Key key(LlmRegistry.Route route, LlmProviderAccountStore.Selection account) {
        return new Key(route.providerId(), route.providerVersion(), account.id(), account.version(), account.primary());
    }
}
