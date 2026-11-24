package icu.funkye.clever.governance;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.governance.GatewayGovernanceStore.CircuitBreakerPolicy;
import static icu.funkye.clever.governance.GatewayGovernanceStore.CircuitState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReplicaCircuitBreakerTest {
    private static CircuitBreakerPolicy policy(long version) {
        return new CircuitBreakerPolicy("gateway", true, 2, 3, 1, 2, version, version);
    }

    @Test
    void unconfiguredRequestsAreUnrestrictedAndReplicasAreIndependent() {
        var first = new ReplicaCircuitBreaker();
        var second = new ReplicaCircuitBreaker();
        for (int i = 0; i < 100; i++)
            assertThat(first.acquire("gateway", 1_000).allowed()).isTrue();
        first.reconcile(Map.of("gateway", policy(1)));
        second.reconcile(Map.of("gateway", policy(1)));
        first.acquire("gateway", 1_000).complete(true, false, 1_001);
        first.acquire("gateway", 1_002).complete(true, false, 1_003);
        assertThat(first.acquire("gateway", 1_004).allowed()).isFalse();
        assertThat(second.acquire("gateway", 1_004).allowed()).isTrue();
        assertThat(first.snapshot("gateway").state()).isEqualTo(CircuitState.OPEN);
        assertThat(second.snapshot("gateway").state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    void halfOpenProbesAreBoundedAndSuccessfulProbesCanContinueUntilRecovery() throws Exception {
        var circuit = new ReplicaCircuitBreaker();
        circuit.reconcile(Map.of("gateway", policy(1)));
        circuit.acquire("gateway", 1_000).complete(true, false, 1_001);
        circuit.acquire("gateway", 1_002).complete(true, false, 1_003);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var futures = java.util.stream.IntStream.range(0, 20)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await();
                        return circuit.acquire("gateway", 2_004);
                    }))
                    .toList();
            start.countDown();
            var admissions = new java.util.ArrayList<ReplicaCircuitBreaker.Admission>();
            for (var future : futures) admissions.add(future.get(5, TimeUnit.SECONDS));
            var accepted = admissions.stream()
                    .filter(ReplicaCircuitBreaker.Admission::allowed)
                    .toList();
            assertThat(accepted).hasSize(2);
            accepted.get(0).complete(false, false, 2_005);
            accepted.get(1).complete(true, true, 2_006);
        }
        var next = circuit.acquire("gateway", 2_007);
        assertThat(next.allowed()).isTrue();
        next.complete(true, true, 2_008);
        var last = circuit.acquire("gateway", 2_009);
        assertThat(last.allowed()).isTrue();
        last.complete(true, true, 2_010);
        assertThat(circuit.snapshot("gateway").state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    void resetAndPolicyReplacementIgnoreOldCompletions() {
        var circuit = new ReplicaCircuitBreaker();
        circuit.reconcile(Map.of("gateway", policy(1)));
        var beforeReset = circuit.acquire("gateway", 1_000);
        circuit.reset("gateway", 1_001);
        beforeReset.complete(true, false, 1_002);
        assertThat(circuit.snapshot("gateway").consecutiveFailures()).isZero();
        var beforeChange = circuit.acquire("gateway", 1_003);
        circuit.reconcile(Map.of("gateway", policy(2)));
        beforeChange.complete(true, false, 1_004);
        assertThat(circuit.snapshot("gateway").consecutiveFailures()).isZero();
        circuit.reconcile(Map.of());
        assertThat(circuit.acquire("gateway", 1_005).allowed()).isTrue();
    }

    @Test
    void admissionRejectsChangedPolicyGenerations() {
        var circuit = new ReplicaCircuitBreaker();
        circuit.reconcile(Map.of("gateway", policy(1)));
        assertThat(circuit.acquireForPolicy("gateway", policy(1), 1).allowed()).isTrue();
        circuit.reconcile(Map.of("gateway", policy(2)));
        assertThatThrownBy(() -> circuit.acquireForPolicy("gateway", policy(1), 2))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> circuit.acquireForPolicy("gateway", null, 2))
                .isInstanceOf(IllegalStateException.class);
        circuit.reconcile(Map.of());
        assertThat(circuit.acquireForPolicy("gateway", null, 3).allowed()).isTrue();
        assertThatThrownBy(() -> circuit.acquireForPolicy("gateway", policy(2), 3))
                .isInstanceOf(IllegalStateException.class);
    }
}
