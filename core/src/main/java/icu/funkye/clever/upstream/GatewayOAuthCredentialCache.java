package icu.funkye.clever.upstream;

import icu.funkye.clever.mcp.McpServiceException;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Local credential snapshots; durable writes and refresh leases remain authoritative. */
final class GatewayOAuthCredentialCache<T> implements OAuthCacheMaintenance.Cache {
    @FunctionalInterface
    interface Loader<T> {
        Optional<T> load(String gatewayId, String scope) throws Exception;
    }

    interface Lease extends AutoCloseable {
        void check() throws McpServiceException;

        @Override
        void close();
    }

    record Pinned<T>(T value, Lease lease) {}

    private record Key(String gatewayId, String userId) {}

    private record Snapshot<T>(T value, long startedNanos, long readStartedNanos) {}

    /** Published together so eviction never pairs an old snapshot with a completed new load. */
    private record State<T>(
            Snapshot<T> snapshot,
            CompletableFuture<Optional<Snapshot<T>>> loading,
            boolean storeUnavailable,
            boolean databaseUnavailable) {}

    private static final class Cell<T> {
        final AtomicBoolean invalidated = new AtomicBoolean();
        final AtomicBoolean nonBlockingFlight = new AtomicBoolean();
        final AtomicBoolean forcedRefreshPending = new AtomicBoolean();
        volatile long nonBlockingRetryAt;
        final java.util.concurrent.atomic.AtomicLong forcedRefreshAt = new java.util.concurrent.atomic.AtomicLong();
        volatile boolean confirmedMissing;
        // A negative value reserves an idle cell for eviction; active readers never take a lock.
        final AtomicInteger readers = new AtomicInteger();
        final AtomicReference<State<T>> state = new AtomicReference<>(new State<>(null, null, false, false));
    }

    private final Loader<T> loader;
    private final long maxAgeNanos;
    private final int maxEntries;
    private final java.util.function.Predicate<T> usableDuringStoreFailure;
    private final java.util.function.Predicate<T> expired;
    private final ConcurrentHashMap<Key, Cell<T>> cells = new ConcurrentHashMap<>();
    private final AtomicBoolean trimming = new AtomicBoolean();
    private final java.util.concurrent.Semaphore nonBlockingLoads;

    GatewayOAuthCredentialCache(Loader<T> loader, Duration maxAge, int maxEntries) {
        this(loader, maxAge, maxEntries, null);
    }

    GatewayOAuthCredentialCache(
            Loader<T> loader,
            Duration maxAge,
            int maxEntries,
            java.util.function.Predicate<T> usableDuringStoreFailure) {
        this(loader, maxAge, maxEntries, usableDuringStoreFailure, null);
    }

    GatewayOAuthCredentialCache(
            Loader<T> loader,
            Duration maxAge,
            int maxEntries,
            java.util.function.Predicate<T> usableDuringStoreFailure,
            java.util.function.Predicate<T> expired) {
        if (maxAge == null || maxAge.isZero() || maxAge.isNegative() || maxEntries <= 0) {
            throw new IllegalArgumentException("OAuth credential cache bounds must be positive");
        }
        this.loader = java.util.Objects.requireNonNull(loader, "loader");
        this.maxAgeNanos = maxAge.toNanos();
        this.maxEntries = maxEntries;
        this.nonBlockingLoads = new java.util.concurrent.Semaphore(maxEntries);
        this.usableDuringStoreFailure = usableDuringStoreFailure;
        this.expired = expired;
        if (expired != null) OAuthCacheMaintenance.register(this);
    }

    Optional<T> find(String gatewayId, String userId) throws Exception {
        Key key = new Key(gatewayId, userId);
        Cell<T> cell = acquire(key);
        try {
            return findInCell(key, cell);
        } finally {
            releaseReader(key, cell);
        }
    }

