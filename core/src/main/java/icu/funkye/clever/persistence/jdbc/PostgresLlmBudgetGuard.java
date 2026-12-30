package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageStore;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.LinkedHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Local scheduling hints learned from committed PostgreSQL holds. A cold start, peer replay, policy
 * change or eviction can only affect scheduling and query choice. Every attempt still goes through the
 * authoritative database predicates and locks. Never wait or borrow a connection while holding the map lock.
 */
final class PostgresLlmBudgetGuard {
    private final ReentrantLock lock = new ReentrantLock();

    private static final int TEAM_SLOTS = 2;
    private static final long POLICY_NANOS = TimeUnit.SECONDS.toNanos(10);
    // A one-hour Realtime session can outlive many changes to its team's policy.
    private static final long ATTEMPT_NANOS = TimeUnit.HOURS.toNanos(2);

    private record Route(String team, String provider, String wireModel) {}

    private record Hint<T>(long observed, T value) {}

    interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private final LinkedHashMap<String, Hint<Semaphore>> teams = new LinkedHashMap<>();
    private final LinkedHashMap<Route, Hint<String>> prices = new LinkedHashMap<>();
    private final LinkedHashMap<LlmUsageStore.Key, Hint<String>> attempts = new LinkedHashMap<>();
    private final int capacity;
    private final long waitMillis;
    private final LongSupplier clock;
    private volatile Boolean postgres;

    PostgresLlmBudgetGuard() {
        this(8192, 10_000, System::nanoTime);
    }

    PostgresLlmBudgetGuard(int capacity, long waitMillis, LongSupplier clock) {
        this.capacity = capacity;
        this.waitMillis = waitMillis;
        this.clock = clock;
    }

    boolean postgres(Connection connection) throws SQLException {
        Boolean enabled = postgres;
        if (enabled == null) {
            enabled = "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName());
            postgres = enabled;
        }
        return enabled;
    }

    void remember(LlmRegistry.Model model, LlmUsageStore.Key key, JdbcLlmSpendStore.Reservation reservation) {
        lock.lock();
        try {
            String team = model.teamId();
            var route = new Route(team, model.providerId(), model.providerModel());
            if (reservation != JdbcLlmSpendStore.Reservation.SHARED) teams.remove(team);
            if (reservation == JdbcLlmSpendStore.Reservation.UNPRICED) {
                prices.remove(route);
                return;
            }
            // One transaction can prepare while the other holds the common budget row. Both phases
            // join the same fair queue so new admissions cannot keep jumping ahead of settlements.
            long now = clock.getAsLong();
            if (reservation == JdbcLlmSpendStore.Reservation.SHARED) rememberTeam(team, now);
            var charge = new Hint<>(now, team);
            put(prices, route, charge, POLICY_NANOS);
            put(attempts, key, charge, ATTEMPT_NANOS);
        } finally {
            lock.unlock();
        }
    }

    private void rememberTeam(String team, long now) {
        var previous = teams.get(team);
        if (previous == null && teams.size() >= capacity) {
            // At capacity evict the oldest idle hint. If all queues are busy, leave this team cold.
            var entries = teams.values().iterator();
            while (entries.hasNext()) {
                if (idle(entries.next())) {
                    entries.remove();
                    break;
                }
            }
            if (teams.size() >= capacity) return;
        }
        var slots = previous == null ? new Semaphore(TEAM_SLOTS, true) : previous.value();
        teams.putLast(team, new Hint<>(now, slots));
    }

    private static boolean idle(Hint<Semaphore> hint) {
        return hint.value().availablePermits() == TEAM_SLOTS && !hint.value().hasQueuedThreads();
    }

    void forget(LlmUsageStore.Key key) {
        lock.lock();
        try {
            attempts.remove(key);
        } finally {
            lock.unlock();
        }
    }

    boolean priced(String team, String provider, String wireModel) {
        lock.lock();
        try {
            return current(prices.get(new Route(team, provider, wireModel)), POLICY_NANOS);
        } finally {
            lock.unlock();
        }
    }

    boolean priced(LlmUsageStore.Key key) {
        lock.lock();
        try {
            return current(attempts.get(key), ATTEMPT_NANOS);
        } finally {
            lock.unlock();
        }
    }

    Permit admission(String team) throws SQLException {
        Hint<Semaphore> hint;
        lock.lock();
        try {
            hint = teams.get(team);
        } finally {
            lock.unlock();
        }
        return acquire(hint, false);
    }

    Permit settlement(LlmUsageStore.Key key) throws SQLException {
        Hint<Semaphore> hint;
        lock.lock();
        try {
            var charge = attempts.get(key);
            hint = current(charge, ATTEMPT_NANOS) ? teams.get(charge.value()) : null;
        } finally {
            lock.unlock();
        }
        return acquire(hint, true);
    }

    private Permit acquire(Hint<Semaphore> hint, boolean settlement) throws SQLException {
        // A long database lock wait can outlive the policy hint. Keep joining its queue until it
        // drains, including the handoff between a release and a queued waiter's acquisition.
        if (hint == null || (!current(hint, POLICY_NANOS) && idle(hint))) return null;
        try {
            if (!hint.value().tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
                // A timeout in an optimization must not send a committed hold to the bounded retry
                // queue. Fall back to the normal JDBC acquisition, just like a peer settling it.
                if (settlement) return null;
                throw new SQLTransientException("Timed out waiting for the shared budget");
            }
            return hint.value()::release;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLTransientException("Interrupted waiting for the shared budget", interrupted);
        }
    }

    private boolean current(Hint<?> hint, long lifetime) {
        return hint != null && clock.getAsLong() - hint.observed() < lifetime;
    }

    private <K, V> void put(LinkedHashMap<K, Hint<V>> map, K key, Hint<V> hint, long lifetime) {
        while (!map.isEmpty() && hint.observed() - map.firstEntry().getValue().observed() >= lifetime)
            map.pollFirstEntry();
        map.putLast(key, hint);
        if (map.size() > capacity) map.pollFirstEntry();
    }
}
