package icu.funkye.clever.governance;

import icu.funkye.clever.governance.GatewayGovernanceStore.CircuitBreakerPolicy;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayGovernanceStore;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReplicaGovernanceScopeTest {
    @Test
    void equalPolicyFromAnotherReplicaCannotConsumeTheLocalProbe() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:governance-generation-" + UUID.randomUUID());
        try (var keep = ds.getConnection()) {
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
            var registry = new JdbcRegistryStore(ds, SecretCipher.fromBase64(Optional.empty()));
            var store = new JdbcGatewayGovernanceStore(ds);
            String id = UUID.randomUUID().toString();
            registry.createGateway(new GatewayRecord(
                    id,
                    id,
                    "http://127.0.0.1:1/mcp",
                    "streamable-http",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0));
            store.saveCircuitBreakerPolicy(new CircuitBreakerPolicy(id, true, 1, 1, 1, 1, 0, 0), null);
            var refresh = Duration.ofSeconds(10);
            var limit = Duration.ofMinutes(1);
            try (var first = new ReplicaGovernanceSnapshot(registry, store, refresh, limit, limit);
                    var second = new ReplicaGovernanceSnapshot(registry, store, refresh, limit, limit)) {
                var here = awaitView(first, id);
                var other = awaitView(second, id);
                assertThat(other).isEqualTo(here).isNotSameAs(here);
                first.acquire(here, id, 1000).complete(true, false, 1001);
                assertThat(first.acquire(here, id, 1100).allowed()).isFalse();
                assertThat(second.acquire(other, id, 1100).allowed()).isTrue();
                assertThatThrownBy(() -> first.acquire(other, id, 2002))
                        .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                var probe = first.acquire(here, id, 2002);
                assertThat(probe.allowed()).isTrue();
                assertThat(first.acquire(here, id, 2002).allowed()).isFalse();
                probe.complete(true, true, 2003);
                assertThat(first.acquire(here, id, 2004).allowed()).isTrue();
            }
        }
    }

    private static ReplicaGovernanceSnapshot.View awaitView(ReplicaGovernanceSnapshot snapshot, String id)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (; ; ) {
            try {
                return snapshot.current(id);
            } catch (BoundedSnapshot.SnapshotUnavailableException loading) {
                if (System.nanoTime() >= deadline) throw loading;
                Thread.sleep(10);
            }
        }
    }

    @Test
    @Timeout(25)
    void coldToolScopesPreserveAllConcurrentCallsAndGatewayProbeLimits() throws Exception {
        int threads = 8;
        int rounds = 256;
        int burst = 64;
        int probeLimit = threads * burst / 2 - 1;
        var breaker = new ReplicaCircuitBreaker();
        var policies = new java.util.HashMap<String, CircuitBreakerPolicy>();
        for (int i = 0; i < rounds; i++) {
            String key = "gateway-" + i;
            policies.put(key, new CircuitBreakerPolicy(key, true, 1, 1, 1, i % 2 == 0 ? 2 : probeLimit, 1, 1));
        }
        breaker.reconcile(policies);
        policies.keySet().forEach(key -> breaker.acquire(key, 1000).complete(true, false, 1001));
        var permits = new AtomicIntegerArray(rounds);
        var phase = new CyclicBarrier(threads);
        var calls = new ToolCircuitBreakerStore.Policy(1.0, 30, threads, threads, 5);
        try (var tools = new ReplicaToolCircuitBreakerStore();
                var pool = Executors.newFixedThreadPool(threads)) {
            var jobs = new ArrayList<Future<?>>();
            for (int thread = 0; thread < threads; thread++) {
                boolean success = thread % 2 == 0;
                jobs.add(pool.submit(() -> {
                    for (int i = 0; i < rounds; i++) {
                        String key = "gateway-" + i;
                        phase.await(3, TimeUnit.SECONDS);
                        if (!tools.acquire(key, calls, 2002).allowed()) throw new AssertionError("unexpected refusal");
                        tools.record(key, calls, 2003, success);
                        // Exercise both the usual two-probe limit and bursts where no single caller can fill the pool.
                        phase.await(3, TimeUnit.SECONDS);
                        int granted = 0;
                        for (int attempt = 0; attempt < burst; attempt++) {
                            if (breaker.acquire(key, 2002).allowed()) granted++;
                        }
                        permits.addAndGet(i, granted);
                    }
                    return true;
                }));
            }
            for (var job : jobs) job.get(10, TimeUnit.SECONDS);
            for (int i = 0; i < rounds; i++) {
                assertThat(permits.get(i)).isEqualTo(i % 2 == 0 ? 2 : probeLimit);
                assertThat(breaker.acquire("gateway-" + i, 2005).allowed()).isFalse();
                var view = tools.snapshot("gateway-" + i, calls, 2004);
                assertThat(view.callsInWindow()).isEqualTo(threads);
                assertThat(view.failuresInWindow()).isEqualTo(threads / 2);
                assertThat(view.state()).isEqualTo(ToolCircuitBreakerStore.State.CLOSED);
            }
        }
    }
}
