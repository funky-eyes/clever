package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OAuthBackgroundWorkTest {
    @Test
    void usesAVirtualWorkerAndPreservesTheOriginalFailure() throws Exception {
        Thread caller = Thread.currentThread();
        Thread worker = OAuthBackgroundWork.call(Thread::currentThread);
        assertThat(worker).isNotSameAs(caller);
        assertThat(worker.isVirtual()).isTrue();
        var failure = new IllegalStateException("sentinel");
        assertThatThrownBy(() -> OAuthBackgroundWork.call(() -> {
                    throw failure;
                }))
                .isSameAs(failure);
    }

    @Test
    @Timeout(10)
    void interruptedCallerWaitsForAnUninterruptibleMutationToSettle() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch workerInterrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        AtomicBoolean committed = new AtomicBoolean();
        AtomicBoolean preservedInterrupt = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = Thread.ofVirtual().start(() -> {
            try {
                OAuthBackgroundWork.call(() -> {
                    started.countDown();
                    for (; ; ) {
                        try {
                            release.await();
                            break;
                        } catch (InterruptedException ignored) {
                            workerInterrupted.countDown();
                        }
                    }
                    committed.set(true);
                    return null;
                });
                failure.set(new AssertionError("expected interruption"));
            } catch (InterruptedException expected) {
                preservedInterrupt.set(Thread.currentThread().isInterrupted());
            } catch (Exception unexpected) {
                failure.set(unexpected);
            } finally {
                returned.countDown();
            }
        });
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            assertThat(workerInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(returned.await(100, TimeUnit.MILLISECONDS)).isFalse();
            release.countDown();
            assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(committed).isTrue();
            assertThat(preservedInterrupt).isTrue();
            assertThat(failure.get()).isNull();
        } finally {
            release.countDown();
        }
    }
}
