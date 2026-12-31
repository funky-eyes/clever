package icu.funkye.clever.snapshot;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundedSnapshotClockTest {
    private static final Duration INTERVAL = Duration.ofSeconds(1);

    /** Pause after capturing a wall sample or on entry to the monotonic clock. */
    private static final class Wall implements LongSupplier {
        long millis;
        int remaining;
        Runnable afterSample;

        void after(int reads, Runnable action) {
            remaining = reads;
            afterSample = action;
        }

        @Override
        public long getAsLong() {
            long value = millis;
            interleave();
            return value;
        }

        long tick() {
            interleave();
            return TimeUnit.MILLISECONDS.toNanos(millis);
        }

        private void interleave() {
            if (afterSample != null && --remaining == 0) {
                Runnable action = afterSample;
                afterSample = null;
                action.run();
            }
        }

        void overtakeTwice(int read, BoundedSnapshot<?> snapshot) {
            after(read, () -> {
                millis++;
                snapshot.get();
                after(1, () -> {
                    millis++;
                    snapshot.get();
                });
            });
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void overtakenRefreshRetainsTheOriginalStartAndPublicationIdentity(int read) {
        // Start, completion, post-comparison and post-preparation all use the same clock fence.
        var wall = new Wall();
        var age = Duration.ofMillis(5);
        try (var snapshot = new BoundedSnapshot<>(
                Object::new, age, age, () -> 0, wall, (a, b) -> true, Duration.ZERO, (old, next) -> {})) {
            snapshot.refresh();
            Object original = snapshot.get();
            wall.overtakeTwice(read, snapshot);
            snapshot.refresh();
            assertThat(snapshot.refreshFailures()).isZero();
            assertThat(wall.millis).isEqualTo(2);
            assertThat(snapshot.get()).isSameAs(original);
            // Advancing the load start to either rival sample would extend this deadline.
            wall.millis = 4;
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 4})
    void anOvertakenPublicationCannotUseTheOutageGracePeriodForItsOwnDeadline(int read) {
        var wall = new Wall();
        var age = Duration.ofMillis(3);
        try (var snapshot = new BoundedSnapshot<>(
                Object::new, age, age, () -> 0, wall, (a, b) -> false, Duration.ofHours(1), (old, next) -> {})) {
            snapshot.refresh();
            Object original = snapshot.get();
            // Peers can read the previous load throughout a pending refresh, even at its normal deadline.
            wall.overtakeTwice(read, snapshot);
            snapshot.refresh();
            assertThat(snapshot.refreshFailures()).isOne();
            assertThat(wall.millis).isEqualTo(2);
            // Only a slow load (before comparison or preparation) retains the outage allowance.
            if (read == 2) assertThat(snapshot.get()).isSameAs(original);
            else assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void overtakenReadCannotIgnoreTheWallDeadlineWithAFrozenTicker() {
        var wall = new Wall();
        var age = Duration.ofMillis(5);
        try (var snapshot = new BoundedSnapshot<>(Object::new, age, age, () -> 0, wall)) {
            snapshot.refresh();
            wall.millis = 2;
            wall.after(1, () -> {
                wall.millis = 3;
                snapshot.get();
                wall.after(1, () -> {
                    wall.millis = 4;
                    assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                });
            });
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(wall.millis).isEqualTo(4);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentAdvanceCannotMaskRollbackBeforeOrDuringSampling(boolean before) {
        var wall = new Wall();
        try (var snapshot = new BoundedSnapshot<>(Object::new, INTERVAL, INTERVAL, () -> 0, wall)) {
            snapshot.refresh();
            wall.millis = 10;
            snapshot.get();
            if (before) wall.millis--;
            wall.after(1, () -> {
                wall.millis = 11;
                snapshot.get();
                if (!before) wall.millis--;
            });
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            wall.millis = 11;
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            snapshot.refresh();
            assertThat(snapshot.get()).isNotNull();
        }
    }

    @ParameterizedTest
    @CsvSource({"1, true", "1, false", "2, true", "2, false"})
    void aReadOvertakenByCloseOrRevocationMustNotReturnTheOldValue(int read, boolean close) {
        var wall = new Wall();
        try (var snapshot = new BoundedSnapshot<>(Object::new, INTERVAL, INTERVAL, wall::tick, wall)) {
            snapshot.refresh();
            Object old = snapshot.get();
            wall.after(read, () -> {
                wall.millis++;
                if (close) snapshot.close();
                else snapshot.refresh();
            });
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            if (close)
                assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            else assertThat(snapshot.get()).isNotSameAs(old);
        }
    }

    @Test
    void concurrentClockProgressKeepsMcpAvailableButRollbackStopsDispatch() throws Exception {
        var now = new AtomicLong();
        var captured = new Semaphore(0);
        var resume = new Semaphore(0);
        var reads = new AtomicInteger();
        Thread peer = Thread.currentThread();
        try (var snapshot = new BoundedSnapshot<>(Object::new, INTERVAL, INTERVAL, () -> 0, () -> {
            long sample = now.get();
            if (Thread.currentThread() != peer && reads.incrementAndGet() <= 2) {
                captured.release();
                try {
                    assertThat(resume.tryAcquire(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            }
            return sample;
        })) {
            snapshot.refresh();
            Object first = snapshot.get();
            var router = new Router();
            var dispatches = new AtomicInteger();
            router.configureMcpHttpSnapshot((request, rejected) -> new Router.McpHttpSelection(
                    new Router.McpHttpSnapshot(snapshot.get(), snapshot::get), Router.McpMessageKind.LOCAL_READ));
            router.post("/mcp", request -> {
                dispatches.incrementAndGet();
                return GatewayResponse.json(200, "{\"ok\":true}");
            });
            try (var server = new NettyHttp1TestServer(router);
                    var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var response = executor.submit(() -> server.post("/mcp", null, "{}", Map.of()));
                for (int i = 0; i < 2; i++) {
                    assertThat(captured.tryAcquire(5, TimeUnit.SECONDS)).isTrue();
                    now.incrementAndGet();
                    assertThat(snapshot.get()).isSameAs(first);
                    resume.release();
                }
                var accepted = response.get(5, TimeUnit.SECONDS);
                assertThat(accepted.statusCode()).isEqualTo(200);
                assertThat(accepted.body()).isEqualTo("{\"ok\":true}");
                assertThat(snapshot.get()).isSameAs(first);
                now.decrementAndGet();
                var rejected = server.post("/mcp", null, "{}", Map.of());
                assertThat(rejected.statusCode()).isEqualTo(503);
                assertThat(rejected.body()).contains("Data-plane snapshot unavailable");
                assertThat(dispatches).hasValue(1);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"1, true", "1, false", "2, true", "2, false"})
    void delayedReadUsesCurrentAgeAfterRenewalOrWithdrawalOfOutageEligibility(int read, boolean renew) {
        var wall = new Wall();
        var attempts = new AtomicInteger();
        var age = BoundedSnapshot.DEFAULT_MAX_STALENESS;
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    int attempt = attempts.incrementAndGet();
                    if (renew || attempt == 1) return new Object();
                    throw new SQLException("unavailable", attempt == 2 ? "08006" : "42P01");
                },
                age,
                age,
                wall::tick,
                wall,
                (a, b) -> true,
                Duration.ofHours(1))) {
            snapshot.refresh();
            Object original = snapshot.get();
            wall.millis = 4_000;
            if (!renew) snapshot.refresh();
            wall.after(read, () -> {
                snapshot.refresh();
                wall.millis = 5_000;
            });
            if (renew) assertThat(snapshot.get()).isSameAs(original);
            else assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(snapshot.refreshFailures()).isEqualTo(renew ? 0 : 2);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackInvalidatesOnlyTheOriginalLoadEvenWhenItsOutageFlagChanges(boolean reload) {
        var wall = new Wall();
        var attempts = new AtomicInteger();
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    if (attempts.incrementAndGet() == 2 && !reload) throw new SQLException("offline", "08006");
                    return new Object();
                },
                INTERVAL,
                INTERVAL,
                () -> 0,
                wall,
                (a, b) -> true,
                Duration.ofHours(1))) {
            snapshot.refresh();
            Object original = snapshot.get();
            // A successful reload can share all timestamps and the same data with its predecessor.
            wall.millis--;
            wall.after(1, () -> {
                wall.millis++;
                snapshot.refresh();
            });
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            if (reload) assertThat(snapshot.get()).isSameAs(original);
            else assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentReadersCannotRestoreALoadInvalidatedByRollback(boolean bothObserveRollback) {
        var wall = new Wall();
        try (var snapshot = new BoundedSnapshot<>(Object::new, INTERVAL, INTERVAL, () -> 0, wall)) {
            snapshot.refresh();
            if (bothObserveRollback) wall.millis--;
            wall.after(1, () -> {
                wall.millis--;
                assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                wall.millis++;
            });
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void renewalDuringTickerSamplingCannotApplyAnOlderTickToANewLoad() {
        var wall = new Wall();
        try (var snapshot = new BoundedSnapshot<>(
                Object::new,
                INTERVAL,
                INTERVAL,
                () -> TimeUnit.MILLISECONDS.toNanos(wall.getAsLong()),
                wall,
                (a, b) -> true)) {
            snapshot.refresh();
            Object original = snapshot.get();
            wall.after(2, () -> {
                wall.millis++;
                snapshot.refresh();
            });
            assertThat(snapshot.get()).isSameAs(original);
            assertThat(snapshot.get()).isSameAs(original);
        }
    }

    @Test
    void continuousRenewalOnlyRejectsTheContendedReader() {
        var wall = new Wall();
        try (var snapshot = new BoundedSnapshot<>(Object::new, INTERVAL, INTERVAL, wall::tick, wall, (a, b) -> true)) {
            snapshot.refresh();
            Object original = snapshot.get();
            var renewals = new AtomicInteger();
            wall.after(2, new Runnable() {
                @Override
                public void run() {
                    assertThat(renewals.incrementAndGet()).isLessThanOrEqualTo(3);
                    snapshot.refresh();
                    wall.after(1, this);
                }
            });
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(renewals).hasValue(3);
            wall.after(0, null);
            assertThat(snapshot.get()).isSameAs(original);
        }
    }
}