    Optional<Pinned<T>> findAndPin(String gatewayId, String scope, java.util.function.Predicate<T> valid)
            throws Exception {
        return findAndPin(gatewayId, scope, valid, false);
    }

    /** Request-path lookup: never waits for a durable credential load. */
    Optional<Pinned<T>> findAndPinNonBlocking(String gatewayId, String scope, java.util.function.Predicate<T> valid)
            throws Exception {
        return findAndPin(gatewayId, scope, valid, true);
    }

    Optional<T> findNonBlocking(String gatewayId, String userId) throws Exception {
        Key key = new Key(gatewayId, userId);
        Cell<T> cell = acquire(key);
        try {
            return findInCellNonBlocking(key, cell);
        } finally {
            releaseReader(key, cell);
        }
    }

    /** Refresh a mismatched snapshot without invalidating a concurrent authorization callback. */
    void refreshNonBlocking(String gatewayId, String userId) {
        Key key = new Key(gatewayId, userId);
        Cell<T> cell = cells.get(key);
        if (cell == null || cell.invalidated.get()) return;
        long now = System.nanoTime();
        long previous = cell.forcedRefreshAt.get();
        if ((previous != 0 && now - previous < 0)
                || !cell.forcedRefreshAt.compareAndSet(
                        previous, now + Duration.ofSeconds(1).toNanos())) return;
        cell.forcedRefreshPending.set(true);
        scheduleNonBlocking(key, cell, now);
    }

    private Optional<Pinned<T>> findAndPin(
            String gatewayId, String scope, java.util.function.Predicate<T> valid, boolean nonBlocking)
            throws Exception {
        Key key = new Key(gatewayId, scope);
        Cell<T> cell = acquire(key);
        boolean transferred = false;
        try {
            Optional<T> value = nonBlocking ? findInCellNonBlocking(key, cell) : findInCell(key, cell);
            if (value.isEmpty()) return Optional.empty();
            T expected = value.orElseThrow();
            // The caller validates its own admission/error semantics; the lease rechecks validity at dispatch.
            verify(key, cell, expected, ignored -> true, nonBlocking);
            Lease lease = heldLease(key, cell, expected, valid, nonBlocking);
            transferred = true;
            return Optional.of(new Pinned<>(expected, lease));
        } finally {
            if (!transferred) {
                releaseReader(key, cell);
            }
        }
    }

    private Cell<T> acquire(Key key) throws Exception {
        Cell<T> cell;
        for (; ; ) {
            cell = cells.get(key);
            if (cell == null) {
                cell = installInBackground(key);
            }
            int readers = cell.readers.get();
            if (readers < 0 || !cell.readers.compareAndSet(readers, readers + 1)) continue;
            if (cells.get(key) == cell) break;
            cell.readers.decrementAndGet();
        }
        return cell;
    }

    private Cell<T> installInBackground(Key key) throws Exception {
        return OAuthBackgroundWork.call(() -> {
            try {
                Cell<T> candidate = new Cell<>();
                Cell<T> existing = cells.putIfAbsent(key, candidate);
                return existing == null ? candidate : existing;
            } finally {
                requestTrim();
            }
        });
    }

