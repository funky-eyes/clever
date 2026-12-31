package icu.funkye.clever.snapshot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;

/** Background-loaded, bounded-age snapshot. No loader work occurs on the reader thread.
 *
 * <p>The loader must return a deeply immutable value assembled from a consistent, authoritative
 * database view. This class does not establish transaction isolation or observe database writes.
 * Age starts before the loader runs, so a slow read cannot make old data appear fresh.</p>
 */
public final class BoundedSnapshot<T> implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(BoundedSnapshot.class);
    public static final Duration DEFAULT_MAX_STALENESS = Duration.ofSeconds(5);
    public static final Duration DEFAULT_OUTAGE_MAX_AGE = Duration.ofHours(1);

    @FunctionalInterface
    public interface SnapshotLoader<T> {
        T load() throws Exception;
    }

    public static final class SnapshotUnavailableException extends IllegalStateException {
        public SnapshotUnavailableException() {
            super("Data-plane snapshot is unavailable or expired");
        }
    }

    // Eligibility may change without a new load. A successful reload may reuse both the same
    // data and the same clock readings, so neither identifies the load invalidated by a reader.
    private record Value<T>(T data, long startedNanos, long startedMillis, boolean outageEligible, Object loadId) {
        Value(T data, long startedNanos, long startedMillis) {
            this(data, startedNanos, startedMillis, false, new Object());
        }

        Value<T> withOutageEligibility(boolean eligible) {
            return new Value<>(data, startedNanos, startedMillis, eligible, loadId);
        }
    }

    private final SnapshotLoader<T> loader;
    private final BiPredicate<T, T> equivalent;
    private final java.util.function.BiConsumer<T, T> preparePublication;
    private final long intervalNanos;
    private final long maxStalenessNanos;
    private final long outageMaxAgeNanos;
    private final LongSupplier ticker;
    private final LongSupplier wallClock;
    private final AtomicLong latestWallMillis = new AtomicLong(Long.MIN_VALUE);
    private final ScheduledExecutorService scheduler;
    private final AtomicReference<Value<T>> current = new AtomicReference<>();
    private final Value<T> closedValue = new Value<>(null, 0, 0);
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong refreshFailures = new AtomicLong();
    private final AtomicBoolean failed = new AtomicBoolean();

    public BoundedSnapshot(SnapshotLoader<T> loader, Duration interval) {
        this(loader, interval, DEFAULT_MAX_STALENESS);
    }

    public BoundedSnapshot(SnapshotLoader<T> loader, Duration interval, Duration maxStaleness) {
        this(loader, interval, maxStaleness, System::nanoTime, System::currentTimeMillis, null);
    }

    /** The predicate must compare every security-relevant field of deeply immutable values. */
    public BoundedSnapshot(
            SnapshotLoader<T> loader, Duration interval, Duration maxStaleness, BiPredicate<T, T> equivalent) {
        this(
                loader,
                interval,
                maxStaleness,
                System::nanoTime,
                System::currentTimeMillis,
                Objects.requireNonNull(equivalent, "equivalent"));
    }

    /** Allows a longer serving age while the authoritative load is pending or unavailable. */
    public BoundedSnapshot(
            SnapshotLoader<T> loader,
            Duration interval,
            Duration maxStaleness,
            BiPredicate<T, T> equivalent,
            Duration outageMaxAge) {
        this(loader, interval, maxStaleness, System::nanoTime, System::currentTimeMillis, equivalent, outageMaxAge);
    }

    /**
     * Prepares a fresh, unpublished candidate against the current unexpired predecessor before each CAS attempt.
     * The loader must return a distinct candidate and the callback must never mutate a published predecessor.
     */
    public BoundedSnapshot(
            SnapshotLoader<T> loader,
            Duration interval,
            Duration maxStaleness,
            BiPredicate<T, T> equivalent,
            Duration outageMaxAge,
            java.util.function.BiConsumer<T, T> preparePublication) {
        this(
                loader,
                interval,
                maxStaleness,
                System::nanoTime,
                System::currentTimeMillis,
                Objects.requireNonNull(equivalent, "equivalent"),
                outageMaxAge,
                Objects.requireNonNull(preparePublication, "preparePublication"));
    }

    BoundedSnapshot(SnapshotLoader<T> loader, Duration interval, Duration maxStaleness, LongSupplier ticker) {
        this(loader, interval, maxStaleness, ticker, System::currentTimeMillis, null);
    }

    BoundedSnapshot(
            SnapshotLoader<T> loader,
            Duration interval,
            Duration maxStaleness,
            LongSupplier ticker,
            LongSupplier wallClock) {
        this(loader, interval, maxStaleness, ticker, wallClock, null);
    }

    BoundedSnapshot(
            SnapshotLoader<T> loader,
            Duration interval,
            Duration maxStaleness,
            LongSupplier ticker,
            LongSupplier wallClock,
            BiPredicate<T, T> equivalent) {
        this(loader, interval, maxStaleness, ticker, wallClock, equivalent, Duration.ZERO);
    }

    BoundedSnapshot(
            SnapshotLoader<T> loader,
            Duration interval,
            Duration maxStaleness,
            LongSupplier ticker,
            LongSupplier wallClock,
            BiPredicate<T, T> equivalent,
            Duration outageMaxAge) {
        this(loader, interval, maxStaleness, ticker, wallClock, equivalent, outageMaxAge, null);
    }

    BoundedSnapshot(
            SnapshotLoader<T> loader,
            Duration interval,
            Duration maxStaleness,
            LongSupplier ticker,
            LongSupplier wallClock,
            BiPredicate<T, T> equivalent,
            Duration outageMaxAge,
            java.util.function.BiConsumer<T, T> preparePublication) {
        this.loader = Objects.requireNonNull(loader, "loader");
        this.equivalent = equivalent;
        this.preparePublication = preparePublication;
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
        this.intervalNanos = Objects.requireNonNull(interval, "interval").toNanos();
        this.maxStalenessNanos =
                Objects.requireNonNull(maxStaleness, "maxStaleness").toNanos();
        this.outageMaxAgeNanos = Math.max(maxStalenessNanos, outageMaxAge.toNanos());
        if (maxStalenessNanos <= 0 || intervalNanos <= 0 || intervalNanos > maxStalenessNanos) {
            throw new IllegalArgumentException(
                    "Refresh interval must be positive and must not exceed maximum staleness");
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task ->
                Thread.ofPlatform().daemon(true).name("clever-snapshot-refresh").unstarted(task));
    }

    public void start() {
        if (closed.get()) throw new IllegalStateException("Snapshot is closed");
        if (started.compareAndSet(false, true)) {
            scheduler.execute(this::refreshBeforeExpiry);
        }
    }

    // Age starts before loading. With equal bounds a fixed delay after publication would
    // guarantee an expired gap every cycle. Allow twice the last load time for the next
    // publication, with a small scheduling margin and bounded retries after a slow read.
    private void refreshBeforeExpiry() {
        long start = System.nanoTime();
        refresh();
        long delay = scheduledDelayNanos(System.nanoTime() - start);
        if (closed.get()) return;
        try {
            scheduler.schedule(this::refreshBeforeExpiry, delay, TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            if (!closed.get()) throw stopped;
        }
    }

    long scheduledDelayNanos(long elapsed) {
        return nextDelayNanos(intervalNanos, maxStalenessNanos, elapsed, preparePublication != null);
    }

    static long nextDelayNanos(long interval, long maxAge, long elapsed) {
        return nextDelayNanos(interval, maxAge, elapsed, false);
    }

    private static long nextDelayNanos(long interval, long maxAge, long elapsed, boolean needsPredecessor) {
        long margin = Math.min(maxAge / 4, TimeUnit.MILLISECONDS.toNanos(100));
        long loadBudget = 2 * Math.min(elapsed, maxAge / 4);
        // A late publication loses its predecessor's identity even if the policy is unchanged.
        // Allow scheduler jitter on top of the load budget when publication depends on that identity.
        long reserve = needsPredecessor ? loadBudget + margin : Math.max(margin, loadBudget);
        return Math.min(interval, Math.max(margin, maxAge - reserve - elapsed));
    }

    /** Returns the current value only while its original refresh remains within the age bound. */
    public T get() {
        Value<T> value = current.get();
        if (closed.get() || value == null) {
            throw new SnapshotUnavailableException();
        }
        if (!observeWallTime()) {
            current.updateAndGet(latest -> latest != null && latest.loadId() == value.loadId() ? null : latest);
            throw new SnapshotUnavailableException();
        }
        // A refresh can change the outage allowance and then renew the same data. Give each
        // version its own age check, never applying an earlier tick to a later publication.
        for (int attempt = 0; attempt < 3; attempt++) {
            Value<T> latest = current.get();
            if (latest == null || latest.data() != value.data()) break;
            boolean expired = servingAgeExpired(latest, ticker.getAsLong(), latestWallMillis.get());
            if (current.get() != latest) continue;
            if (!expired) return latest.data();
            current.compareAndSet(latest, null);
            break;
        }
        throw new SnapshotUnavailableException();
    }

    /** Number of failed or excessively slow refreshes, without exception contents. */
    public long refreshFailures() {
        return refreshFailures.get();
    }

    // Package-private for deterministic lifecycle and failure tests; production refresh is scheduled.
    void refresh() {
        if (closed.get() || !refreshing.compareAndSet(false, true)) return;
        try {
            long floor = latestWallMillis.get();
            long startedMillis = wallClock.getAsLong();
            if (!observeWallTime(floor, startedMillis)) {
                recordFailure(false);
                return;
            }
            long startedNanos = ticker.getAsLong();
            // Connection acquisition can block past the normal age limit before JDBC reports an outage.
            setOutageEligibility(true);
            T value = Objects.requireNonNull(loader.load(), "Snapshot loader returned null");
            while (!closed.get()) {
                Value<T> previous = current.get();
                if (previous == closedValue) return;
                boolean completedObserved = observeWallTime();
                long completedMillis = latestWallMillis.get();
                if (!completedObserved || expired(startedNanos, startedMillis, ticker.getAsLong(), completedMillis)) {
                    if (!closed.get()) recordFailure(completedObserved);
                    return;
                }
                if (equivalent == null) {
                    if (current.compareAndSet(previous, new Value<>(value, startedNanos, startedMillis))) {
                        if (failed.getAndSet(false)) LOG.info("Snapshot refresh recovered");
                        return;
                    }
                    continue;
                }
                boolean reuse = previous != null
                        && !expired(
                                previous.startedNanos(), previous.startedMillis(), ticker.getAsLong(), completedMillis)
                        && equivalent.test(previous.data(), value);
                // Equality may be O(N); neither the new candidate nor the old instance
                // may expire while comparison runs. Always age from the new load start.
                boolean publishObserved = observeWallTime();
                long publishMillis = latestWallMillis.get();
                long publishNanos = ticker.getAsLong();
                if (!publishObserved || expired(startedNanos, startedMillis, publishNanos, publishMillis)) {
                    if (!closed.get()) recordFailure(false);
                    return;
                }
                if (reuse && expired(previous.startedNanos(), previous.startedMillis(), publishNanos, publishMillis)) {
                    reuse = false;
                }
                if (preparePublication != null) {
                    T predecessor = previous != null
                                    && !expired(
                                            previous.startedNanos(),
                                            previous.startedMillis(),
                                            publishNanos,
                                            publishMillis)
                            ? previous.data()
                            : null;
                    preparePublication.accept(predecessor, value);
                    boolean preparedObserved = observeWallTime();
                    long preparedMillis = latestWallMillis.get();
                    long preparedNanos = ticker.getAsLong();
                    if (!preparedObserved || expired(startedNanos, startedMillis, preparedNanos, preparedMillis)) {
                        if (!closed.get()) recordFailure(false);
                        return;
                    }
                    if (predecessor != null
                            && expired(
                                    previous.startedNanos(), previous.startedMillis(), preparedNanos, preparedMillis)) {
                        reuse = false;
                        preparePublication.accept(null, value);
                    }
                }
                if (current.compareAndSet(
                        previous, new Value<>(reuse ? previous.data() : value, startedNanos, startedMillis))) {
                    if (failed.getAndSet(false)) LOG.info("Snapshot refresh recovered");
                    return;
                }
                // An expiring reader may have cleared the old generation after it was sampled.
                // Retry only after checking the candidate's age and the close sentinel again.
            }
        } catch (Exception | StackOverflowError failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/snapshot/BoundedSnapshot.java:207", failure);
            if (!closed.get()) recordFailure(isDatabaseUnavailable(failure));
        } finally {
            refreshing.set(false);
        }
    }

    private static boolean isDatabaseUnavailable(Throwable failure) {
        for (int i = 0; failure != null && i < 16; i++, failure = failure.getCause()) {
            if (failure instanceof SQLTransientConnectionException || failure instanceof SQLRecoverableException) {
                return true;
            }
            if (failure instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null
                        && (state.startsWith("08")
                                || "90067".equals(state)
                                || "90121".equals(state)
                                || "57P01".equals(state)
                                || "57P02".equals(state)
                                || "57P03".equals(state))) return true;
            }
        }
        return false;
    }

    private void setOutageEligibility(boolean eligible) {
        if (outageMaxAgeNanos == maxStalenessNanos) return;
        current.updateAndGet(
                previous -> previous == null || previous == closedValue || previous.outageEligible() == eligible
                        ? previous
                        : previous.withOutageEligibility(eligible));
    }

    private void recordFailure(boolean databaseUnavailable) {
        setOutageEligibility(databaseUnavailable);
        Value<T> previous = current.get();
        if (previous != null
                && previous != closedValue
                && servingAgeExpired(previous, ticker.getAsLong(), wallClock.getAsLong())) {
            // Idle instances must release expired generations even without a reader.
            current.compareAndSet(previous, null);
        }
        refreshFailures.incrementAndGet();
        if (failed.compareAndSet(false, true)) {
            LOG.warn("Snapshot refresh failed or exceeded its freshness limit; background refresh will retry");
        }
    }

    private boolean observeWallTime() {
        long floor = latestWallMillis.get();
        return observeWallTime(floor, wallClock.getAsLong());
    }

    private boolean observeWallTime(long floor, long sample) {
        // Only a maximum observed before sampling establishes an ordering with this clock read.
        if (sample < floor) return false;
        if (observeWallTime(latestWallMillis, sample, latestWallMillis.get())) return true;

        // A concurrent reader advanced the maximum. Verify once against the new floor.
        long retryFloor = latestWallMillis.get();
        long retry = wallClock.getAsLong();
        if (retry < retryFloor) return false;
        // A second overtake is harmless. Age checks use the latest maximum, while refresh
        // always retains the first sample as its start so contention cannot extend the deadline.
        observeWallTime(latestWallMillis, retry, retryFloor);
        return true;
    }

    /** @return true when the sample was accepted, false when it is behind the observed maximum */
    static boolean observeWallTime(AtomicLong latest, long now, long expected) {
        for (; ; ) {
            if (now < expected) return false;
            if (now == expected) return true;
            long witness = latest.compareAndExchange(expected, now);
            if (witness == expected) return true;
            expected = witness;
        }
    }

    private boolean expired(long start, long startMillis, long now, long nowMillis) {
        return expired(start, startMillis, now, nowMillis, maxStalenessNanos);
    }

    private boolean servingAgeExpired(Value<T> value, long now, long nowMillis) {
        long limit = value.outageEligible() ? outageMaxAgeNanos : maxStalenessNanos;
        return expired(value.startedNanos(), value.startedMillis(), now, nowMillis, limit);
    }

    private static boolean expired(long start, long startMillis, long now, long nowMillis, long limitNanos) {
        long elapsed = now - start;
        long wallElapsed = nowMillis - startMillis;
        // currentTimeMillis has millisecond precision. Reserve one millisecond so quantization
        // cannot make the wall-clock freshness bound exceed the configured limit.
        long wallLimitMillis = limitNanos / 1_000_000;
        return elapsed < 0
                || elapsed >= limitNanos
                || nowMillis < startMillis
                || wallElapsed < 0
                || wallLimitMillis <= 1
                || wallElapsed >= wallLimitMillis - 1;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            current.set(closedValue);
            scheduler.shutdownNow();
        }
    }
}
