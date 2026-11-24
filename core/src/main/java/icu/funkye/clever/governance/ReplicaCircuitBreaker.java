package icu.funkye.clever.governance;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.governance.GatewayGovernanceStore.CircuitBreakerPolicy;
import static icu.funkye.clever.governance.GatewayGovernanceStore.CircuitSnapshot;
import static icu.funkye.clever.governance.GatewayGovernanceStore.CircuitState;

/** Per-replica circuit state. Policy snapshots are published separately from request admission. */
public final class ReplicaCircuitBreaker {
    private record State(
            CircuitState state,
            int failures,
            int successes,
            int probes,
            long openUntil,
            long updatedAt,
            long generation) {
        static State closed(long now, long generation) {
            return new State(CircuitState.CLOSED, 0, 0, 0, 0, now, generation);
        }
    }

    private static final class Entry {
        final CircuitBreakerPolicy policy;
        final AtomicReference<State> state = new AtomicReference<>(State.closed(0, 0));

        Entry(CircuitBreakerPolicy policy) {
            this.policy = policy;
        }
    }

    /** One admission, settled at most once; a configuration change invalidates old admissions. */
    public final class Admission {
        private final String gatewayId;
        private final Entry entry;
        private final long generation;
        private final boolean probe;
        private final boolean allowed;
        private final CircuitState state;
        private final long retryAt;
        private final AtomicBoolean completed = new AtomicBoolean();

        private Admission(
                String gatewayId,
                Entry entry,
                long generation,
                boolean probe,
                boolean allowed,
                CircuitState state,
                long retryAt) {
            this.gatewayId = gatewayId;
            this.entry = entry;
            this.generation = generation;
            this.probe = probe;
            this.allowed = allowed;
            this.state = state;
            this.retryAt = retryAt;
        }

        public boolean allowed() {
            return allowed;
        }

        public CircuitState state() {
            return state;
        }

        public long retryAtEpochMillis() {
            return retryAt;
        }

        public void complete(boolean dispatched, boolean success, long now) {
            if (!allowed || entry == null || !completed.compareAndSet(false, true)) return;
            settle(this, dispatched, success, now);
        }
    }

    private final AtomicReference<Map<String, Entry>> entries = new AtomicReference<>(Map.of());

    /** Called by the background policy loader; unchanged policies retain their local state. */
    public void reconcile(Map<String, CircuitBreakerPolicy> policies) {
        Objects.requireNonNull(policies, "policies");
        for (; ; ) {
            Map<String, Entry> previous = entries.get();
            var next = new HashMap<String, Entry>();
            policies.forEach((id, policy) -> {
                if (!id.equals(policy.gatewayId())) throw new IllegalArgumentException("circuit policy key mismatch");
                Entry old = previous.get(id);
                next.put(id, old != null && old.policy.equals(policy) ? old : new Entry(policy));
            });
            if (entries.compareAndSet(previous, Map.copyOf(next))) return;
        }
    }

    public Admission acquire(String gatewayId, long now) {
        return acquire(gatewayId, null, now, false);
    }

    /** Rejects a policy generation that is not the one published with the request snapshot. */
    public Admission acquireForPolicy(String gatewayId, CircuitBreakerPolicy expected, long now) {
        return acquire(gatewayId, expected, now, true);
    }

    public boolean matchesPolicy(String gatewayId, CircuitBreakerPolicy expected) {
        Entry actual = entries.get().get(gatewayId);
        return expected == null ? actual == null : actual != null && actual.policy.equals(expected);
    }

    private Admission acquire(String gatewayId, CircuitBreakerPolicy expected, long now, boolean checkPolicy) {
        Objects.requireNonNull(gatewayId, "gatewayId");
        for (; ; ) {
            Entry entry = entries.get().get(gatewayId);
            if (checkPolicy && (expected == null ? entry != null : entry == null || !entry.policy.equals(expected))) {
                throw new IllegalStateException("Circuit policy generation changed");
            }
            if (entry == null || !entry.policy.enabled())
                return new Admission(gatewayId, null, 0, false, true, CircuitState.CLOSED, 0);
            State current = entry.state.get();
            State next = current;
            boolean probe = false;
            boolean allowed = true;
            long retryAt = 0;
            if (current.state == CircuitState.OPEN) {
                if (now < current.openUntil) {
                    allowed = false;
                    retryAt = current.openUntil;
                } else {
                    next = new State(CircuitState.HALF_OPEN, 0, 0, 1, 0, now, current.generation + 1);
                    probe = true;
                }
            } else if (current.state == CircuitState.HALF_OPEN) {
                if (current.probes >= entry.policy.halfOpenMaxProbes()) allowed = false;
                else {
                    next = new State(
                            CircuitState.HALF_OPEN,
                            current.failures,
                            current.successes,
                            current.probes + 1,
                            0,
                            now,
                            current.generation);
                    probe = true;
                }
            }
            if (next != current && !entry.state.compareAndSet(current, next)) continue;
            if (entries.get().get(gatewayId) != entry) continue;
            return new Admission(gatewayId, entry, next.generation, probe, allowed, next.state, retryAt);
        }
    }

    private void settle(Admission admission, boolean dispatched, boolean success, long now) {
        Entry entry = admission.entry;
        for (; ; ) {
            if (entries.get().get(admission.gatewayId) != entry) return;
            State current = entry.state.get();
            if (current.generation != admission.generation) return;
            State next;
            if (!dispatched) {
                if (!admission.probe || current.state != CircuitState.HALF_OPEN) return;
                next = new State(
                        current.state,
                        current.failures,
                        current.successes,
                        Math.max(0, current.probes - 1),
                        0,
                        now,
                        current.generation);
            } else if (!success) {
                int failures = current.failures + 1;
                if (current.state == CircuitState.HALF_OPEN || failures >= entry.policy.failureThreshold()) {
                    long until = now + entry.policy.openSeconds() * 1_000L;
                    next = new State(CircuitState.OPEN, failures, 0, 0, until, now, current.generation + 1);
                } else {
                    next = new State(CircuitState.CLOSED, failures, 0, 0, 0, now, current.generation);
                }
            } else if (current.state == CircuitState.HALF_OPEN && admission.probe) {
                int successes = current.successes + 1;
                next = successes >= entry.policy.successThreshold()
                        ? State.closed(now, current.generation + 1)
                        : new State(
                                CircuitState.HALF_OPEN,
                                0,
                                successes,
                                Math.max(0, current.probes - 1),
                                0,
                                now,
                                current.generation);
            } else if (current.state == CircuitState.CLOSED) {
                next = State.closed(now, current.generation);
            } else return;
            if (entry.state.compareAndSet(current, next)) return;
        }
    }

    public CircuitSnapshot snapshot(String gatewayId) {
        Entry entry = entries.get().get(gatewayId);
        State state = entry == null ? State.closed(0, 0) : entry.state.get();
        return new CircuitSnapshot(
                gatewayId,
                state.state,
                state.failures,
                state.successes,
                state.probes,
                state.openUntil,
                state.updatedAt);
    }

    public void reset(String gatewayId, long now) {
        Entry entry = entries.get().get(gatewayId);
        if (entry != null) entry.state.updateAndGet(state -> State.closed(now, state.generation + 1));
    }
}
