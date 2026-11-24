package icu.funkye.clever.governance;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Per-process Tool breaker. Immutable states retain exact millisecond rolling-window counts. */
public final class ReplicaToolCircuitBreakerStore implements ToolCircuitBreakerStore, AutoCloseable {
    private static final long IDLE_GRACE_MILLIS = 120_000;
    private final ConcurrentHashMap<String, AtomicReference<Value>> scopes = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final java.util.concurrent.ScheduledExecutorService cleaner =
            Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                    .daemon(true)
                    .name("clever-tool-circuit-cleanup")
                    .unstarted(task));

    public ReplicaToolCircuitBreakerStore() {
        cleaner.scheduleWithFixedDelay(() -> cleanup(System.currentTimeMillis()), 60, 60, TimeUnit.SECONDS);
    }

    private record Value(
            State state,
            int consecutive,
            long openUntil,
            long probeAt,
            long lastSeen,
            long retentionMillis,
            RollingWindow events,
            boolean retired) {
        static Value initial(long now, Policy policy) {
            return new Value(State.CLOSED, 0, 0, 0, now, retention(policy), RollingWindow.empty(), false);
        }
    }

    @Override
    public Permit acquire(String scope, Policy policy, long now) {
        scope = scope(scope);
        Objects.requireNonNull(policy, "policy");
        for (; ; ) {
            AtomicReference<Value> ref = entry(scope, policy, now);
            Value old = ref.get();
            if (old.retired()) continue;
            State state = old.state();
            long until = old.openUntil();
            long probe = old.probeAt();
            boolean allowed = true;
            long retry = 0;
            long cooldown = policy.cooldownSeconds() * 1_000L;
            if (state == State.OPEN) {
                if (now < until) {
                    allowed = false;
                    retry = until;
                } else {
                    state = State.HALF_OPEN;
                    until = 0;
                    probe = now;
                }
            } else if (state == State.HALF_OPEN) {
                allowed = false;
                if (probe > 0 && now - probe <= cooldown) retry = now + 1_000L;
                else {
                    state = State.OPEN;
                    until = now + cooldown;
                    retry = until;
                    probe = 0;
                }
            }
            Value next = new Value(
                    state,
                    old.consecutive(),
                    until,
                    probe,
                    Math.max(old.lastSeen(), now),
                    retention(policy),
                    old.events(),
                    false);
            if (ref.compareAndSet(old, next)) return new Permit(allowed, state, retry);
        }
    }

    @Override
    public Snapshot record(String scope, Policy policy, long now, boolean success) {
        scope = scope(scope);
        Objects.requireNonNull(policy, "policy");
        for (; ; ) {
            AtomicReference<Value> ref = entry(scope, policy, now);
            Value old = ref.get();
            if (old.retired()) continue;
            RollingWindow events = old.events()
                    .retainFrom(now - policy.windowSeconds() * 1_000L)
                    .add(now, success);
            int consecutive =
                    success ? 0 : old.consecutive() == Integer.MAX_VALUE ? Integer.MAX_VALUE : old.consecutive() + 1;
            State state = old.state();
            long until = old.openUntil();
            long probe = old.probeAt();
            long cooldown = policy.cooldownSeconds() * 1_000L;
            if (state == State.HALF_OPEN) {
                state = success ? State.CLOSED : State.OPEN;
                until = success ? 0 : now + cooldown;
                probe = 0;
            } else if (state == State.CLOSED) {
                double rate = (double) events.failures() / events.size();
                if ((!success && consecutive >= policy.consecutiveFailureThreshold())
                        || (events.size() >= policy.minCalls() && rate >= policy.errorRateThreshold())) {
                    state = State.OPEN;
                    until = now + cooldown;
                    probe = 0;
                }
            }
            Value next = new Value(
                    state, consecutive, until, probe, Math.max(old.lastSeen(), now), retention(policy), events, false);
            Snapshot result = snapshot(next);
            if (ref.compareAndSet(old, next)) return result;
        }
    }

    @Override
    public Snapshot snapshot(String scope, Policy policy, long now) {
        scope = scope(scope);
        Objects.requireNonNull(policy, "policy");
        for (; ; ) {
            AtomicReference<Value> ref = entry(scope, policy, now);
            Value old = ref.get();
            if (old.retired()) continue;
            Value next = new Value(
                    old.state(),
                    old.consecutive(),
                    old.openUntil(),
                    old.probeAt(),
                    Math.max(old.lastSeen(), now),
                    retention(policy),
                    old.events().retainFrom(now - policy.windowSeconds() * 1_000L),
                    false);
            Snapshot result = snapshot(next);
            if (ref.compareAndSet(old, next)) return result;
        }
    }

    private AtomicReference<Value> entry(String scope, Policy policy, long now) {
        if (closed.get()) throw new IllegalStateException("Tool circuit breaker is closed");
        for (; ; ) {
            AtomicReference<Value> existing = scopes.get(scope);
            if (existing == null) {
                var created = new AtomicReference<>(Value.initial(now, policy));
                existing = scopes.putIfAbsent(scope, created);
                if (existing == null) return created;
            }
            if (!existing.get().retired()) return existing;
            scopes.remove(scope, existing);
        }
    }

    void cleanup(long now) {
        scopes.forEach((scope, ref) -> {
            Value old = ref.get();
            if (old.retired() || now - old.lastSeen() <= old.retentionMillis()) return;
            if (old.state() != State.CLOSED) {
                if (old.events().size() != 0) {
                    ref.compareAndSet(
                            old,
                            new Value(
                                    old.state(),
                                    old.consecutive(),
                                    old.openUntil(),
                                    old.probeAt(),
                                    old.lastSeen(),
                                    old.retentionMillis(),
                                    RollingWindow.empty(),
                                    false));
                }
                return;
            }
            Value retired = new Value(
                    old.state(),
                    old.consecutive(),
                    old.openUntil(),
                    old.probeAt(),
                    old.lastSeen(),
                    old.retentionMillis(),
                    RollingWindow.empty(),
                    true);
            if (ref.compareAndSet(old, retired)) scopes.remove(scope, ref);
        });
    }

    private static long retention(Policy policy) {
        return Math.max(IDLE_GRACE_MILLIS, (policy.windowSeconds() + (long) policy.cooldownSeconds()) * 1_000L);
    }

    private static String scope(String value) {
        if (value == null || value.isBlank() || value.length() > 64)
            throw new IllegalArgumentException("scope key is invalid");
        return value.trim();
    }

    private static Snapshot snapshot(Value value) {
        return new Snapshot(
                value.state(),
                Math.toIntExact(value.events().size()),
                Math.toIntExact(value.events().failures()),
                value.consecutive(),
                value.openUntil(),
                value.probeAt());
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            cleaner.shutdownNow();
            scopes.clear();
        }
    }
}
