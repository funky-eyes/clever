package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentalCompletionBoundaryTest {
    @Test
    void independentlyReservedNotificationsProgressWhilePriorCallbacksRemainBlocked() throws Exception {
        var boundary = new ExperimentalCompletionBoundary(3);
        var first = boundary.<Integer>acquire();
        var second = boundary.<Integer>acquire();
        var third = boundary.<Integer>acquire();
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        first.operation().thenRun(() -> {
            started.countDown();
            await(release);
        });
        second.operation().thenRun(() -> {
            started.countDown();
            await(release);
        });
        try {
            first.internal().complete(1);
            second.internal().complete(2);
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(boundary.acquire()).isNull();
            boundary.close();
            assertThat(boundary.acquire()).isNull();
            third.internal().complete(3);
            // The first two callbacks remain blocked throughout this assertion.
            assertThat(third.operation().get(2, TimeUnit.SECONDS)).isEqualTo(3);
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancellationArbitratesAgainstTerminalSuccessBeforePublication() throws Exception {
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger threadCount = new AtomicInteger();
        try (var boundary = new ExperimentalCompletionBoundary(1, task -> {
            Thread thread = new Thread(
                    () -> {
                        threadCount.incrementAndGet();
                        workerStarted.countDown();
                        await(release);
                        task.run();
                    },
                    "completion-test-gated");
            thread.setDaemon(true);
            return thread;
        })) {
            var ticket = boundary.<Integer>acquire();
            try {
                assertThat(ticket.internal().complete(7)).isTrue();
                assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(ticket.operation().cancel(true)).isFalse();
                assertThat(ticket.operation().result().toCompletableFuture()).isNotDone();
            } finally {
                release.countDown();
            }
            assertThat(ticket.operation().get(2, TimeUnit.SECONDS)).isEqualTo(7);
            assertThat(threadCount).hasValue(1);
        }
    }

    @Test
    void derivedFutureTimeoutDoesNotMutateTheUnderlyingOperation() throws Exception {
        try (var boundary = new ExperimentalCompletionBoundary(1)) {
            var ticket = boundary.<Integer>acquire();
            var view = ticket.operation().result().toCompletableFuture().orTimeout(100, TimeUnit.MILLISECONDS);
            assertThatThrownBy(() -> view.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(TimeoutException.class);
            assertThat(ticket.internal()).isNotDone();
            assertThat(ticket.internal().complete(9)).isTrue();
            assertThat(ticket.operation().get(2, TimeUnit.SECONDS)).isEqualTo(9);
        }
    }

    @Test
    void explicitCancellationWinsOnlyBeforeOperationCompletes() throws Exception {
        try (var boundary = new ExperimentalCompletionBoundary(1)) {
            var ticket = boundary.<Integer>acquire();
            assertThat(ticket.operation().cancel(true)).isTrue();
            assertThat(ticket.internal().isCancelled()).isTrue();
            assertThat(ticket.internal().complete(1)).isFalse();
            assertThatThrownBy(() -> ticket.operation().get(2, TimeUnit.SECONDS))
                    .isInstanceOfAny(ExecutionException.class, java.util.concurrent.CancellationException.class);
        }
    }

    @Test
    void workerCreationFailureRejectsBeforeAnyTicketIsAccepted() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (var boundary = new ExperimentalCompletionBoundary(1, task -> {
            if (attempts.getAndIncrement() == 0) throw new OutOfMemoryError("fixture-only");
            Thread thread = new Thread(task, "completion-test-retry");
            thread.setDaemon(true);
            return thread;
        })) {
            assertThatThrownBy(boundary::acquire).isInstanceOf(RejectedExecutionException.class);
            var accepted = boundary.<Integer>acquire();
            assertThat(accepted).isNotNull();
            accepted.internal().complete(5);
            assertThat(accepted.operation().get(2, TimeUnit.SECONDS)).isEqualTo(5);
        }
    }

    @Test
    void sequentialNotificationsReuseIdleWorkerAndIdleWorkerRetires() throws Exception {
        AtomicInteger created = new AtomicInteger();
        var threads = new java.util.concurrent.CopyOnWriteArrayList<Thread>();
        try (var boundary = new ExperimentalCompletionBoundary(
                4,
                task -> {
                    created.incrementAndGet();
                    Thread thread = new Thread(task, "completion-test-idle");
                    thread.setDaemon(true);
                    threads.add(thread);
                    return thread;
                },
                TimeUnit.MILLISECONDS.toNanos(200))) {
            for (int i = 0; i < 20; i++) {
                var ticket = boundary.<Integer>acquire();
                assertThat(ticket).isNotNull();
                ticket.internal().complete(i);
                assertThat(ticket.operation().get(2, TimeUnit.SECONDS)).isEqualTo(i);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (boundary.idleWorkerCount() != 1 && System.nanoTime() < until) Thread.sleep(2);
                assertThat(boundary.idleWorkerCount()).isEqualTo(1);
            }
            assertThat(created).hasValue(1);
            threads.get(0).join(2000);
            assertThat(threads.get(0).isAlive()).isFalse();
            var next = boundary.<Integer>acquire();
            assertThat(next).isNotNull();
            next.internal().complete(21);
            assertThat(next.operation().get(2, TimeUnit.SECONDS)).isEqualTo(21);
            assertThat(created).hasValue(2);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