    private Optional<T> findInCell(Key key, Cell<T> cell) throws Exception {
        long now = System.nanoTime();
        Snapshot<T> current = cell.state.get().snapshot();
        if (current != null && now - current.startedNanos() < maxAgeNanos && !cell.invalidated.get()) {
            if (cell.invalidated.get()) throw changed();
            return Optional.of(current.value());
        }
        Optional<Snapshot<T>> loaded;
        try {
            loaded = loadForMiss(key, cell, current).get();
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthCredentialCache.java:152", interrupted);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthCredentialCache.java:157", failed);
            Throwable cause = failed.getCause();
            if (cause instanceof Exception
                    && usableDuringStoreFailure != null
                    && current != null
                    && cell.state.get().storeUnavailable()
                    && !cell.invalidated.get()
                    && usableDuringStoreFailure.test(current.value())) {
                return Optional.of(current.value());
            }
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("OAuth credential load failed");
        }
        if (cell.invalidated.get()) throw changed();
        if (loaded.isPresent() && System.nanoTime() - loaded.orElseThrow().startedNanos() >= maxAgeNanos) {
            throw new IllegalStateException("OAuth credential snapshot expired while loading");
        }
        return loaded.map(Snapshot::value);
    }

    private Optional<T> findInCellNonBlocking(Key key, Cell<T> cell) throws McpServiceException {
        if (cell.invalidated.get()) throw unavailable();
        long now = System.nanoTime();
        State<T> state = cell.state.get();
        Snapshot<T> current = state.snapshot();
        if (state.storeUnavailable() && !state.databaseUnavailable()) {
            scheduleNonBlocking(key, cell, now);
            throw unavailable();
        }
        if (current != null && now - current.readStartedNanos() < maxAgeNanos) {
            if (now - current.readStartedNanos() >= maxAgeNanos / 2) scheduleNonBlocking(key, cell, now);
            if (cell.invalidated.get()) throw unavailable();
            return Optional.of(current.value());
        }
        if (state.databaseUnavailable()
                && usableDuringStoreFailure != null
                && current != null
                && usableDuringStoreFailure.test(current.value())) {
            scheduleNonBlocking(key, cell, now);
            if (cell.invalidated.get()) throw unavailable();
            return Optional.of(current.value());
        }
        if (current == null
                && cell.confirmedMissing
                && cell.nonBlockingRetryAt != 0
                && now - cell.nonBlockingRetryAt < 0) return Optional.empty();
        scheduleNonBlocking(key, cell, now);
        throw new McpServiceException(-32001, "OAuth credential lookup is in progress; retry the request");
    }

    private void scheduleNonBlocking(Key key, Cell<T> cell, long now) {
        // Hold a reader until completion so trim cannot detach a scheduled refresh.
        if (!retainExisting(key, cell)) return;
        if ((cell.nonBlockingRetryAt != 0 && now - cell.nonBlockingRetryAt < 0)
                || !cell.nonBlockingFlight.compareAndSet(false, true)) {
            releaseReader(key, cell);
            return;
        }
        if (!nonBlockingLoads.tryAcquire()) {
            cell.nonBlockingFlight.set(false);
            releaseReader(key, cell);
            return;
        }
        try {
            boolean forced = cell.forcedRefreshPending.getAndSet(false);
            boolean[] started = new boolean[1];
            CompletableFuture<Optional<Snapshot<T>>> loading = load(key, cell, started);
            if (forced && !started[0]) cell.forcedRefreshPending.set(true);
            loading.whenComplete((value, failure) -> {
                cell.confirmedMissing = failure == null && value.isEmpty();
                // Retry failed/empty reads at most once per second, while preserving the configured freshness bound.
                cell.nonBlockingRetryAt = failure != null || cell.confirmedMissing
                        ? System.nanoTime()
                                + Math.min(maxAgeNanos, Duration.ofSeconds(1).toNanos())
                        : 0;
                cell.nonBlockingFlight.set(false);
                nonBlockingLoads.release();
                try {
                    if (failure == null && value.isPresent() && cell.forcedRefreshPending.get())
                        scheduleNonBlocking(key, cell, System.nanoTime());
                } finally {
                    releaseReader(key, cell);
                }
            });
        } catch (RuntimeException | Error failure) {
            cell.nonBlockingFlight.set(false);
            nonBlockingLoads.release();
            releaseReader(key, cell);
            throw failure;
        }
    }

    private boolean retainExisting(Key key, Cell<T> cell) {
        for (; ; ) {
            int readers = cell.readers.get();
            if (readers < 0) return false;
            if (!cell.readers.compareAndSet(readers, readers + 1)) continue;
            if (cells.get(key) == cell && !cell.invalidated.get()) return true;
            cell.readers.decrementAndGet();
            return false;
        }
    }

    void invalidate(String gatewayId, String userId) {
        Key key = new Key(gatewayId, userId);
        Cell<T> cell = cells.get(key);
        if (cell != null) {
            cell.invalidated.set(true);
            cells.remove(key, cell);
        }
    }

    private Lease heldLease(
            Key key, Cell<T> pinned, T expected, java.util.function.Predicate<T> valid, boolean nonBlocking) {
        return new Lease() {
            private final AtomicBoolean closed = new AtomicBoolean();

            @Override
            public void check() throws McpServiceException {
                if (closed.get()) throw unavailable();
                verify(key, pinned, expected, valid, nonBlocking);
            }

            @Override
            public void close() {
                if (closed.compareAndSet(false, true)) {
                    releaseReader(key, pinned);
                }
            }
        };
    }

    private void verify(Key key, Cell<T> cell, T expected, java.util.function.Predicate<T> valid, boolean nonBlocking)
            throws McpServiceException {
        State<T> state = cell == null ? null : cell.state.get();
        Snapshot<T> snapshot = state == null ? null : state.snapshot();
        if (cell == null
                || cell.invalidated.get()
                || snapshot == null
                || (nonBlocking && state.storeUnavailable() && !state.databaseUnavailable())
                || ((nonBlocking || usableDuringStoreFailure == null)
                        && System.nanoTime() - (nonBlocking ? snapshot.readStartedNanos() : snapshot.startedNanos())
                                >= maxAgeNanos
                        && (usableDuringStoreFailure == null
                                || !(nonBlocking ? state.databaseUnavailable() : state.storeUnavailable())
                                || !usableDuringStoreFailure.test(snapshot.value())))
                || !java.util.Objects.equals(snapshot.value(), expected)
                || !valid.test(snapshot.value())
                || cell.readers.get() < 0
                || cells.get(key) != cell
                || cell.invalidated.get()) {
            throw unavailable();
        }
    }

    private static McpServiceException unavailable() {
        return new McpServiceException(-32001, "OAuth credential snapshot is unavailable, expired or changed");
    }

    int retainedEntryCount() {
        return cells.size();
    }

    @Override
    public void evictExpired() {
        if (expired == null) return;
        cells.forEach((key, cell) -> {
            if (!cell.readers.compareAndSet(0, -1)) return;
            boolean removed = false;
            try {
                State<T> state = cell.state.get();
                Snapshot<T> current = state.snapshot();
                boolean expiredNegative = current == null
                        && cell.nonBlockingRetryAt != 0
                        && System.nanoTime() - cell.nonBlockingRetryAt >= 0;
                if (state.loading() == null
                        && !cell.nonBlockingFlight.get()
                        && (expiredNegative || current != null && expired.test(current.value())))
                    removed = cells.remove(key, cell);
            } finally {
                if (!removed) cell.readers.compareAndSet(-1, 0);
            }
        });
    }

    boolean servedDuringStoreFailure(String gatewayId, String userId, T expected) {
        return servedDuringStoreFailure(gatewayId, userId, expected, false);
    }

    boolean servedDuringStoreFailure(String gatewayId, String userId, T expected, boolean nonBlocking) {
        Cell<T> cell = cells.get(new Key(gatewayId, userId));
        State<T> state = cell == null ? null : cell.state.get();
        Snapshot<T> snapshot = state == null ? null : state.snapshot();
        return cell != null
                && !cell.invalidated.get()
                && (nonBlocking ? state.databaseUnavailable() : state.storeUnavailable())
                && snapshot != null
                && java.util.Objects.equals(snapshot.value(), expected);
    }

    private CompletableFuture<Optional<Snapshot<T>>> load(Key key, Cell<T> cell) {
        return load(key, cell, null, null, false);
    }

    private CompletableFuture<Optional<Snapshot<T>>> load(Key key, Cell<T> cell, boolean[] newFlight) {
        return load(key, cell, newFlight, null, false);
    }

    private CompletableFuture<Optional<Snapshot<T>>> loadForMiss(Key key, Cell<T> cell, Snapshot<T> previous) {
        return load(key, cell, null, previous, true);
    }

    private CompletableFuture<Optional<Snapshot<T>>> load(
            Key key, Cell<T> cell, boolean[] newFlight, Snapshot<T> previous, boolean reuseFresh) {
        for (; ; ) {
            State<T> observed = cell.state.get();
            Snapshot<T> latest = observed.snapshot();
            // A different load may have published a fresh snapshot after findInCell
            // observed its miss but before this thread reached the single-flight CAS.
            if (reuseFresh
                    && latest != previous
                    && latest != null
                    && !cell.invalidated.get()
                    && System.nanoTime() - latest.startedNanos() < maxAgeNanos)
                return CompletableFuture.completedFuture(Optional.of(latest));
            CompletableFuture<Optional<Snapshot<T>>> existing = observed.loading();
            if (existing != null) return existing;
            var created = new CompletableFuture<Optional<Snapshot<T>>>();
            if (!cell.state.compareAndSet(
                    observed,
                    new State<>(
                            observed.snapshot(), created, observed.storeUnavailable(), observed.databaseUnavailable())))
                continue;
            if (newFlight != null) newFlight[0] = true;
            try {
                Thread.ofVirtual().name("clever-oauth-credential-load").start(() -> {
                    long started = System.nanoTime();
                    boolean storeReadCompleted = false;
                    try {
                        Optional<T> token = loader.load(key.gatewayId(), key.userId());
                        storeReadCompleted = true;
                        if (cell.invalidated.get()) throw changed();
                        // Nonblocking snapshots age from the beginning of the SQL read: a slow query
                        // must not make an already stale credential look freshly loaded.
                        boolean boundedRead = usableDuringStoreFailure == null || cell.nonBlockingFlight.get();
                        long cachedAt = boundedRead ? started : System.nanoTime();
                        Optional<Snapshot<T>> loaded = token.map(value -> new Snapshot<>(value, cachedAt, started));
                        if (boundedRead && System.nanoTime() - started >= maxAgeNanos) {
                            throw new IllegalStateException("OAuth credential load exceeded cache freshness");
                        }
                        publishLoad(key, cell, created, loaded.orElse(null));
                        created.complete(loaded);
                    } catch (Throwable failure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthCredentialCache.java:281",
                                failure);
                        if (failure instanceof Exception) {
                            if (storeReadCompleted) markLoadAvailable(cell, created);
                            else markLoadUnavailable(cell, created, failure);
                        }
                        finishLoad(key, cell, created);
                        created.completeExceptionally(failure);
                    } finally {
                        finishLoad(key, cell, created);
                        requestTrim();
                    }
                });
            } catch (RuntimeException | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthCredentialCache.java:292", failure);
                finishLoad(key, cell, created);
                created.completeExceptionally(failure);
            }
            return created;
        }
    }

    private void publishLoad(
            Key key, Cell<T> cell, CompletableFuture<Optional<Snapshot<T>>> loading, Snapshot<T> snapshot) {
        while (true) {
            State<T> current = cell.state.get();
            if (current.loading() != loading) return;
            // Publish and clear the flight together: a caller that observes the new
            // snapshot must never reuse this load for a subsequent forced refresh.
            if (cell.state.compareAndSet(current, new State<>(snapshot, null, false, false))) {
                removeEmptyIfIdle(key, cell);
                return;
            }
        }
    }

    private void markLoadUnavailable(
            Cell<T> cell, CompletableFuture<Optional<Snapshot<T>>> loading, Throwable failure) {
        while (true) {
            State<T> current = cell.state.get();
            if (current.loading() != loading) return;
            if (cell.state.compareAndSet(
                    current, new State<>(current.snapshot(), loading, true, isDatabaseUnavailable(failure)))) return;
        }
    }

    private static boolean isDatabaseUnavailable(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (failure instanceof SQLTransientConnectionException || failure instanceof SQLRecoverableException)
                return true;
            if (failure instanceof SQLException sql) {
                for (int next = 0; sql != null && next < 16; next++, sql = sql.getNextException()) {
                    if (sql instanceof SQLTransientConnectionException || sql instanceof SQLRecoverableException)
                        return true;
                    String state = sql.getSQLState();
                    if (state != null
                            && (state.startsWith("08")
                                    || state.equals("90067")
                                    || state.equals("90121")
                                    || state.equals("57P01")
                                    || state.equals("57P02")
                                    || state.equals("57P03"))) return true;
                }
            }
        }
        return false;
    }

    private void markLoadAvailable(Cell<T> cell, CompletableFuture<Optional<Snapshot<T>>> loading) {
        while (true) {
            State<T> current = cell.state.get();
            if (current.loading() != loading) return;
            if (cell.state.compareAndSet(current, new State<>(current.snapshot(), loading, false, false))) return;
        }
    }

    private void finishLoad(Key key, Cell<T> cell, CompletableFuture<Optional<Snapshot<T>>> loading) {
        while (true) {
            State<T> current = cell.state.get();
            if (current.loading() != loading) return;
            if (cell.state.compareAndSet(
                    current,
                    new State<>(current.snapshot(), null, current.storeUnavailable(), current.databaseUnavailable()))) {
                removeEmptyIfIdle(key, cell);
                return;
            }
        }
    }

    private void releaseReader(Key key, Cell<T> cell) {
        if (cell.readers.decrementAndGet() == 0) removeEmptyIfIdle(key, cell);
        requestTrim();
    }

    private void removeEmptyIfIdle(Key key, Cell<T> cell) {
        if (!cell.readers.compareAndSet(0, -1)) return;
        boolean removed = false;
        try {
            State<T> state = cell.state.get();
            if (state.snapshot() == null
                    && state.loading() == null
                    && !cell.nonBlockingFlight.get()
                    && (cell.nonBlockingRetryAt == 0 || cell.nonBlockingRetryAt - System.nanoTime() <= 0))
                removed = cells.remove(key, cell);
        } finally {
            if (!removed) cell.readers.compareAndSet(-1, 0);
        }
    }

    private void requestTrim() {
        if (cells.size() <= maxEntries || !trimming.compareAndSet(false, true)) return;
        try {
            Thread.ofVirtual().name("clever-oauth-credential-eviction").start(() -> {
                try {
                    while (cells.size() > maxEntries) {
                        trim();
                        if (cells.size() > maxEntries) Thread.sleep(100);
                    }
                } catch (InterruptedException interrupted) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthCredentialCache.java:340",
                            interrupted);
                    Thread.currentThread().interrupt();
                } finally {
                    trimming.set(false);
                    if (cells.size() > maxEntries) requestTrim();
                }
            });
        } catch (RuntimeException | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthCredentialCache.java:350", failure);
            trimming.set(false);
        }
    }

    private void trim() {
        for (var entry : cells.entrySet()) {
            if (cells.size() <= maxEntries) break;
            Cell<T> candidate = entry.getValue();
            if (candidate.readers.compareAndSet(0, -1)) {
                boolean removed = false;
                try {
                    if (candidate.state.get().loading() == null && !candidate.nonBlockingFlight.get())
                        removed = cells.remove(entry.getKey(), candidate);
                } finally {
                    if (!removed) candidate.readers.compareAndSet(-1, 0);
                }
            }
        }
    }

    private static IllegalStateException changed() {
        return new IllegalStateException("OAuth credential changed while being loaded; retry the request");
    }
}
