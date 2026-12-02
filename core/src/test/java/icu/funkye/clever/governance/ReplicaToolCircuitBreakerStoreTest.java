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
