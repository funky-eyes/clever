package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmUsageWriteQueueTest {
    @Test
    void memoryBatchWindowDefaultsToOneSecondAndAcceptsAnExplicitOverride() {
        String key = "CLEVER_LLM_USAGE_WRITE_BATCH_WINDOW_MS";
        assertThat(LlmUsageWriteQueue.batchWindowMillisFrom(Map.of())).isEqualTo(1000);
        assertThat(LlmUsageWriteQueue.batchWindowMillisFrom(Map.of(key, "  "))).isEqualTo(1000);
        assertThat(LlmUsageWriteQueue.batchWindowMillisFrom(Map.of(key, " 40 ")))
                .isEqualTo(40);
        assertThat(LlmUsageWriteQueue.batchWindowMillisFrom(Map.of(key, "0"))).isZero();
        for (String invalid : List.of("-1", "bad", "2147483648")) {
            assertThatThrownBy(() -> LlmUsageWriteQueue.batchWindowMillisFrom(Map.of(key, invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    void memoryBatchesUseOneSecondFromPublicationWithoutDelayingTheSameRequestTwice() throws Exception {
        var first = new CountDownLatch(1);
        var both = new CountDownLatch(2);
        var received = new CopyOnWriteArrayList<LlmUsageEvent>();
        try (var queue = new LlmUsageWriteQueue(new PlatformRuntimeMetrics())) {
            var publisher = queue.batchPublisher(received::add, events -> {
                received.addAll(events);
                first.countDown();
                both.countDown();
                return true;
            });
            var a = explanation("same", 200);
            var b = explanation("same", 201);
            long started = System.nanoTime();
            assertThat(publisher.publish(a)).isTrue();
            assertThat(publisher.publish(b)).isTrue();
            assertThat(first.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(System.nanoTime() - started)
                    .as("default collection window in nanoseconds")
                    .isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(1));
            assertThat(both.await(750, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(received).containsExactly(a, b);
        }
    }

    @Test
    void fullBatchDoesNotWaitForTheRestOfTheWindow() throws Exception {
        var full = new CountDownLatch(1);
        var busy = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 256, Duration.ofSeconds(5))) {
            try {
                // Leave one consumer available so the 128 independent events form a single batch.
                for (int n = 0; n < 3; n++) {
                    assertThat(queue.submitLocal(n, () -> {
                                busy.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new SQLException(e);
                                }
                            }))
                            .isTrue();
                }
                assertThat(busy.await(3, TimeUnit.SECONDS)).isTrue();
                var publisher = queue.batchPublisher(event -> {}, events -> {
                    if (events.size() == 128) full.countDown();
                    return true;
                });
                for (int n = 0; n < 128; n++) {
                    assertThat(publisher.publish(explanation("full-" + n, 200))).isTrue();
                }
                assertThat(full.await(750, TimeUnit.MILLISECONDS)).isTrue();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void shutdownDrainsPartialBatchesBeforeTheCollectionWindowExpires() throws Exception {
        var written = new CountDownLatch(1);
        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 16, Duration.ofMillis(650));
        try (queue) {
            var publisher = queue.batchPublisher(event -> {}, events -> {
                written.countDown();
                return true;
            });
            assertThat(publisher.publish(explanation("closing", 200))).isTrue();
            assertThat(written.await(150, TimeUnit.MILLISECONDS)).isFalse();
        }
        assertThat(written.getCount()).isZero();
        assertThat(queue.queued()).isZero();
    }

    @Test
    void transientBatchFailureRetriesIndependentHeadsWithoutReordering() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var failed = new AtomicBoolean();
        var received = new CopyOnWriteArrayList<LlmUsageEvent>();
        try (var queue = new LlmUsageWriteQueue(
                metrics, 1024, Duration.ofSeconds(10), new LlmUsageWriteQueue.RetrySettings(1, 10))) {
            var publisher = queue.batchPublisher(received::add, events -> {
                if (events.size() > 128
                        || events.stream()
                                        .map(LlmUsageEvent::requestId)
                                        .distinct()
                                        .count()
                                != events.size()) throw new AssertionError("Invalid batch");
                if (failed.compareAndSet(false, true)) throw new SQLTransientConnectionException("unavailable");
                received.addAll(events);
                return true;
            });
            for (int i = 0; i < 256; i++) {
                assertThat(publisher.publish(explanation("id-" + i, 200))).isTrue();
                assertThat(publisher.publish(explanation("id-" + i, 201))).isTrue();
            }
        }
        assertThat(failed).isTrue();
        assertThat(received).hasSize(512);
        for (int i = 0; i < 256; i++) {
            assertThat(received.indexOf(explanation("id-" + i, 200)))
                    .isNotNegative()
                    .isLessThan(received.indexOf(explanation("id-" + i, 201)));
        }
        assertThat(metrics.prometheus())
                .contains("clever_llm_usage_write_pending 0", "clever_llm_usage_write_failures_total 0");
    }

    @Test
    void oneInvalidRecordDoesNotPoisonOtherGroupsOrConsumers() throws Exception {
        var received = new CopyOnWriteArrayList<LlmUsageEvent>();
        var metrics = new PlatformRuntimeMetrics();
        var batches = new AtomicInteger();
        try (var queue = new LlmUsageWriteQueue(metrics)) {
            var publisher = queue.batchPublisher(
                    event -> {
                        if (event.requestId().equals("id-3")) throw new SQLException("bad record", "22001");
                        received.add(event);
                    },
                    events -> {
                        batches.incrementAndGet();
                        throw new SQLException("conflict", "23505");
                    });
            for (int i = 0; i < 128; i++)
                assertThat(publisher.publish(explanation("id-" + i, 200))).isTrue();
            assertThat(queue.publisher(received::add).publish(explanation("other", 204)))
                    .isTrue();
        }
        assertThat(batches.get()).isPositive();
        assertThat(received)
                .hasSize(128)
                .doesNotContain(explanation("id-3", 200))
                .contains(explanation("other", 204));
        assertThat(metrics.prometheus())
                .contains("clever_llm_usage_write_pending 0", "clever_llm_usage_write_failures_total 1");
    }

    private static LlmUsageEvent.AttemptCompleted charge(String id) {
        return new LlmAccountingAttempt(
                        new LlmUsageStore.Key(id, 1),
                        "caller",
                        new LlmRegistry.Model("model", "team", "alias", "provider", "upstream", true, 1),
                        false,
                        1000,
                        5000,
                        false,
                        null,
                        null)
                .event(
                        PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS,
                        new LlmUsageStore.Counts(5, 2, null, 7),
                        null,
                        12,
                        null,
                        false,
                        false);
    }

    @Test
    void oneCollectorPairsBothPublicationOrdersAndHoldsEachPermitUntilCommit() throws Exception {
        var batches = new CopyOnWriteArrayList<List<LlmUsageEvent>>();
        var metrics = new PlatformRuntimeMetrics();
        var committed = new CountDownLatch(1);
        var queue = new LlmUsageWriteQueue(metrics, 64, Duration.ofSeconds(5));
        var expected = new ArrayList<LlmUsageEvent>();
        try (queue) {
            var publisher = queue.batchPublisher(
                    event -> {
                        throw new AssertionError();
                    },
                    events -> {
                        batches.add(List.copyOf(events));
                        committed.countDown();
                        return true;
                    });
            for (int i = 0; i < 32; i++) {
                String id = "paired-" + i;
                expected.add(i % 2 == 0 ? charge(id) : explanation(id, 200));
                expected.add(i % 2 == 0 ? explanation(id, 200) : charge(id));
            }
            for (var event : expected) assertThat(publisher.publish(event)).isTrue();
            assertThat(queue.queued()).isEqualTo(64);
            assertThat(publisher.publish(charge("overflow"))).isFalse();
            assertThat(committed.await(3, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(batches).containsExactly(expected);
        assertThat(queue.queued()).isZero();
        assertThat(metrics.prometheus())
                .contains("clever_llm_usage_write_pending 0", "clever_llm_usage_write_failures_total 1");
    }

    @Test
    void retriesThePairTogetherAndLeavesLaterWritesBehindIt() throws Exception {
        var attempts = new CopyOnWriteArrayList<List<LlmUsageEvent>>();
        var ordinary = new CopyOnWriteArrayList<Integer>();
        var pair = List.<LlmUsageEvent>of(charge("retry"), explanation("retry", 200));
        var queue = new LlmUsageWriteQueue(
                PlatformRuntimeMetrics.disabled(),
                3,
                Duration.ofSeconds(5),
                new LlmUsageWriteQueue.RetrySettings(1, 10));
        try (queue) {
            var publisher = queue.batchPublisher(
                    event -> {
                        throw new AssertionError();
                    },
                    events -> {
                        attempts.add(List.copyOf(events));
                        if (attempts.size() == 1) throw new SQLTransientConnectionException();
                        return true;
                    });
            for (var event : pair) assertThat(publisher.publish(event)).isTrue();
            assertThat(queue.submitLocal("retry", () -> ordinary.add(attempts.size())))
                    .isTrue();
        }
        assertThat(attempts).containsExactly(pair, pair);
        assertThat(ordinary).containsExactly(2);
        assertThat(queue.queued()).isZero();
    }

    @Test
    void unsupportedPairFallsBackInOrderWithoutAcknowledgingItsSecondWrite() throws Exception {
        var writes = new CopyOnWriteArrayList<LlmUsageEvent>();
        var pair = List.<LlmUsageEvent>of(charge("fallback"), explanation("fallback", 200));
        var seen = new CopyOnWriteArrayList<List<LlmUsageEvent>>();
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 2, Duration.ofSeconds(4))) {
            var publisher = queue.batchPublisher(writes::add, events -> {
                seen.add(List.copyOf(events));
                return false;
            });
            for (var event : pair) assertThat(publisher.publish(event)).isTrue();
        }
        assertThat(seen.getFirst()).isEqualTo(pair);
        assertThat(writes).containsExactlyElementsOf(pair);
    }

    @Test
    void pairedExhaustionCountsBothDiscardsAndKeepsTheFollowingWrite() throws Exception {
        for (boolean reversed : List.of(false, true)) {
            var metrics = new PlatformRuntimeMetrics();
            var tries = new CopyOnWriteArrayList<List<LlmUsageEvent>>();
            var delivered = new AtomicInteger();
            var queue = new LlmUsageWriteQueue(
                    metrics, 3, Duration.ofSeconds(5), new LlmUsageWriteQueue.RetrySettings(1, 10));
            var pair = List.<LlmUsageEvent>of(charge("pair"), explanation("pair", 200));
            var ordered = reversed ? pair.reversed() : pair;
            try (queue) {
                var publisher = queue.batchPublisher(
                        event -> {
                            throw new AssertionError();
                        },
                        events -> {
                            tries.add(List.copyOf(events));
                            throw new SQLTransientConnectionException();
                        });
                for (var event : ordered) assertThat(publisher.publish(event)).isTrue();
                assertThat(queue.submitLocal("pair", delivered::incrementAndGet))
                        .isTrue();
            }
            assertThat(tries).containsExactly(ordered, ordered);
            assertThat(delivered).hasValue(1);
            assertThat(queue.queued()).isZero();
            assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 2");
        }
    }

    @Test
    void aPartnerPublishedDuringRetryKeepsItsOwnRetryBudget() throws Exception {
        var attempts = new CopyOnWriteArrayList<List<LlmUsageEvent>>();
        var original = charge("late");
        var late = explanation("late", 200);
        var queue = new LlmUsageWriteQueue(
                PlatformRuntimeMetrics.disabled(),
                2,
                Duration.ofSeconds(5),
                new LlmUsageWriteQueue.RetrySettings(1, 10));
        var sent = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        try (queue) {
            var publisher = queue.batchPublisher(
                    event -> {
                        throw new AssertionError();
                    },
                    events -> {
                        attempts.add(List.copyOf(events));
                        if (attempts.size() == 1) {
                            sent.countDown();
                            try {
                                if (!released.await(3, TimeUnit.SECONDS)) throw new AssertionError();
                            } catch (InterruptedException e) {
                                throw new AssertionError(e);
                            }
                        }
                        if (attempts.size() <= 3) throw new SQLTransientConnectionException();
                        return true;
                    });
            try {
                assertThat(publisher.publish(original)).isTrue();
                assertThat(sent.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(publisher.publish(late)).isTrue();
            } finally {
                released.countDown();
            }
        }
        assertThat(attempts).containsExactly(List.of(original), List.of(original), List.of(late), List.of(late));
        assertThat(queue.queued()).isZero();
    }

    private static LlmUsageEvent.ExplanationCreated explanation(String id, int status) {
        return new LlmUsageEvent.ExplanationCreated(
                id,
                new LlmUsageStore.ExplanationOwner("team", "caller", "identity", true),
                new LlmUsageStore.RouteExplanation("alias", "ordered", status, "ok", List.of(), List.of()));
    }

    @Test
    void exposesPendingWorkUntilCompletion() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var gate = new CountDownLatch(1);
        try (var queue = new LlmUsageWriteQueue(metrics)) {
            try {
                assertThat(queue.submit(() -> {
                            try {
                                gate.await();
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new SQLException(interrupted);
                            }
                        }))
                        .isTrue();
                assertThat(metrics.prometheus().lines().filter(l -> l.startsWith("clever_llm_usage_write_pending ")))
                        .containsExactly("clever_llm_usage_write_pending 1");
            } finally {
                gate.countDown();
            }
        }
        assertThat(metrics.prometheus()).contains("clever_llm_usage_write_pending 0");
    }

    @Test
    void capacityDefaultsFollowAccountingModeAndAllowExplicitOverrides() {
        String mode = "CLEVER_LLM_ACCOUNTING_MODE";
        String capacity = "CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY";
        assertThat(LlmUsageWriteQueue.capacityFrom(Map.of())).isEqualTo(131_072);
        assertThat(LlmUsageWriteQueue.capacityFrom(Map.of(mode, "memory", capacity, "  ")))
                .isEqualTo(131_072);
        assertThat(LlmUsageWriteQueue.capacityFrom(Map.of(mode, "database"))).isEqualTo(10_000);
        for (String value : List.of("memory", "database")) {
            assertThat(LlmUsageWriteQueue.capacityFrom(Map.of(mode, value, capacity, " 7 ")))
                    .isEqualTo(7);
            for (String invalid : List.of("0", "-1", "bad", "2147483648")) {
                assertThatThrownBy(() -> LlmUsageWriteQueue.capacityFrom(Map.of(mode, value, capacity, invalid)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(capacity);
            }
        }
    }

    @Test
    void memoryQueueDrainsABurstAndOnlyDropsTheOverflow() throws Exception {
        var release = new CountDownLatch(1);
        var delivered = new AtomicInteger();
        var metrics = new PlatformRuntimeMetrics();
        int capacity = LlmUsageWriteQueue.capacityFrom(Map.of("CLEVER_LLM_ACCOUNTING_MODE", "memory"));
        try (var queue = new LlmUsageWriteQueue(metrics, capacity, Duration.ofSeconds(10))) {
            // One FIFO group holds all writes behind its first entry until the boundary is checked.
            try {
                assertThat(queue.submit(() -> {
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new SQLException(e);
                            }
                            delivered.incrementAndGet();
                        }))
                        .isTrue();
                LlmUsageWriteQueue.Write write = delivered::incrementAndGet;
                int accepted = 1;
                while (accepted < 131_072 && queue.submit(write)) accepted++;
                assertThat(accepted).isEqualTo(131_072);
                assertThat(queue.queued()).isEqualTo(accepted);
                assertThat(queue.submit(write)).isFalse();
            } finally {
                release.countDown();
            }
        }
        assertThat(delivered).hasValue(131_072);
        assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 1");
    }

    @Test
    void retrySettingsDefaultAndValidateOperatorValues() {
        assertThat(LlmUsageWriteQueue.RetrySettings.from(Map.of()))
                .isEqualTo(new LlmUsageWriteQueue.RetrySettings(3, 1000));
        assertThat(LlmUsageWriteQueue.RetrySettings.from(Map.of(
                        "CLEVER_LLM_USAGE_WRITE_MAX_RETRIES", "0",
                        "CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS", "25")))
                .isEqualTo(new LlmUsageWriteQueue.RetrySettings(0, 25));
        assertThatThrownBy(
                        () -> LlmUsageWriteQueue.RetrySettings.from(Map.of("CLEVER_LLM_USAGE_WRITE_MAX_RETRIES", "-1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        LlmUsageWriteQueue.RetrySettings.from(Map.of("CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        LlmUsageWriteQueue.RetrySettings.from(Map.of("CLEVER_LLM_USAGE_WRITE_MAX_RETRIES", "invalid")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void exhaustsRetriesAndDropsOnlyTheFailedWriteBeforeContinuingTheGroup() throws Exception {
        var attempts = new CopyOnWriteArrayList<Long>();
        var next = new CountDownLatch(1);
        var metrics = new PlatformRuntimeMetrics();
        try (var queue = new LlmUsageWriteQueue(
                metrics, 2, Duration.ofSeconds(3), new LlmUsageWriteQueue.RetrySettings(3, 40))) {
            assertThat(queue.submit(() -> {
                        attempts.add(System.nanoTime());
                        throw new SQLTransientConnectionException("offline");
                    }))
                    .isTrue();
            assertThat(queue.submit(next::countDown)).isTrue();
            assertThat(next.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(attempts).hasSize(4);
            for (int i = 1; i < attempts.size(); i++) {
                assertThat(TimeUnit.NANOSECONDS.toMillis(attempts.get(i) - attempts.get(i - 1)))
                        .isGreaterThanOrEqualTo(35);
            }
            assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 1");
        }
    }

    @Test
    void zeroRetriesDiscardsOnFirstFailure() throws Exception {
        var attempts = new AtomicInteger();
        var next = new CountDownLatch(1);
        try (var queue = new LlmUsageWriteQueue(
                PlatformRuntimeMetrics.disabled(),
                2,
                Duration.ofSeconds(2),
                new LlmUsageWriteQueue.RetrySettings(0, 1000))) {
            assertThat(queue.submit(() -> {
                        attempts.incrementAndGet();
                        throw new SQLException("offline", "08001");
                    }))
                    .isTrue();
            assertThat(queue.submit(next::countDown)).isTrue();
            assertThat(next.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(attempts).hasValue(1);
        }
    }

    @Test
    void terminationRunsShutdownHookAndDrainsQueuedWrites(@TempDir Path directory) throws Exception {
        var result = directory.resolve("drained.txt");
        var output = directory.resolve("child.log");
        var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        ShutdownFixture.class.getName(),
                        result.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (process.isAlive()
                    && System.nanoTime() < deadline
                    && (!Files.exists(output) || !Files.readString(output).contains("QUEUE_READY"))) Thread.sleep(25);
            assertThat(Files.readString(output)).contains("QUEUE_READY");
            process.destroy();
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(Files.readString(result)).isEqualTo("first\nsecond\n");
            assertThat(Files.readString(directory.resolve("other.txt"))).isEqualTo("other\n");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    public static final class ShutdownFixture {
        public static void main(String[] args) throws Exception {
            var release = new CountDownLatch(1);
            var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(5));
            var path = Path.of(args[0]);
            queue.submit(() -> {
                try {
                    release.await();
                    Files.writeString(path, "first\n", StandardCharsets.UTF_8);
                } catch (Exception failure) {
                    throw new java.sql.SQLException(failure);
                }
            });
            queue.submit(() -> {
                try {
                    Files.writeString(
                            path, "second\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
                } catch (Exception failure) {
                    throw new java.sql.SQLException(failure);
                }
            });
            queue.submitLocal("other-request", () -> {
                try {
                    release.await();
                    Files.writeString(path.resolveSibling("other.txt"), "other\n", StandardCharsets.UTF_8);
                } catch (Exception failure) {
                    throw new java.sql.SQLException(failure);
                }
            });
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                release.countDown();
                try {
                    queue.close();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            System.out.println("QUEUE_READY");
            System.out.flush();
            Thread.sleep(Duration.ofMinutes(1));
        }
    }

    @Test
    void retriesInOrderAndDrainsOnClose() throws Exception {
        var online = new AtomicBoolean();
        var calls = new CountDownLatch(1);
        var values = new ArrayList<Integer>();
        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(3));
        queue.submit(() -> {
            calls.countDown();
            if (!online.get()) throw new SQLTransientConnectionException("offline");
            values.add(1);
        });
        queue.submit(() -> values.add(2));
        assertThat(calls.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(values).isEmpty();
        online.set(true);
        queue.close();
        assertThat(values).isEqualTo(List.of(1, 2));
    }

    @Test
    void shutdownDeadlineReturnsWhenAWriteCannotFinishAndRejectsNewWrites() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 2, Duration.ofMillis(100));
        try {
            assertThat(queue.submit(() -> {
                        entered.countDown();
                        while (release.getCount() != 0) {
                            try {
                                release.await();
                            } catch (InterruptedException expected) {
                                interrupted.countDown();
                            }
                        }
                        finished.countDown();
                    }))
                    .isTrue();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();
            queue.close();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(2000);
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(queue.submit(() -> {})).isFalse();
        } finally {
            release.countDown();
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void authorizationAndWrappedConnectionFailuresRetainFifoUntilStorageRecovers() throws Exception {
        var chained = new SQLException("pool wrapper", "42000");
        chained.setNextException(new SQLException("authentication rejected", "28000"));
        var caused = new SQLException("pool wrapper", "42000", new SQLException("authentication rejected", "28P01"));
        var cyclic = new SQLException("cyclic pool failure", "42000");
        cyclic.setNextException(cyclic);
        Throwable deeplyWrapped = new SQLException("authentication rejected", "28P01");
        for (int i = 0; i < 130; i++) deeplyWrapped = new IllegalStateException("wrapper", deeplyWrapped);
        var failures = List.<Throwable>of(
                new SQLException("postgres authentication rejected", "28P01"),
                new SQLException("mysql authentication rejected", "28000"),
                new SQLInvalidAuthorizationSpecException("authentication rejected"),
                new SQLNonTransientConnectionException("connection unavailable", "08001"),
                new SQLException("database access denied", "42000", 1044),
                new SQLException("login denied", "42000", 1045),
                new SQLException("table access denied", "42000", 1142),
                new SQLException("column access denied", "42000", 1143),
                new SQLException("privilege denied", "42000", 1227),
                new SQLException("postgres permission denied", "42501"),
                new SQLException("database system error", "58030"),
                new SQLException("schema temporarily unavailable", "42P01"),
                chained,
                caused,
                cyclic,
                new IllegalStateException("wrapper", new SQLException("authentication rejected", "28P01")),
                deeplyWrapped);
        for (var failure : failures) {
            var online = new AtomicBoolean();
            var firstAttempt = new CountDownLatch(1);
            var secondWrite = new CountDownLatch(1);
            var attempts = new AtomicInteger();
            var values = new CopyOnWriteArrayList<Integer>();
            try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(3))) {
                assertThat(queue.submit(() -> {
                            attempts.incrementAndGet();
                            if (!online.get()) {
                                firstAttempt.countDown();
                                if (failure instanceof SQLException sql) throw sql;
                                throw (RuntimeException) failure;
                            }
                            values.add(1);
                        }))
                        .isTrue();
                assertThat(queue.submit(() -> {
                            values.add(2);
                            secondWrite.countDown();
                        }))
                        .isTrue();
                assertThat(firstAttempt.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(secondWrite.await(250, TimeUnit.MILLISECONDS)).isFalse();
                assertThat(queue.queued()).isEqualTo(2);
                online.set(true);
                assertThat(secondWrite.await(3, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(attempts.get()).isGreaterThanOrEqualTo(2);
            assertThat(values).containsExactly(1, 2);
        }
    }

    @Test
    void permanentConstraintFailureDoesNotBlockSubsequentWrites() throws Exception {
        var wrapped = new SQLException("store wrapper", new java.sql.SQLIntegrityConstraintViolationException());
        for (var failure : List.of(
                new SQLException("constraint violation", "23503"),
                new SQLException("invalid data", "22001"),
                new java.sql.SQLDataException("invalid data"),
                wrapped)) {
            var completed = new CountDownLatch(1);
            try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(3))) {
                assertThat(queue.submit(() -> {
                            throw failure;
                        }))
                        .isTrue();
                assertThat(queue.submit(completed::countDown)).isTrue();
                assertThat(completed.await(2, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void programmingFailureIsDiscardedWithoutBlockingLaterUsage() throws Exception {
        var attempts = new AtomicInteger();
        var completed = new CountDownLatch(1);
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 2, Duration.ofSeconds(3))) {
            assertThat(queue.submit(() -> {
                        attempts.incrementAndGet();
                        throw new IllegalStateException("invalid event");
                    }))
                    .isTrue();
            assertThat(queue.submit(completed::countDown)).isTrue();
            assertThat(completed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(attempts).hasValue(1);
        }
    }

    @Test
    void consumersProcessDifferentRequestsConcurrentlyWithoutReorderingTheSameRequest() throws Exception {
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondRequest = new CountDownLatch(1);
        var secondSameRequest = new CountDownLatch(1);
        var order = new CopyOnWriteArrayList<Integer>();
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(3))) {
            assertThat(queue.submitLocal("request-a", () -> {
                        firstEntered.countDown();
                        try {
                            if (!releaseFirst.await(2, TimeUnit.SECONDS))
                                throw new SQLException("test timeout", "22000");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new SQLException("interrupted", e);
                        }
                        order.add(1);
                    }))
                    .isTrue();
            assertThat(firstEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(queue.submitLocal("request-a", () -> {
                        order.add(2);
                        secondSameRequest.countDown();
                    }))
                    .isTrue();
            assertThat(queue.submitLocal("request-b", secondRequest::countDown)).isTrue();
            assertThat(secondRequest.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(secondSameRequest.await(200, TimeUnit.MILLISECONDS)).isFalse();
            releaseFirst.countDown();
            assertThat(secondSameRequest.await(2, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(order).containsExactly(1, 2);
    }

    @Test
    void failedRequestBacksOffWithoutBlockingAnotherRequestAndRetainsItsOrder() throws Exception {
        var online = new AtomicBoolean();
        var failed = new CountDownLatch(1);
        var other = new CountDownLatch(1);
        var order = new CopyOnWriteArrayList<Integer>();
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(3))) {
            assertThat(queue.submitLocal("request-a", () -> {
                        if (!online.get()) {
                            failed.countDown();
                            throw new SQLException("permission denied", "42501");
                        }
                        order.add(1);
                    }))
                    .isTrue();
            assertThat(queue.submitLocal("request-a", () -> order.add(2))).isTrue();
            assertThat(failed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(queue.submitLocal("request-b", other::countDown)).isTrue();
            assertThat(other.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(order).isEmpty();
            // The callback signals before its consumer releases the capacity permit.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (queue.queued() != 2 && System.nanoTime() < deadline) Thread.yield();
            assertThat(queue.queued()).isEqualTo(2);
            online.set(true);
        }
        assertThat(order).containsExactly(1, 2);
    }

    @Test
    void capacityCountsActiveAndDelayedWrites() throws Exception {
        var failed = new CountDownLatch(1);
        var blocking = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var healthy = new AtomicBoolean();
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 2, Duration.ofSeconds(3))) {
            assertThat(queue.submitLocal("request-a", () -> {
                        if (!healthy.get()) {
                            failed.countDown();
                            throw new SQLException("permission denied", "42501");
                        }
                    }))
                    .isTrue();
            assertThat(failed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(queue.submitLocal("request-b", () -> {
                        entered.countDown();
                        try {
                            blocking.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new SQLException("interrupted", e);
                        }
                    }))
                    .isTrue();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(queue.queued()).isEqualTo(2);
            assertThat(queue.submitLocal("request-c", () -> {})).isFalse();
            healthy.set(true);
            blocking.countDown();
        }
    }

    @Test
    void typedPublisherDeliversDataAndRedactsItsStringRepresentation() throws Exception {
        var received = new CopyOnWriteArrayList<LlmUsageEvent>();
        var event = new LlmUsageEvent.ExplanationCreated(
                "request-a",
                new LlmUsageStore.ExplanationOwner("sensitive-team", "sensitive-caller", "digest", true),
                new LlmUsageStore.RouteExplanation("sensitive-alias", "ordered", 200, "ok", List.of(), List.of()));
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 2, Duration.ofSeconds(3))) {
            LlmUsageEventPublisher publisher = queue.publisher(received::add);
            assertThat(publisher.publish(event)).isTrue();
        }
        assertThat(received).containsExactly(event);
        assertThat(event.toString()).doesNotContain("sensitive", "digest", "request-a");
    }

    @Test
    void preservesQueuedEventsWhenFull() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var metrics = new PlatformRuntimeMetrics();
        var queue = new LlmUsageWriteQueue(metrics, 1, Duration.ofSeconds(2));
        assertThat(queue.submit(() -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }))
                .isTrue();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(queue.submit(() -> {})).isFalse();
        assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 1");
        release.countDown();
        queue.close();
    }
}
