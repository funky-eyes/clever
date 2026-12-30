package icu.funkye.clever.snapshot;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundedSnapshotTest {
    private static final Duration INTERVAL = Duration.ofSeconds(1);
    private static final long FIVE_SECONDS = Duration.ofSeconds(5).toNanos();

    @Test
    void wallClockObservationAdvancesEqualsAndRejectsRegression() {
        // The witness is already 20 while the caller's sampled maximum is 10.
        var latest = new AtomicLong(20);
        assertThat(BoundedSnapshot.observeWallTime(latest, 15, 10)).isFalse();
        assertThat(latest).hasValue(20);
        assertThat(BoundedSnapshot.observeWallTime(latest, 20, 10)).isTrue();
        assertThat(latest).hasValue(20);
        assertThat(BoundedSnapshot.observeWallTime(latest, 25, 10)).isTrue();
        assertThat(latest).hasValue(25);
        // An equal sample neither moves the witness nor is refused.
        assertThat(BoundedSnapshot.observeWallTime(latest, 25, 25)).isTrue();
        assertThat(latest).hasValue(25);
        // A sample behind the witness is refused and leaves it untouched.
        assertThat(BoundedSnapshot.observeWallTime(latest, 24, 25)).isFalse();
        assertThat(latest).hasValue(25);
    }

    @Test
    void publicationRechecksPredecessorAfterPreparationAndExpiry() {
        class Value {
            Object epoch = new Object();
        }
        var monotonic = new AtomicLong();
        var wall = new AtomicLong(1_000_000);
        var preparations = new AtomicInteger();
        var source = new java.util.concurrent.atomic.AtomicReference<BoundedSnapshot<Value>>();
        try (var snapshot = new BoundedSnapshot<>(
                Value::new,
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                monotonic::get,
                wall::get,
                (a, b) -> false,
                Duration.ofSeconds(5),
                (old, next) -> {
                    next.epoch = old == null ? new Object() : old.epoch;
                    if (preparations.incrementAndGet() == 2) {
                        monotonic.set(Duration.ofSeconds(6).toNanos());
                        wall.addAndGet(2000);
                        // Expire and remove the predecessor while this publication still holds it,
                        // forcing its CAS to fail and retry against an empty slot.
                        assertThatThrownBy(() -> source.get().get())
                                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                    }
                })) {
            source.set(snapshot);
            snapshot.refresh();
            var original = snapshot.get();
            monotonic.set(Duration.ofSeconds(4).toNanos());
            wall.addAndGet(4000);
            snapshot.refresh();
            assertThat(snapshot.get().epoch).isNotSameAs(original.epoch);
            assertThat(preparations).hasValue(4);
        }
    }

    @Test
    void failedLoadCannotRenewExpiredPublicationIdentity() {
        class Value {
            Object epoch = new Object();
        }
        var monotonic = new AtomicLong();
        var wall = new AtomicLong(1_000_000);
        var fail = new java.util.concurrent.atomic.AtomicBoolean();
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    if (fail.get()) throw new SQLException("test failure", "42P01");
                    return new Value();
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                monotonic::get,
                wall::get,
                (a, b) -> false,
                Duration.ofSeconds(5),
                (old, next) -> next.epoch = old == null ? new Object() : old.epoch)) {
            snapshot.refresh();
            var original = snapshot.get();
            fail.set(true);
            monotonic.set(Duration.ofSeconds(1).toNanos());
            wall.addAndGet(1000);
            snapshot.refresh();
            assertThat(snapshot.get().epoch).isSameAs(original.epoch);
            monotonic.set(Duration.ofSeconds(6).toNanos());
            wall.addAndGet(5000);
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            fail.set(false);
            snapshot.refresh();
            assertThat(snapshot.get().epoch).isNotSameAs(original.epoch);
        }
    }

    @Test
    void servesLastSnapshotWhileDatabaseConnectionIsPendingAndPublishesRevocationAfterRecovery() throws Exception {
        var monotonic = new AtomicLong();
        var wall = new AtomicLong(1_000_000);
        var calls = new AtomicInteger();
        var acquiring = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    return switch (calls.incrementAndGet()) {
                        case 1 -> "allowed";
                        case 2 -> {
                            acquiring.countDown();
                            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
                            throw new SQLException("shutdown", "57P01");
                        }
                        default -> "revoked";
                    };
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                monotonic::get,
                wall::get,
                String::equals,
                Duration.ofHours(1))) {
            snapshot.refresh();
            try {
                Thread worker = Thread.startVirtualThread(snapshot::refresh);
                assertThat(acquiring.await(3, TimeUnit.SECONDS)).isTrue();
                monotonic.set(Duration.ofSeconds(6).toNanos());
                wall.addAndGet(6000);
                assertThat(snapshot.get()).isEqualTo("allowed");
                release.countDown();
                worker.join(Duration.ofSeconds(3));
                assertThat(snapshot.refreshFailures()).isEqualTo(1);
                assertThat(snapshot.get()).isEqualTo("allowed");
                snapshot.refresh();
                assertThat(snapshot.get()).isEqualTo("revoked");
                monotonic.addAndGet(FIVE_SECONDS);
                wall.addAndGet(5000);
                assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void repeatedOutagesCannotRenewSnapshotAndSqlConfigurationErrorsKeepTheNormalLimit() {
        var monotonic = new AtomicLong();
        var wall = new AtomicLong(1_000_000);
        var failure = new java.util.concurrent.atomic.AtomicReference<SQLException>();
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    if (failure.get() != null) throw failure.get();
                    return "allowed";
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                monotonic::get,
                wall::get,
                String::equals,
                Duration.ofHours(1))) {
            snapshot.refresh();
            failure.set(new SQLException("connection lost", "08006"));
            monotonic.set(Duration.ofMinutes(59).toNanos());
            wall.addAndGet(Duration.ofMinutes(59).toMillis());
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("allowed");
            monotonic.addAndGet(Duration.ofMinutes(1).toNanos());
            wall.addAndGet(Duration.ofMinutes(1).toMillis());
            snapshot.refresh();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);

            failure.set(null);
            snapshot.refresh();
            monotonic.addAndGet(Duration.ofSeconds(6).toNanos());
            wall.addAndGet(6000);
            failure.set(new SQLException("schema error", "42P01"));
            snapshot.refresh();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void scheduledRefreshRecoversAfterStackOverflowWithoutPublishingFailedValue() throws Exception {
        var calls = new AtomicInteger();
        var recovered = new CountDownLatch(1);
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    if (calls.incrementAndGet() == 1) throw new StackOverflowError("private-payload");
                    recovered.countDown();
                    return "safe";
                },
                Duration.ofMillis(20),
                Duration.ofSeconds(2))) {
            snapshot.start();
            assertThat(recovered.await(3, TimeUnit.SECONDS)).isTrue();
            // The loader signals immediately before publication; wait briefly for publication.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (true) {
                try {
                    assertThat(snapshot.get()).isEqualTo("safe");
                    break;
                } catch (BoundedSnapshot.SnapshotUnavailableException unavailable) {
                    if (System.nanoTime() >= deadline) throw unavailable;
                    Thread.yield();
                }
            }
            assertThat(snapshot.refreshFailures()).isEqualTo(1);
        }
    }

    @Test
    void equivalentDataReusesIdentityButRenewsFromNewLoadStart() {
        AtomicLong monotonic = new AtomicLong();
        AtomicLong wall = new AtomicLong(1_000_000);
        try (var snapshot = new BoundedSnapshot<>(
                () -> new String("same"),
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                monotonic::get,
                wall::get,
                String::equals)) {
            snapshot.refresh();
            String first = snapshot.get();
            monotonic.set(Duration.ofSeconds(2).toNanos());
            wall.addAndGet(2000);
            snapshot.refresh();
            assertThat(snapshot.get()).isSameAs(first);
            monotonic.set(Duration.ofSeconds(6).toNanos());
            wall.addAndGet(4000);
            assertThat(snapshot.get()).isSameAs(first);
            monotonic.set(Duration.ofSeconds(7).toNanos());
            wall.addAndGet(1000);
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void expiredOldIdentityIsNeverReusedEvenWhenNewDataIsEqual() {
        AtomicLong clock = new AtomicLong();
        AtomicLong wall = new AtomicLong(1_000_000);
        try (var snapshot = new BoundedSnapshot<>(
                () -> new String("same"),
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                clock::get,
                wall::get,
                String::equals)) {
            snapshot.refresh();
            var first = snapshot.get();
            clock.set(FIVE_SECONDS);
            wall.addAndGet(5000);
            snapshot.refresh();
            assertThat(snapshot.get()).isNotSameAs(first).isEqualTo(first);
        }
    }

    @Test
    void failedRefreshDropsExpiredGenerationWithoutAReader() {
        var clock = new AtomicLong();
        var loads = new AtomicInteger();
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    if (loads.incrementAndGet() == 1) return "original";
                    throw new IllegalStateException("unavailable");
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                clock::get,
                () -> 1_000_000L)) {
            snapshot.refresh();
            clock.set(FIVE_SECONDS - 1);
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("original");

            clock.set(FIVE_SECONDS);
            snapshot.refresh();
            // Make the old timestamps readable again in this fixture. A reader's
            // age check can no longer be what rejects the old value.
            clock.set(0);
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void closingDuringComparisonCannotRepublishOldIdentity() throws Exception {
        CountDownLatch comparing = new CountDownLatch(1), release = new CountDownLatch(1);
        try (var snapshot = new BoundedSnapshot<>(
                () -> new String("same"),
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                () -> 0L,
                () -> 1_000_000L,
                (a, b) -> {
                    comparing.countDown();
                    try {
                        return release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                })) {
            snapshot.refresh();
            Thread refresh = Thread.ofPlatform().start(snapshot::refresh);
            assertThat(comparing.await(5, TimeUnit.SECONDS)).isTrue();
            snapshot.close();
            release.countDown();
            refresh.join(5000);
            assertThat(refresh.isAlive()).isFalse();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        } finally {
            release.countDown();
        }
    }

    @Test
    void comparisonThatOutlivesCandidateDeadlineCannotPublish() {
        AtomicLong clock = new AtomicLong(), wall = new AtomicLong(1_000_000);
        try (var snapshot = new BoundedSnapshot<>(
                () -> new String("same"),
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                clock::get,
                wall::get,
                (a, b) -> {
                    clock.addAndGet(FIVE_SECONDS);
                    wall.addAndGet(5000);
                    return true;
                })) {
            snapshot.refresh();
            snapshot.refresh();
            assertThat(snapshot.refreshFailures()).isEqualTo(1);
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void expiresOnWallClockAdvanceEvenIfMonotonicClockStoppedDuringSleep() {
        AtomicLong monotonic = new AtomicLong(10);
        AtomicLong wall = new AtomicLong(1_000_000);
        try (var snapshot = new BoundedSnapshot<>(
                () -> "v1", INTERVAL, BoundedSnapshot.DEFAULT_MAX_STALENESS, monotonic::get, wall::get)) {
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("v1");
            wall.addAndGet(5_000);
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("v1");
        }
    }

    @Test
    void backwardsWallAdjustmentInvalidatesAndPreventsRefreshUntilClockRecovers() {
        AtomicLong monotonic = new AtomicLong(10);
        AtomicLong wall = new AtomicLong(1_000_000);
        try (var snapshot = new BoundedSnapshot<>(
                () -> "v1", INTERVAL, BoundedSnapshot.DEFAULT_MAX_STALENESS, monotonic::get, wall::get)) {
            snapshot.refresh();
            wall.incrementAndGet();
            assertThat(snapshot.get()).isEqualTo("v1");
            wall.decrementAndGet();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            snapshot.refresh();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            wall.incrementAndGet();
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("v1");
        }
        try (var restarted = new BoundedSnapshot<>(
                () -> "fresh", INTERVAL, BoundedSnapshot.DEFAULT_MAX_STALENESS, monotonic::get, wall::get)) {
            assertThatThrownBy(restarted::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            restarted.refresh();
            assertThat(restarted.get()).isEqualTo("fresh");
        }
    }

    @Test
    void refreshCannotPublishWhenWallAdvancesAcrossDeadlineWithFrozenMonotonicClock() {
        AtomicLong wall = new AtomicLong(1_000_000);
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    wall.addAndGet(5_000);
                    return "stale";
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                () -> 0,
                wall::get)) {
            snapshot.refresh();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(snapshot.refreshFailures()).isEqualTo(1);
        }
    }

    @Test
    void readsNeverLoadAndExpireFromRefreshStartEvenOnFailure() {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    if (calls.incrementAndGet() > 1) throw new IllegalStateException("offline");
                    clock.set(Duration.ofSeconds(2).toNanos());
                    return "v1";
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                clock::get)) {
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(calls).hasValue(0);
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("v1");
            clock.set(FIVE_SECONDS - 1);
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("v1");
            clock.set(FIVE_SECONDS);
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void slowOrNullRefreshCannotReviveExpiredSnapshot() {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    int call = calls.incrementAndGet();
                    if (call == 1) return "old";
                    if (call == 2) {
                        clock.addAndGet(FIVE_SECONDS);
                        return "too-old";
                    }
                    if (call == 3) return null;
                    return "fresh";
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                clock::get)) {
            snapshot.refresh();
            snapshot.refresh();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            snapshot.refresh();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            snapshot.refresh();
            assertThat(snapshot.get()).isEqualTo("fresh");
            clock.decrementAndGet();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void overlappingRefreshesCannotPublishOutOfOrderAndCloseInvalidates() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    calls.incrementAndGet();
                    loading.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                    return "value";
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                clock::get)) {
            Thread first = Thread.ofPlatform().start(snapshot::refresh);
            assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();
            snapshot.refresh();
            assertThat(calls).hasValue(1);
            snapshot.close();
            release.countDown();
            first.join(5000);
            assertThat(first.isAlive()).isFalse();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        } finally {
            release.countDown();
        }
    }

    @Test
    void expiredReaderCannotDiscardFreshConcurrentPublication() throws Exception {
        publicationAfterConcurrentInvalidation(false);
    }

    @Test
    void concurrentInvalidationCannotPublishCandidatePastDeadline() throws Exception {
        publicationAfterConcurrentInvalidation(true);
    }

    private void publicationAfterConcurrentInvalidation(boolean expireCandidate) throws Exception {
        AtomicLong monotonic = new AtomicLong();
        AtomicLong wall = new AtomicLong(1_000_000);
        AtomicInteger loads = new AtomicInteger();
        AtomicInteger workerWallReads = new AtomicInteger();
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch retrying = new CountDownLatch(1);
        CountDownLatch retryRelease = new CountDownLatch(1);
        try (var snapshot = new BoundedSnapshot<>(
                () -> loads.incrementAndGet() == 1 ? "old" : "new",
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                monotonic::get,
                () -> {
                    if (Thread.currentThread().getName().equals("snapshot-publisher")) {
                        int read = workerWallReads.incrementAndGet();
                        if (read != 2 && !(expireCandidate && read == 3)) return wall.get();
                        CountDownLatch reached = read == 2 ? publishing : retrying;
                        CountDownLatch resume = read == 2 ? release : retryRelease;
                        reached.countDown();
                        try {
                            if (!resume.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    }
                    return wall.get();
                })) {
            snapshot.refresh();
            monotonic.set(Duration.ofSeconds(4).toNanos());
            wall.addAndGet(4_000);
            Thread worker = Thread.ofPlatform().name("snapshot-publisher").start(snapshot::refresh);
            assertThat(publishing.await(5, TimeUnit.SECONDS)).isTrue();
            monotonic.set(FIVE_SECONDS);
            wall.addAndGet(1_000);
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            release.countDown();
            if (expireCandidate) {
                assertThat(retrying.await(5, TimeUnit.SECONDS)).isTrue();
                monotonic.set(Duration.ofSeconds(9).toNanos());
                wall.addAndGet(4_000);
                retryRelease.countDown();
            }
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
            if (expireCandidate) {
                assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                assertThat(snapshot.refreshFailures()).isEqualTo(1);
            } else {
                assertThat(snapshot.get()).isEqualTo("new");
                assertThat(snapshot.refreshFailures()).isZero();
            }
        } finally {
            release.countDown();
            retryRelease.countDown();
        }
    }

    @Test
    void customMaximumAgeAndInvalidConfigurations() {
        AtomicLong clock = new AtomicLong();
        try (var snapshot =
                new BoundedSnapshot<>(() -> "v", Duration.ofMillis(500), Duration.ofSeconds(2), clock::get)) {
            snapshot.refresh();
            clock.set(Duration.ofSeconds(2).toNanos() - 1);
            assertThat(snapshot.get()).isEqualTo("v");
            clock.incrementAndGet();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
        assertThatThrownBy(() -> new BoundedSnapshot<>(() -> "v", Duration.ZERO, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BoundedSnapshot<>(() -> "v", Duration.ofSeconds(1), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BoundedSnapshot<>(() -> "v", Duration.ofMillis(1001), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void compositePublicationSurvivesADoubledLoadAndJitterButNeverInheritsAnExpiredPredecessor() {
        var now = new AtomicLong();
        var load = new AtomicLong(138_424_000L);
        var predecessor = new java.util.concurrent.atomic.AtomicReference<Object>();
        var age = BoundedSnapshot.DEFAULT_MAX_STALENESS;
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    now.addAndGet(load.get());
                    return new Object();
                },
                age,
                age,
                now::get,
                () -> TimeUnit.NANOSECONDS.toMillis(now.get()),
                (a, b) -> false,
                Duration.ofHours(1),
                (old, next) -> predecessor.set(old))) {
            snapshot.refresh();
            var first = snapshot.get();
            now.addAndGet(snapshot.scheduledDelayNanos(load.get()) + TimeUnit.MILLISECONDS.toNanos(65));
            load.set(279_611_000L);
            snapshot.refresh();
            assertThat(predecessor.get()).isSameAs(first);
            assertThat(snapshot.get()).isNotSameAs(first);
            // A delayed scheduler cannot extend the publication identity into the outage window.
            now.addAndGet(FIVE_SECONDS);
            snapshot.refresh();
            assertThat(predecessor.get()).isNull();
            assertThat(snapshot.refreshFailures()).isZero();
        }
    }

    @Test
    void compositeJitterAllowanceRespectsShortWindowsRetryFloorAndExplicitCadence() {
        var age = BoundedSnapshot.DEFAULT_MAX_STALENESS;
        var shortAge = Duration.ofMillis(5);
        try (var composite = new BoundedSnapshot<>(Object::new, age, age, Object::equals, age, (old, next) -> {});
                var ordinary = new BoundedSnapshot<>(Object::new, age, age, Object::equals, age);
                var tiny =
                        new BoundedSnapshot<>(Object::new, shortAge, shortAge, Object::equals, age, (old, next) -> {});
                var frequent =
                        new BoundedSnapshot<>(Object::new, INTERVAL, age, Object::equals, age, (old, next) -> {})) {
            assertThat(composite.scheduledDelayNanos(138_424_000L)).isEqualTo(4_484_728_000L);
            assertThat(ordinary.scheduledDelayNanos(138_424_000L)).isEqualTo(4_584_728_000L);
            assertThat(composite.scheduledDelayNanos(Long.MAX_VALUE)).isEqualTo(100_000_000L);
            assertThat(tiny.scheduledDelayNanos(0)).isEqualTo(3_750_000L);
            assertThat(tiny.scheduledDelayNanos(1_000_000L)).isEqualTo(1_250_000L);
            assertThat(frequent.scheduledDelayNanos(138_424_000L)).isEqualTo(INTERVAL.toNanos());
        }
    }

    @Test
    void deadlineBudgetIncludesLoadDurationAndBoundsRetriesWithoutOverflow() {
        long ms = 1_000_000;
        assertThat(BoundedSnapshot.nextDelayNanos(FIVE_SECONDS, FIVE_SECONDS, 20 * ms))
                .isEqualTo(4880 * ms);
        assertThat(BoundedSnapshot.nextDelayNanos(FIVE_SECONDS, FIVE_SECONDS, 200 * ms))
                .isEqualTo(4400 * ms);
        assertThat(BoundedSnapshot.nextDelayNanos(FIVE_SECONDS, FIVE_SECONDS, Long.MAX_VALUE))
                .isEqualTo(100 * ms);
        assertThat(BoundedSnapshot.nextDelayNanos(250 * ms, FIVE_SECONDS, 20 * ms))
                .isEqualTo(250 * ms);
        assertThat(BoundedSnapshot.nextDelayNanos(5 * ms, 5 * ms, 2 * ms)).isEqualTo(1_250_000L);
        assertThat(BoundedSnapshot.nextDelayNanos(FIVE_SECONDS, 30 * FIVE_SECONDS, 20 * ms))
                .isEqualTo(FIVE_SECONDS);
    }

    @Test
    void equalCadenceKeepsOriginalLoadStartAsStrictExpiry() {
        var tick = new AtomicLong();
        var age = Duration.ofSeconds(5);
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    tick.addAndGet(100_000_000L);
                    return "initial";
                },
                age,
                age,
                tick::get)) {
            snapshot.refresh();
            tick.set(FIVE_SECONDS - 1);
            assertThat(snapshot.get()).isEqualTo("initial");
            tick.incrementAndGet();
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }

    @Test
    void equalCadenceRepublishesChangedData() throws Exception {
        var next = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var age = Duration.ofMillis(200);
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    if (loads.incrementAndGet() == 1) return "first";
                    next.countDown();
                    return "changed";
                },
                age,
                age)) {
            snapshot.start();
            snapshot.start();
            assertThat(next.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                try {
                    if (snapshot.get().equals("changed")) return;
                } catch (BoundedSnapshot.SnapshotUnavailableException ignored) {
                }
                Thread.onSpinWait();
            }
            throw new AssertionError("replacement did not become visible");
        }
    }

    @Test
    void closeDuringPublicationCannotRetainSecret() throws Exception {
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger ticks = new AtomicInteger();
        try (var snapshot =
                new BoundedSnapshot<>(() -> "secret-value", INTERVAL, BoundedSnapshot.DEFAULT_MAX_STALENESS, () -> {
                    if (ticks.incrementAndGet() == 2) {
                        publishing.countDown();
                        try {
                            if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException();
                        } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return 0;
                })) {
            Thread worker = Thread.ofPlatform().start(snapshot::refresh);
            assertThat(publishing.await(3, TimeUnit.SECONDS)).isTrue();
            snapshot.close();
            release.countDown();
            worker.join(3000);
            assertThat(worker.isAlive()).isFalse();
            var field = BoundedSnapshot.class.getDeclaredField("current");
            field.setAccessible(true);
            Object retained = ((java.util.concurrent.atomic.AtomicReference<?>) field.get(snapshot)).get();
            assertThat(String.valueOf(retained)).doesNotContain("secret-value");
            assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        } finally {
            release.countDown();
        }
    }

    @Test
    void failedRefreshIsObservableWithoutLeakingExceptionSecrets() {
        Logger logger = (Logger) LoggerFactory.getLogger(BoundedSnapshot.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        try (var snapshot = new BoundedSnapshot<>(
                () -> {
                    throw new IllegalStateException("secret-in-exception");
                },
                INTERVAL,
                BoundedSnapshot.DEFAULT_MAX_STALENESS,
                () -> 0)) {
            snapshot.refresh();
            snapshot.refresh();
            assertThat(snapshot.refreshFailures()).isEqualTo(2);
            assertThat(events.list).hasSize(1);
            assertThat(events.list.getFirst().getFormattedMessage()).doesNotContain("secret-in-exception");
            assertThat(events.list.getFirst().getThrowableProxy()).isNull();
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }
}
