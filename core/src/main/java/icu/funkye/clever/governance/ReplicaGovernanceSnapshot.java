package icu.funkye.clever.governance;

import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.snapshot.BoundedSnapshot;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Background-loaded governance policies and per-process circuit state. */
public final class ReplicaGovernanceSnapshot implements AutoCloseable {
    public record View(
            Set<String> gateways,
            Map<String, GatewayGovernanceStore.HeaderPolicy> headers,
            Map<String, GatewayGovernanceStore.CircuitBreakerPolicy> circuits) {
        public View {
            gateways = Set.copyOf(gateways);
            headers = Map.copyOf(headers);
            circuits = Map.copyOf(circuits);
        }
    }

    private final ReplicaCircuitBreaker breaker = new ReplicaCircuitBreaker();
    private final BoundedSnapshot<View> snapshot;

    public ReplicaGovernanceSnapshot(
            RegistryStore registry,
            GatewayGovernanceStore store,
            Duration refreshInterval,
            Duration maxAge,
            Duration outageMaxAge) {
        java.util.Objects.requireNonNull(registry, "registry");
        java.util.Objects.requireNonNull(store, "store");
        snapshot = new BoundedSnapshot<>(
                () -> {
                    var gateways = new HashSet<String>();
                    var headers = new HashMap<String, GatewayGovernanceStore.HeaderPolicy>();
                    var circuits = new HashMap<String, GatewayGovernanceStore.CircuitBreakerPolicy>();
                    for (var gateway : registry.listGateways()) {
                        String id = gateway.id();
                        gateways.add(id);
                        store.headerPolicy(id).ifPresent(value -> headers.put(id, value));
                        store.circuitBreakerPolicy(id).ifPresent(value -> circuits.put(id, value));
                    }
                    View loaded = new View(gateways, headers, circuits);
                    breaker.reconcile(loaded.circuits());
                    return loaded;
                },
                refreshInterval,
                maxAge,
                View::equals,
                outageMaxAge);
        snapshot.start();
    }

    public View current(String gatewayId) {
        View view = snapshot.get();
        if (!view.gateways().contains(gatewayId)
                || !breaker.matchesPolicy(gatewayId, view.circuits().get(gatewayId))) {
            throw new BoundedSnapshot.SnapshotUnavailableException();
        }
        return view;
    }

    public void check(View expected, String gatewayId) {
        View current = current(gatewayId);
        if (current != expected) throw new BoundedSnapshot.SnapshotUnavailableException();
    }

    public ReplicaCircuitBreaker.Admission acquire(View view, String gatewayId, long now) {
        check(view, gatewayId);
        return breaker.acquireForPolicy(gatewayId, view.circuits().get(gatewayId), now);
    }

    public GatewayGovernanceStore.CircuitSnapshot circuitSnapshot(String gatewayId) {
        current(gatewayId);
        return breaker.snapshot(gatewayId);
    }

    public void reset(String gatewayId, long now) {
        current(gatewayId);
        breaker.reset(gatewayId, now);
    }

    @Override
    public void close() {
        snapshot.close();
    }
}
