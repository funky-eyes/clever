package icu.funkye.clever.execution;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class BucketConcurrencyGateTest {
    @Test
    void permitsReturnOnlyOnReleaseAndWakeWaiters() throws Exception {
        var gate = new BucketConcurrencyGate(1);
        assertThat(gate.tryAcquire()).isTrue();
        assertThat(gate.tryAcquire()).isFalse();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var started = new CountDownLatch(1);
            var waiting = executor.submit(() -> {
                started.countDown();
                return gate.tryAcquire(TimeUnit.SECONDS.toNanos(3));
            });
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(gate.tryAcquire(TimeUnit.MILLISECONDS.toNanos(20))).isFalse();
            gate.release();
            assertThat(waiting.get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(gate.tryAcquire()).isFalse();
            gate.release();
            assertThat(gate.tryAcquire()).isTrue();
        }
    }

    @Test
    void aHeldPermitIsNotReplenishedByElapsedTime() throws Exception {
        var gate = new BucketConcurrencyGate(1);
        assertThat(gate.tryAcquire()).isTrue();
        Thread.sleep(1_100);
        assertThat(gate.tryAcquire()).isFalse();
        gate.release();
        assertThat(gate.tryAcquire()).isTrue();
    }

    @Test
    void timedWaitersAreReleasedInQueueOrder() throws Exception {
        var gate = new BucketConcurrencyGate(1);
        assertThat(gate.tryAcquire()).isTrue();
        var admitted = new java.util.concurrent.ConcurrentLinkedQueue<Integer>();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread first = Thread.ofVirtual().start(() -> enterAndRelease(gate, 1, admitted, failure));
        awaitParked(first);
        Thread second = Thread.ofVirtual().start(() -> enterAndRelease(gate, 2, admitted, failure));
        awaitParked(second);
        gate.release();
        first.join(5_000);
        second.join(5_000);
        assertThat(first.isAlive()).isFalse();
        assertThat(second.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(admitted).containsExactly(1, 2);
    }

    @Test
    void interruptingQueuedFollowerDoesNotBlockHeadWaiter() throws Exception {
        var gate = new BucketConcurrencyGate(1);
        assertThat(gate.tryAcquire()).isTrue();
        var admitted = new java.util.concurrent.ConcurrentLinkedQueue<Integer>();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        Thread first = Thread.ofVirtual().start(() -> enterAndRelease(gate, 1, admitted, failure));
        awaitParked(first);
        Thread follower = Thread.ofVirtual().start(() -> {
            try {
                gate.tryAcquire(TimeUnit.SECONDS.toNanos(4));
                failure.set(new AssertionError("Interrupted follower unexpectedly acquired a permit"));
            } catch (InterruptedException expected) {
                interrupted.set(true);
            }
        });
        awaitParked(follower);
        follower.interrupt();
        follower.join(2_000);
        assertThat(follower.isAlive()).isFalse();
        assertThat(interrupted).isTrue();
        gate.release();
        first.join(5_000);
        assertThat(first.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(admitted).containsExactly(1);
        assertThat(gate.tryAcquire()).isTrue();
        gate.release();
    }

    private static void enterAndRelease(
            BucketConcurrencyGate gate,
            int id,
            java.util.Queue<Integer> admitted,
            java.util.concurrent.atomic.AtomicReference<Throwable> failure) {
        try {
            if (!gate.tryAcquire(TimeUnit.SECONDS.toNanos(4))) throw new AssertionError("permit timed out");
            admitted.add(id);
            gate.release();
        } catch (Throwable error) {
            failure.set(error);
        }
    }

    private static void awaitParked(Thread thread) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) Thread.sleep(1);
        assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
    }
}
