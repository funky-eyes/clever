package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static icu.funkye.clever.llm.LlmHealthStore.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;

class LlmLocalHealthStoreTest {
    private final AtomicLong clock = new AtomicLong();
    private final LlmLocalHealthStore store = new LlmLocalHealthStore(clock::get);
    private final LlmHealthStore.Target target =
            new LlmHealthStore.Target("model", 1, "provider", 1, new LlmHealthPolicy(2, 250));

    @Test
    void cooldownIgnoresOldObservationsAndAllowsOneRecovery() throws Exception {
        var first = store.acquire(target, 1_000);
        var concurrent = store.acquire(target, 1_000);
        store.observe(first, FAILURE);
        store.observe(concurrent, FAILURE);
        assertThat(store.acquire(target, 1_000)).isNull();
        assertThat(store.phase(target)).isEqualTo(LlmHealthStore.Phase.COOLDOWN);
        store.observe(first, SUCCESS);
        assertThat(store.acquire(target, 1_000)).isNull();

        clock.set(250);
        assertThat(store.phase(target)).isEqualTo(LlmHealthStore.Phase.RECOVERY_DUE);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var attempts = java.util.stream.IntStream.range(0, 20)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return store.acquire(target, 1_000);
                    }))
                    .toList();
            start.countDown();
            var permits = attempts.stream()
                    .map(future -> {
                        try {
                            return future.get();
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    })
                    .filter(java.util.Objects::nonNull)
                    .toList();
            assertThat(permits).hasSize(1);
            assertThat(store.phase(target)).isEqualTo(LlmHealthStore.Phase.RECOVERING);
            store.observe(permits.getFirst(), SUCCESS);
        }
        assertThat(store.acquire(target, 1_000)).isNotNull();
    }

    @Test
    void staleAndNeutralRecoveryNeverOverrideNewerLeaseOrRevision() {
        var oneFailure = store.acquire(target, 1_000);
        store.observe(oneFailure, FAILURE);
        store.observe(store.acquire(target, 1_000), FAILURE);
        clock.set(250);
        var first = store.acquire(target, 100);
        clock.set(350);
        var replacement = store.acquire(target, 100);
        store.observe(first, SUCCESS);
        assertThat(store.acquire(target, 100)).isNull();
        store.observe(replacement, NEUTRAL);
        var finalPermit = store.acquire(target, 100);
        assertThat(finalPermit).isNotNull();
        store.observe(finalPermit, FAILURE);
        assertThat(store.acquire(target, 100)).isNull();

        var revised = new LlmHealthStore.Target("model", 2, "provider", 2, target.policy());
        store.retainTargets(List.of(revised));
        store.observe(finalPermit, SUCCESS);
        assertThat(store.acquire(target, 100)).isNull();
        assertThat(store.phase(target)).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
        assertThat(store.acquire(revised, 100)).isNotNull();
    }

    @Test
    void backgroundFailureBlocksTrafficAndIgnoresStaleProbe() {
        var checked = new LlmHealthStore.Target(
                "checked", 1, "provider", 1, new LlmHealthPolicy(1, 250, new LlmHealthPolicy.Background(5, 1)));
        var probe = store.claimBackground(checked);
        assertThat(store.backgroundLeaseCurrent(probe)).isTrue();
        store.observeBackground(probe, LlmHealthStore.BackgroundOutcome.FAILURE, 503);
        assertThat(store.background(checked).statusCode()).isEqualTo(503);
        assertThat(store.phase(checked)).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
        assertThat(store.acquire(checked, 100)).isNull();
        clock.set(5_000);
        var retry = store.claimBackground(checked);
        store.observeBackground(probe, LlmHealthStore.BackgroundOutcome.SUCCESS, 200);
        assertThat(store.background(checked).statusCode()).isEqualTo(503);
        assertThat(store.acquire(checked, 100)).isNull();
        store.observeBackground(retry, LlmHealthStore.BackgroundOutcome.IGNORED, 429);
        assertThat(store.acquire(checked, 100)).isNull();
        clock.set(10_000);
        store.observeBackground(store.claimBackground(checked), LlmHealthStore.BackgroundOutcome.SUCCESS, 200);
        assertThat(store.background(checked).statusCode()).isEqualTo(200);
        assertThat(store.acquire(checked, 100)).isNotNull();
    }

    @Test
    void separateProcessesDoNotShareHealth() {
        var other = new LlmLocalHealthStore(clock::get);
        store.observe(store.acquire(target, 100), FAILURE);
        store.observe(store.acquire(target, 100), FAILURE);
        assertThat(store.acquire(target, 100)).isNull();
        assertThat(other.acquire(target, 100)).isNotNull();
    }

    @Test
    void ungrantedTargetHasDefaultManagementHealthButCannotAcquire() {
        store.retainTargets(List.of());
        assertThat(store.phase(target)).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
        assertThat(store.acquire(target, 100)).isNull();
        assertThat(store.managementPhase(target)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
    }

    @Test
    void resetRejectsInFlightObservationsEvenWhenTheSameTargetReturns() {
        var previous = store.acquire(target, 100);
        store.retainTargets(List.of());
        store.retainTargets(List.of(target));
        var current = store.acquire(target, 100);
        store.observe(previous, FAILURE);
        store.observe(current, FAILURE);
        assertThat(store.phase(target)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        store.reset(target);
        var afterReset = store.acquire(target, 100);
        store.observe(current, FAILURE);
        store.observe(afterReset, FAILURE);
        assertThat(store.phase(target)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
    }
}
