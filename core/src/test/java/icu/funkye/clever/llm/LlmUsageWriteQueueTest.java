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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LlmUsageWriteQueueTest {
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
    void authorizationAndWrappedConnectionFailuresRetainFifoUntilStorageRecovers() throws Exception {
        var chained = new SQLException("pool wrapper", "42000");
        chained.setNextException(new SQLException("authentication rejected", "28000"));
        var caused = new SQLException("pool wrapper", "42000", new SQLException("authentication rejected", "28P01"));
        Throwable deeplyWrapped = new SQLException("authentication rejected", "28P01");
        for (int i = 0; i < 130; i++) deeplyWrapped = new IllegalStateException("wrapper", deeplyWrapped);
        var failures = List.<Throwable>of(
                new SQLException("postgres authentication rejected", "28P01"),
                new SQLException("mysql authentication rejected", "28000"),
                new SQLInvalidAuthorizationSpecException("authentication rejected"),
                new SQLNonTransientConnectionException("connection unavailable", "08001"),
                new SQLException("database access denied", "42000", 1044),
                new SQLException("table access denied", "42000", 1142),
                new SQLException("column access denied", "42000", 1143),
                new SQLException("privilege denied", "42000", 1227),
                new SQLException("postgres permission denied", "42501"),
                new SQLException("database system error", "58030"),
                new SQLException("schema temporarily unavailable", "42P01"),
                chained,
                caused,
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
        for (var failure : List.of(new SQLException("constraint violation", "23503"), wrapped)) {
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
        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 1, Duration.ofSeconds(2));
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
        release.countDown();
        queue.close();
    }
}
