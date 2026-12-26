package icu.funkye.clever.governance;

import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcToolCircuitBreakerStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ReplicaToolCircuitBreakerStoreTest {
    @Test
    void exactRollingWindowMatchesJdbcAcrossTransitionsAndExpiry() throws Exception {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:tool-replica-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
        var jdbc = new JdbcToolCircuitBreakerStore(database);
        try (var local = new ReplicaToolCircuitBreakerStore()) {
            var policy = new ToolCircuitBreakerStore.Policy(0.4, 2, 7, 4, 1);
            var random = new Random(82937);
            long now = 100_000;
            for (int i = 0; i < 500; i++) {
                now += random.nextInt(25);
                String key = "scope-" + (i % 3);
                assertThat(local.acquire(key, policy, now)).isEqualTo(jdbc.acquire(key, policy, now));
                boolean success = random.nextInt(4) != 0;
                assertThat(local.record(key, policy, now, success)).isEqualTo(jdbc.record(key, policy, now, success));
                assertThat(local.snapshot(key, policy, now)).isEqualTo(jdbc.snapshot(key, policy, now));
            }
            for (int i = 0; i < 3; i++) {
                String key = "scope-" + i;
                assertThat(local.snapshot(key, policy, now + 10_000))
                        .isEqualTo(jdbc.snapshot(key, policy, now + 10_000));
            }
        }
    }

    @Test
    void lateFailureExpiresAtItsOwnWindowBoundary() {
        try (var circuit = new ReplicaToolCircuitBreakerStore()) {
            var policy = new ToolCircuitBreakerStore.Policy(1, 1, 10, 10, 1);
            circuit.record("scope", policy, 3_000, true);
            circuit.record("scope", policy, 2_000, false);

            var atCutoff = circuit.snapshot("scope", policy, 3_000);
            assertThat(atCutoff.callsInWindow()).isEqualTo(2);
            assertThat(atCutoff.failuresInWindow()).isOne();

            var afterCutoff = circuit.snapshot("scope", policy, 3_001);
            assertThat(afterCutoff.callsInWindow()).isOne();
            assertThat(afterCutoff.failuresInWindow()).isZero();
            assertThat(circuit.snapshot("scope", policy, 4_001).callsInWindow()).isZero();
        }
    }

    @Test
    void onlyOneHalfOpenProbePerReplicaAndOtherReplicaIsIndependent() throws Exception {
        try (var first = new ReplicaToolCircuitBreakerStore();
                var second = new ReplicaToolCircuitBreakerStore()) {
            var policy = new ToolCircuitBreakerStore.Policy(1, 60, 100, 1, 1);
            first.record("scope", policy, 1_000, false);
            assertThat(first.acquire("scope", policy, 1_001).allowed()).isFalse();
            assertThat(second.acquire("scope", policy, 1_001).allowed()).isTrue();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var start = new CountDownLatch(1);
                var futures = java.util.stream.IntStream.range(0, 32)
                        .mapToObj(i -> executor.submit(() -> {
                            start.await();
                            return first.acquire("scope", policy, 2_001);
                        }))
                        .toList();
                start.countDown();
                int allowed = 0;
                for (var future : futures) if (future.get(5, TimeUnit.SECONDS).allowed()) allowed++;
                assertThat(allowed).isEqualTo(1);
            }
            first.record("scope", policy, 2_002, true);
            assertThat(first.acquire("scope", policy, 2_003).allowed()).isTrue();
        }
    }

    @Test
    void everyConcurrentCooldownAllowsExactlyOneProbeAndPublishesItsOutcome() throws Exception {
        int clients = 6;
        try (var circuit = new ReplicaToolCircuitBreakerStore();
                var workers = Executors.newFixedThreadPool(clients)) {
            var policy = new ToolCircuitBreakerStore.Policy(1, 60, 100, 1, 1);
            var opened = circuit.record("service", policy, 1_000, false);
            for (int cycle = 0; cycle < 12; cycle++) {
                long now = opened.openUntilEpochMillis();
                assertThat(opened.state()).isEqualTo(ToolCircuitBreakerStore.State.OPEN);
                assertThat(circuit.acquire("service", policy, now - 1).allowed())
                        .isFalse();
                var start = new java.util.concurrent.CyclicBarrier(clients);
                var results = java.util.stream.IntStream.range(0, clients)
                        .mapToObj(i -> workers.submit(() -> {
                            start.await(5, TimeUnit.SECONDS);
                            int granted = 0;
                            // Contending clients must observe the winning probe on every retry.
                            for (int retry = 0; retry < 128; retry++) {
                                var permit = circuit.acquire("service", policy, now);
                                assertThat(permit.state()).isEqualTo(ToolCircuitBreakerStore.State.HALF_OPEN);
                                if (permit.allowed()) {
                                    assertThat(retry).isZero();
                                    assertThat(permit.retryAtEpochMillis()).isZero();
                                    granted++;
                                } else {
                                    assertThat(permit.retryAtEpochMillis()).isEqualTo(now + 1_000);
                                }
                            }
                            return granted;
                        }))
                        .toList();
                int total = 0;
                for (var result : results) total += result.get(10, TimeUnit.SECONDS);
                assertThat(total).isOne();
                var probing = circuit.snapshot("service", policy, now);
                assertThat(probing.probeStartedAtEpochMillis()).isEqualTo(now);
                assertThat(probing.callsInWindow()).isEqualTo(cycle + 1);
                opened = circuit.record("service", policy, now + 1, false);
                assertThat(opened.openUntilEpochMillis()).isEqualTo(now + 1_001);
                assertThat(opened.probeStartedAtEpochMillis()).isZero();
            }
            long last = opened.openUntilEpochMillis();
            assertThat(circuit.acquire("service", policy, last).allowed()).isTrue();
            var recovered = circuit.record("service", policy, last + 1, true);
            assertThat(recovered.state()).isEqualTo(ToolCircuitBreakerStore.State.CLOSED);
            assertThat(recovered.consecutiveFailures()).isZero();
            assertThat(circuit.acquire("service", policy, last + 2).allowed()).isTrue();
        }
    }

    @Test
    void idleCleanupReleasesEventsWithoutForgettingOpenCircuit() {
        try (var circuit = new ReplicaToolCircuitBreakerStore()) {
            var policy = new ToolCircuitBreakerStore.Policy(1, 1, 100, 1, 1);
            circuit.record("open", policy, 1_000, false);
            circuit.record("closed", policy, 1_000, true);
            circuit.cleanup(200_000);
            var open = circuit.snapshot("open", policy, 200_000);
            assertThat(open.state()).isEqualTo(ToolCircuitBreakerStore.State.OPEN);
            assertThat(open.callsInWindow()).isZero();
            assertThat(circuit.snapshot("closed", policy, 200_000).callsInWindow())
                    .isZero();
            assertThat(circuit.acquire("open", policy, 200_001).state())
                    .isEqualTo(ToolCircuitBreakerStore.State.HALF_OPEN);
        }
    }

    @Test
    void concurrentCompletionsRetainEveryRollingWindowEvent() throws Exception {
        try (var circuit = new ReplicaToolCircuitBreakerStore();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var policy = new ToolCircuitBreakerStore.Policy(1, 60, 10_000, 10_000, 1);
            var start = new CountDownLatch(1);
            var futures = java.util.stream.IntStream.range(0, 500)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        circuit.record("scope", policy, 1_000 + i % 5, (i & 1) == 0);
                        return null;
                    }))
                    .toList();
            start.countDown();
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
            var snapshot = circuit.snapshot("scope", policy, 1_005);
            assertThat(snapshot.callsInWindow()).isEqualTo(500);
            assertThat(snapshot.failuresInWindow()).isEqualTo(250);
        }
    }
}
