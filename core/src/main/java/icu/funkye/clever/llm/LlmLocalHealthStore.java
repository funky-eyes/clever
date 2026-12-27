package icu.funkye.clever.llm;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Node-local target health. Recovery and probe leases coordinate within this process only; this
 * store neither coordinates other replicas nor survives restart. Reconcile targets after publishing
 * a routing snapshot so deleted or superseded revisions do not retain local state.
 */
public final class LlmLocalHealthStore implements LlmHealthStore {
    private final Map<Target, State> states = new HashMap<>();
    private final LongSupplier now;
    private Set<Target> allowed;
    private long sequence;

    public LlmLocalHealthStore() {
        this(monotonicClock());
    }

    LlmLocalHealthStore(LongSupplier now) {
        this.now = Objects.requireNonNull(now);
    }

    /** Keep only targets in the current authoritative routing snapshot. */
    public synchronized void retainTargets(Collection<Target> targets) {
        allowed = Set.copyOf(targets);
        states.keySet().retainAll(allowed);
    }

    /** Discard observations for an otherwise unchanged target after a credential or endpoint change. */
    public synchronized void reset(Target target) {
        states.remove(target);
    }

    /** Report a current local phase without persisting or acquiring a recovery lease. */
    public synchronized Phase phase(Target target) {
        if (allowed != null && !allowed.contains(target)) return Phase.UNHEALTHY;
        return observedPhase(target);
    }

    /** Management reports default health when no caller has observed this configured target. */
    public synchronized Phase managementPhase(Target target) {
        return observedPhase(target);
    }

    private Phase observedPhase(Target target) {
        var state = states.get(target);
        if (state == null) return Phase.HEALTHY;
        return phase(state, now.getAsLong());
    }

    private static Phase phase(State state, long time) {
        return state.unhealthyUntil > time
                ? Phase.UNHEALTHY
                : Phase.from(time, state.cooldownUntil, state.recoveryUntil);
    }

    /** Read the phase and duration together. Never inherit database timers in snapshot mode. */
    synchronized Candidate candidate(Candidate route) {
        var target = route.target();
        if (allowed != null && !allowed.contains(target))
            return new Candidate(target, Phase.UNHEALTHY, route.background());
        var state = states.get(target);
        if (state == null) return new Candidate(target, Phase.HEALTHY, route.background());
        long time = now.getAsLong();
        long remaining = Candidate.retryAfter(
                time, state.cooldownUntil, state.recoveryUntil, state.unhealthyUntil, state.probeDue, state.probeUntil);
        return new Candidate(target, phase(state, time), route.background(), remaining);
    }

    public synchronized BackgroundStatus background(Target target) {
        var state = states.get(target);
        return state == null ? null : state.background;
    }

    @Override
    public synchronized Permit acquire(Target target, long leaseMillis) {
        Objects.requireNonNull(target);
        if (leaseMillis <= 0) throw new IllegalArgumentException("leaseMillis must be positive");
        if (allowed != null && !allowed.contains(target)) return null;
        long time = now.getAsLong();
        var state = states.computeIfAbsent(target, ignored -> new State(++sequence));
        if (state.unhealthyUntil > time || state.cooldownUntil > time || state.recoveryUntil > time) return null;
        if (state.cooldownUntil == 0) return new Permit(target, state.generation, null);
        state.recoveryId = UUID.randomUUID().toString();
        state.recoveryUntil = add(time, leaseMillis);
        return new Permit(target, state.generation, state.recoveryId);
    }

    @Override
    public void observe(Permit permit, Outcome outcome) {
        observe(permit, outcome, 0);
    }

    @Override
    public synchronized void observe(Permit permit, Outcome outcome, long retryAfterMs) {
        Objects.requireNonNull(permit);
        Objects.requireNonNull(outcome);
        var state = states.get(permit.target());
        if (state == null
                || state.generation != permit.generation()
                || !Objects.equals(state.recoveryId, permit.recoveryId())) return;
        long time = now.getAsLong();
        if (permit.recoveryId() == null && state.cooldownUntil != 0
                || permit.recoveryId() != null && state.recoveryUntil <= time) return;
        switch (outcome) {
            case SUCCESS -> {
                state.failures = 0;
                state.cooldownUntil = 0;
                state.recoveryId = null;
                state.recoveryUntil = 0;
            }
            case NEUTRAL -> {
                state.recoveryId = null;
                state.recoveryUntil = 0;
            }
            case FAILURE -> {
                if (permit.recoveryId() != null
                        || ++state.failures >= permit.target().policy().failureThreshold()) {
                    state.generation = ++sequence;
                    state.failures = 0;
                    state.cooldownUntil = add(time, permit.target().policy().cooldownMillis(retryAfterMs));
                    state.recoveryId = null;
                    state.recoveryUntil = 0;
                }
            }
        }
    }

    @Override
    public synchronized BackgroundPermit claimBackground(Target target) {
        if (allowed != null && !allowed.contains(target)) return null;
        var settings = target.policy().background();
        if (settings == null) return null;
        long time = now.getAsLong();
        var state = states.computeIfAbsent(target, ignored -> new State(++sequence));
        if (state.probeUntil > time || state.probeDue > time) return null;
        state.probeId = UUID.randomUUID().toString();
        state.probeUntil = add(time, 1_000L * (settings.timeoutSeconds() + 10));
        state.probeDue = add(time, 1_000L * settings.intervalSeconds());
        return new BackgroundPermit(target, state.probeId);
    }

    @Override
    public synchronized boolean backgroundLeaseCurrent(BackgroundPermit permit) {
        var state = states.get(permit.target());
        return state != null
                && Objects.equals(state.probeId, permit.leaseId())
                && state.probeUntil
                        > add(
                                now.getAsLong(),
                                1_000L * permit.target().policy().background().timeoutSeconds());
    }

    @Override
    public synchronized void observeBackground(BackgroundPermit permit, BackgroundOutcome outcome, Integer status) {
        Objects.requireNonNull(permit);
        Objects.requireNonNull(outcome);
        var state = states.get(permit.target());
        if (state == null || !Objects.equals(state.probeId, permit.leaseId())) return;
        long time = now.getAsLong();
        if (outcome != BackgroundOutcome.SKIPPED && state.probeUntil > time) {
            state.background = new BackgroundStatus(status, System.currentTimeMillis());
            boolean unhealthy = outcome == BackgroundOutcome.FAILURE
                    || outcome == BackgroundOutcome.IGNORED && state.unhealthyUntil > time;
            state.unhealthyUntil =
                    unhealthy ? add(time, permit.target().policy().background().staleAfterMillis()) : 0;
        }
        state.probeId = null;
        state.probeUntil = 0;
    }

    private static long add(long time, long delay) {
        return time > Long.MAX_VALUE - delay ? Long.MAX_VALUE : time + delay;
    }

    private static LongSupplier monotonicClock() {
        long start = System.nanoTime();
        return () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static final class State {
        private long generation;
        private int failures;
        private long cooldownUntil;
        private String recoveryId;
        private long recoveryUntil;
        private long unhealthyUntil;
        private long probeDue;
        private String probeId;
        private long probeUntil;
        private BackgroundStatus background;

        private State(long generation) {
            this.generation = generation;
        }
    }
}
