package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static icu.funkye.clever.llm.LlmHealthStore.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;

class LlmLocalHealthStoreTest {
    @Test
    void callerSeesOnlyRemainingIntervalsForCurrentHealthConditions() {
        var route = new LlmHealthStore.Candidate(target, LlmHealthStore.Phase.RECOVERING);
        assertThat(route.retryAfterMillis()).isZero();
        assertThat(store.candidate(route).phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        store.observe(store.acquire(target, 100), FAILURE);
        store.observe(store.acquire(target, 100), FAILURE);
        clock.set(249);
        assertThat(store.candidate(route).retryAfterMillis()).isOne();
        clock.set(250);
        assertThat(store.candidate(route).retryAfterMillis()).isZero();
        var recovery = store.acquire(target, 1234);
        assertThat(store.candidate(route).retryAfterMillis()).isEqualTo(1234);
        assertThat(store.candidate(route).phase()).isEqualTo(LlmHealthStore.Phase.RECOVERING);
        store.observe(recovery, SUCCESS);
        assertThat(store.candidate(route).retryAfterMillis()).isZero();
        store.retainTargets(List.of());
        assertThat(store.candidate(route).retryAfterMillis()).isZero();
        assertThat(store.candidate(route).phase()).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
    }

    @Test
    void blockedBackgroundWaitsForProbeOrExpiryWithNoHintWhileDueOrInFlight() {
        var checked = target("{\"background_check\":{\"interval_seconds\":5,\"stale_after_seconds\":2}}");
        var route = new LlmHealthStore.Candidate(checked, LlmHealthStore.Phase.HEALTHY);
        store.observeBackground(store.claimBackground(checked), LlmHealthStore.BackgroundOutcome.FAILURE, 500);
        assertThat(store.candidate(route).retryAfterMillis()).isEqualTo(2000);
        clock.set(2000);
        assertThat(store.candidate(route).phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        assertThat(store.candidate(route).retryAfterMillis()).isZero();
        clock.set(5000);
        var mixed = target("{\"cooldown_ms\":10000,\"background_check\":{\"interval_seconds\":5}}");
        var both = new LlmHealthStore.Candidate(mixed, LlmHealthStore.Phase.HEALTHY);
        store.observe(store.acquire(mixed, 100), FAILURE);
        store.observeBackground(store.claimBackground(mixed), LlmHealthStore.BackgroundOutcome.FAILURE, 503);
        assertThat(store.candidate(both).retryAfterMillis()).isEqualTo(10000);
        clock.set(10000);
        assertThat(store.candidate(both).retryAfterMillis()).isZero();
        var probe = store.claimBackground(mixed);
        assertThat(store.candidate(both).retryAfterMillis()).isZero();
        store.observeBackground(probe, LlmHealthStore.BackgroundOutcome.SUCCESS, 200);
        assertThat(store.candidate(both).retryAfterMillis()).isEqualTo(5000);
    }

    private static LlmHealthStore.Target target(String rules) {
        var policy = LlmHealthPolicy.parse(OpenAiChatJson.JSON.readTree(rules), new LlmHealthPolicy(1, 750));
        return new LlmHealthStore.Target("custom", 1, "provider", 1, policy);
    }

    private LlmHealthAttempt dispatch(LlmHealthStore.Target current, boolean pooled) {
        var permit = store.acquire(current, 1000);
        assertThat(permit).isNotNull();
        return new LlmHealthAttempt(store, permit, icu.funkye.clever.routing.RequestAbortSignal.NONE, pooled);
    }

    private static void rejected(LlmHealthAttempt attempt, int status, String... hint) {
        var headers =
                java.net.http.HttpHeaders.of(java.util.Map.of("Retry-After", List.of(hint)), (key, value) -> true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> attempt.execute(() -> {
                    LlmHealthAttempt.dispatched();
                    OpenAiChatAdapter.checkStatus(status, headers);
                    throw new AssertionError();
                }))
                .isInstanceOfAny(OpenAiApi.Failure.class, java.net.http.HttpTimeoutException.class);
    }

    @Test
    void missingContinuationIsNeutralAndUnmonitoredErrorsKeepTheirClientStatus() {
        var current = target("{\"trigger_statuses\":[401,408,503],\"max_retry_after_ms\":2000}");
        var ids = new OpenAiResponses.NativeIds("upstream-id", value -> value);
        for (int status : List.of(404, 410)) {
            var attempt = dispatch(current, false);
            var missing = org.junit.jupiter.api.Assertions.assertThrows(
                    OpenAiApi.Failure.class,
                    () -> attempt.execute(() -> {
                        LlmHealthAttempt.dispatched();
                        ids.checkStatus(status);
                        throw new AssertionError();
                    }));
            assertThat(missing.status).isEqualTo(404);
            assertThat(missing.code).isEqualTo("previous_response_not_found");
            assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        }
        var headers =
                java.net.http.HttpHeaders.of(java.util.Map.of("Retry-After", List.of("120")), (key, value) -> true);
        var rejected = org.junit.jupiter.api.Assertions.assertThrows(
                OpenAiApi.Failure.class, () -> OpenAiChatAdapter.checkStatus(401, headers));
        assertThat(rejected.status).isEqualTo(502);
        assertThat(rejected.code).isEqualTo("upstream_error");
        assertThat(rejected.retryAfterMs).isZero();
        assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
    }

    @Test
    void triggerSelectionIsIndependentOfRetriesAndUsesOnlyOneBoundedHint() {
        var current = target(
                """
                {"trigger_statuses":[401,408,429,599],"trigger_on_timeout":false,"max_retry_after_ms":3000}
                """);
        rejected(dispatch(current, false), 503, "10");
        rejected(dispatch(current, false), 504, "10");
        rejected(dispatch(current, true), 429, "10");
        assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        var delayed = dispatch(current, false);
        rejected(dispatch(current, false), 401, "180");
        delayed.finish(SUCCESS);
        assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.COOLDOWN);
        clock.set(2999);
        assertThat(store.acquire(current, 100)).isNull();
        clock.set(3000);
        var recovering = dispatch(current, false);
        assertThat(store.acquire(current, 100)).isNull();
        rejected(recovering, 429, "1");
        clock.set(3999);
        assertThat(store.acquire(current, 100)).isNull();
        clock.set(4000);
        rejected(dispatch(current, false), 408, "12", "12");
        clock.set(4749);
        assertThat(store.acquire(current, 100)).isNull();
        clock.set(4750);
        rejected(dispatch(current, false), 599, "0");
        clock.set(5500);
        rejected(dispatch(current, false), 429, "999999999999999999999");
        clock.set(8499);
        assertThat(store.acquire(current, 100)).isNull();
        clock.set(8500);
        dispatch(current, false).finish(SUCCESS);
        assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        var none = target("{\"trigger_statuses\":[]}");
        rejected(dispatch(none, false), 429, "2");
        assertThat(store.phase(none)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
        var old = target("{}");
        rejected(dispatch(old, false), 401, "180");
        rejected(dispatch(old, false), 429, "180");
        clock.set(9249);
        assertThat(store.acquire(old, 100)).isNull();
        clock.set(9250);
        assertThat(store.phase(old)).isEqualTo(LlmHealthStore.Phase.RECOVERY_DUE);
    }

    private void dispatchFailure(LlmHealthStore.Target current, boolean sent, Exception failure) {
        var attempt = dispatch(current, false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> attempt.execute(() -> {
                    if (sent) LlmHealthAttempt.dispatched();
                    throw failure;
                }))
                .isSameAs(failure);
    }

    @Test
    void clientAbortDoesNotCountEvenWhenTheProviderIsLate() {
        var current = target("{\"trigger_statuses\":[429],\"max_retry_after_ms\":1000}");
        var abort = new icu.funkye.clever.routing.RequestAbortSignal() {
            public boolean isAborted() {
                return true;
            }

            public java.util.concurrent.CompletionStage<Void> whenAborted() {
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            }
        };
        var attempt = new LlmHealthAttempt(store, store.acquire(current, 1000), abort);
        rejected(attempt, 429, "10");
        attempt.finish(FAILURE);
        assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
    }

    @Test
    void onlyTheFailureWhichTripsTheThresholdSuppliesTheHint() {
        var policy = LlmHealthPolicy.parse(
                OpenAiChatJson.JSON.readTree(
                        "{\"failure_threshold\":2,\"max_retry_after_ms\":1000,\"cooldown_ms\":750}"),
                null);
        var current = new LlmHealthStore.Target("hints", 1, "provider", 1, policy);
        rejected(dispatch(current, false), 503, "180");
        rejected(dispatch(current, false), 503, "invalid");
        clock.set(749);
        assertThat(store.acquire(current, 100)).isNull();
        clock.set(750);
        var recovery = dispatch(current, false);
        assertThat(store.acquire(current, 100)).isNull();
        clock.set(1750);
        rejected(recovery, 503, "999");
        assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.RECOVERY_DUE);
        dispatch(current, false).finish(SUCCESS);
        assertThat(store.phase(current)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
    }

    @Test
    void transportAndTimeoutAreIndependentAndOnlyCountAfterDispatch() {
        var io = new java.io.IOException();
        var timeout = new java.net.http.HttpTimeoutException("test");
        var all = target("{}");
        dispatchFailure(all, false, io);
        dispatchFailure(all, true, new InterruptedException());
        dispatchFailure(all, true, new IllegalArgumentException());
        dispatchFailure(all, true, io);
        assertThat(store.phase(all)).isEqualTo(LlmHealthStore.Phase.COOLDOWN);
        var timed = target("{\"trigger_on_transport\":false}");
        dispatchFailure(timed, true, io);
        dispatchFailure(timed, true, timeout);
        assertThat(store.phase(timed)).isEqualTo(LlmHealthStore.Phase.COOLDOWN);
        var network = target("{\"trigger_on_timeout\":false}");
        dispatchFailure(network, true, timeout);
        dispatchFailure(network, true, new java.net.SocketTimeoutException());
        dispatchFailure(network, true, io);
        assertThat(store.phase(network)).isEqualTo(LlmHealthStore.Phase.COOLDOWN);
    }

    @Test
    void legacyStoresHandleEachObservationOnce() throws Exception {
        var outcomes = new java.util.ArrayList<LlmHealthStore.Outcome>();
        var legacy = new LlmHealthStore() {
            public Permit acquire(Target requested, long millis) {
                return new Permit(requested, 0, null);
            }

            public void observe(Permit permit, Outcome outcome) {
                outcomes.add(outcome);
            }
        };
        var attempt = new LlmHealthAttempt(
                legacy, legacy.acquire(target, 1000), icu.funkye.clever.routing.RequestAbortSignal.NONE);
        rejected(attempt, 503, "3");
        attempt.finish(SUCCESS);
        assertThat(outcomes).containsExactly(FAILURE);
    }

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
    void configuredStalenessExpiresIndependentlyOfProbeCadence() {
        var policy = LlmHealthPolicy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"background_check":{"interval_seconds":5,"stale_after_seconds":7}}
                """),
                null);
        var checked = new LlmHealthStore.Target("age", 1, "provider", 1, policy);
        store.observeBackground(store.claimBackground(checked), LlmHealthStore.BackgroundOutcome.FAILURE, 503);
        clock.set(4_999);
        assertThat(store.claimBackground(checked)).isNull();
        clock.set(5_000);
        store.observeBackground(store.claimBackground(checked), LlmHealthStore.BackgroundOutcome.IGNORED, 429);
        clock.set(11_999);
        assertThat(store.phase(checked)).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
        clock.set(12_000);
        assertThat(store.phase(checked)).isEqualTo(LlmHealthStore.Phase.HEALTHY);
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
