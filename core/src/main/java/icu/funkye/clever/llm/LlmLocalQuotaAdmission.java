package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.snapshot.BoundedSnapshot;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.LongSupplier;

/** Per-process quota accounting. No database operation runs on the request thread. */
final class LlmLocalQuotaAdmission {
    private static final long MINUTE = 60_000, DAY = 86_400_000;
    private static final int MAX_ACTIVE = 8192;
    private static final int MAX_COUNTERS = 65_536;
    private final Map<JdbcLlmQuotaSnapshot.Key, State> states = new HashMap<>();
    private final Map<String, PolicyRates> rates = new HashMap<>();
    private int rateCounters;
    private long lastSweep;
    private final Map<LlmUsageStore.Key, Active> active = new HashMap<>();
    private final TreeSet<Active> deadlines = new TreeSet<>(Comparator.comparingLong(Active::expires)
            .thenComparing(a -> a.key().requestId())
            .thenComparingInt(a -> a.key().attempt()));

    private final boolean deferExpiry;

    LlmLocalQuotaAdmission() {
        this(false);
    }

    LlmLocalQuotaAdmission(boolean deferExpiry) {
        this.deferExpiry = deferExpiry;
    }

    private static final class State {
        final LlmQuotaStore.Scope scope;
        int inFlight;
        long minute, day, requests;
        BigDecimal minuteTokens, dayTokens;

        State(LlmQuotaStore.Scope scope, JdbcLlmQuotaSnapshot.Window value) {
            this.scope = scope;
            minute = value.minute();
            day = value.day();
            requests = value.requests();
            minuteTokens = value.minuteTokens();
            dayTokens = value.dayTokens();
        }

        void reserve(boolean metered) {
            inFlight++;
            requests++;
            if (metered) {
                minuteTokens = minuteTokens.add(BigDecimal.ONE);
                dayTokens = dayTokens.add(BigDecimal.ONE);
            }
        }

        void align(long now) {
            // A backwards clock or a future snapshot must never rewind either counter.
            long nextMinute = now / MINUTE;
            long nextDay = now / DAY;
            if (nextMinute < minute || nextDay < day) throw new BoundedSnapshot.SnapshotUnavailableException();
            if (minute != nextMinute) {
                minute = nextMinute;
                requests = 0;
                minuteTokens = BigDecimal.ZERO;
            }
            if (day != nextDay) {
                day = nextDay;
                dayTokens = BigDecimal.ZERO;
            }
        }
    }

    private record Active(
            LlmUsageStore.Key key,
            List<State> limits,
            List<RateState> rates,
            long started,
            long expires,
            boolean metered) {}

    /** Completion, cancellation and expiry release concurrency exactly once. Only cancellation refunds requests. */
    private Active release(LlmUsageStore.Key key) {
        var attempt = active.remove(key);
        if (attempt != null) {
            deadlines.remove(attempt);
            var limits = attempt.limits();
            for (int i = 0; i < limits.size(); i++) limits.get(i).inFlight--;
        }
        return attempt;
    }

    private void expire(long now) {
        while (!deadlines.isEmpty()) {
            var first = deadlines.first();
            if (first.expires() > now) return;
            release(first.key());
        }
    }

    /** All buckets of one policy share a window. Replacing this object detaches in-flight reservations. */
    private static final class PolicyRates {
        final LlmQuotaPolicy.Group group;
        final LlmQuotaPolicy.Window window;
        final long slot;
        Map<String, RateState> buckets = new HashMap<>();
        long version;

        PolicyRates(LlmQuotaPolicy policy, long slot) {
            group = policy.definition().group();
            window = policy.definition().window();
            version = policy.version();
            this.slot = slot;
        }
    }

    private static final class RateState {
        long used;

        RateState(JdbcLlmQuotaSnapshot.Counter baseline, long slot) {
            if (baseline != null && baseline.slot() > slot) throw new BoundedSnapshot.SnapshotUnavailableException();
            used = baseline != null && baseline.slot() == slot ? baseline.used() : 0;
        }
    }

    private PolicyRates observe(JdbcLlmQuotaSnapshot snapshot, LlmQuotaPolicy policy, long now) {
        var current = rates.get(policy.id());
        var rule = policy.definition();
        long slot = rule.window().slot(now);
        if (current != null) {
            if (current.version > policy.version()) throw new BoundedSnapshot.SnapshotUnavailableException();
            // Match JdbcLlmQuotaPolicies.replace: cap, selector and schedule edits preserve every bucket.
            if (current.window == rule.window() && current.group.equals(rule.group())) {
                if (current.slot > slot) throw new BoundedSnapshot.SnapshotUnavailableException();
                if (current.slot == slot) {
                    current.version = policy.version();
                    return current;
                }
            }
            rateCounters -= current.buckets.size();
        } else if (rates.size() >= MAX_COUNTERS) {
            sweepExpired(snapshot, now);
            if (rates.size() >= MAX_COUNTERS) throw new IllegalStateException("Local LLM rate policies are full");
        }
        var replacement = new PolicyRates(policy, slot);
        rates.put(policy.id(), replacement);
        return replacement;
    }

    private void sweepExpired(JdbcLlmQuotaSnapshot snapshot, long now) {
        // The shortest window is a second. Even at capacity, scan policies at most once per second.
        if (now / 1000 <= lastSweep / 1000) return;
        lastSweep = now;
        var expired = new HashSet<String>();
        rates.forEach((id, policy) -> {
            if (policy.slot >= policy.window.slot(now)) return;
            rateCounters -= policy.buckets.size();
            if (!policy.buckets.isEmpty()) policy.buckets = new HashMap<>();
            expired.add(id);
        });
        // Keep the version fence for active policies across window boundaries.
        if (expired.isEmpty()) return;
        snapshot.policies().values().forEach(team -> team.forEach(policy -> expired.remove(policy.id())));
        expired.forEach(rates::remove);
    }

    /** Freeze the exact scopes and buckets we reserved for asynchronous settlement. */
    record Result(
            LlmUsageStore.Admission admission,
            List<LlmQuotaStore.Scope> scopes,
            List<JdbcLlmQuotaSnapshot.DeferredRate> rates) {
        static final Result ADMITTED = new Result(LlmUsageStore.Admission.ADMITTED, List.of(), List.of());
        static final Result DUPLICATE = new Result(LlmUsageStore.Admission.DUPLICATE, List.of(), List.of());
    }

    /** A checked attempt, still uncharged until every direct and conditional limit agrees. */
    private static final class Plan {
        final List<State> limits;
        final List<RateState> rates;
        final List<JdbcLlmQuotaSnapshot.DeferredRate> deferred;
        LlmQuotaStore.Exceeded rejection;
        LlmUsageStore.Admission admission = LlmUsageStore.Admission.ADMITTED;

        Plan(boolean direct, int policies) {
            limits = direct ? new ArrayList<>(3) : List.of();
            rates = policies == 0 ? List.of() : new ArrayList<>(Math.min(policies, 4));
            deferred = policies == 0 ? List.of() : new ArrayList<>(Math.min(policies, 4));
        }

        void reject(boolean target, long seconds, LlmQuotaStore.Refusal detail) {
            // A caller/model denial rules out failover. Within that class keep the longest wait,
            // preferring the direct limit's diagnostic on ties (direct limits are checked first).
            if (rejection != null) {
                if (target == rejection.targetOnly()) {
                    if (seconds <= rejection.retryAfter()) return;
                } else if (target) return;
            }
            rejection = new LlmQuotaStore.Exceeded(seconds, target, detail);
        }

        Result reserve(boolean metered) {
            var scopes = new LlmQuotaStore.Scope[limits.size()];
            for (int i = 0; i < scopes.length; i++) {
                var state = limits.get(i);
                state.reserve(metered);
                scopes[i] = state.scope;
            }
            for (int i = 0; i < rates.size(); i++) rates.get(i).used++;
            return new Result(admission, List.of(scopes), List.copyOf(deferred));
        }
    }

    synchronized Result begin(
            JdbcLlmQuotaSnapshot snapshot, LlmAccountingAttempt attempt, boolean metered, LongSupplier clock) {
        // Serialize the sample with window advancement. Deferred settlement must use this same window.
        attempt.started = clock.getAsLong();
        return begin(
                snapshot,
                attempt.key,
                attempt.credential,
                attempt.model,
                attempt.started,
                attempt.leaseMillis,
                metered);
    }

    synchronized Result begin(
            JdbcLlmQuotaSnapshot snapshot,
            LlmUsageStore.Key request,
            String credential,
            LlmRegistry.Model model,
            long now,
            long leaseMillis,
            boolean metered) {
        if (active.containsKey(request)) return Result.DUPLICATE;
        expire(now);
        if (now / MINUTE > lastSweep / MINUTE) sweepExpired(snapshot, now);
        var policies = snapshot.policies().getOrDefault(model.teamId(), List.of());
        boolean direct = !snapshot.limits().isEmpty();
        if (!direct && policies.isEmpty()) return Result.ADMITTED;

        var plan = new Plan(direct, policies.size());
        if (direct) checkLimits(plan, snapshot, credential, model, now, metered);
        if (!policies.isEmpty()) checkPolicies(plan, snapshot, policies, credential, model, now);
        return commit(plan, request, now, leaseMillis, metered);
    }

    private Result commit(Plan plan, LlmUsageStore.Key request, long now, long leaseMillis, boolean metered) {
        if (plan.rejection != null) throw plan.rejection;
        if (plan.limits.isEmpty() && plan.rates.isEmpty()) return Result.ADMITTED;
        if (active.size() >= MAX_ACTIVE) throw new IllegalStateException("Local LLM quota tracking is full");
        var attempt = new Active(request, plan.limits, plan.rates, now, Math.addExact(now, leaseMillis), metered);
        var result = plan.reserve(metered);
        active.put(request, attempt);
        // A pending JDBC admission must remain refundable even if the lease elapses while blocked.
        if (!deferExpiry) deadlines.add(attempt);
        return result;
    }

    synchronized void activate(LlmUsageStore.Key key) {
        deadlines.add(active.get(key));
    }

    private void checkLimits(
            Plan plan,
            JdbcLlmQuotaSnapshot snapshot,
            String credential,
            LlmRegistry.Model model,
            long now,
            boolean metered) {
        checkLimit(
                plan,
                snapshot,
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.CALLER, credential),
                now,
                metered);
        checkLimit(
                plan,
                snapshot,
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.MODEL, model.id()),
                now,
                metered);
        checkLimit(
                plan,
                snapshot,
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.TARGET, model.providerId()),
                now,
                metered);
    }

    private void checkLimit(
            Plan plan, JdbcLlmQuotaSnapshot snapshot, JdbcLlmQuotaSnapshot.Key key, long now, boolean metered) {
        var window = snapshot.limits().get(key);
        if (window == null) return;
        var state = states.get(key);
        if (state == null) {
            if (states.size() >= MAX_COUNTERS) reclaim(snapshot, now);
            state = new State(key.scope(), window);
            states.put(key, state);
        }
        state.align(now);
        var limits = window.limits();
        var refusal = refusal(limits, state, now, metered);
        if (refusal != null) {
            plan.reject(key.scope() == LlmQuotaStore.Scope.TARGET, refusal.waitSeconds(), refusal);
            return;
        }
        if (key.scope() == LlmQuotaStore.Scope.CALLER && limits.rpm() != null) {
            long limit = limits.rpm();
            plan.admission = new LlmUsageStore.Admission(
                    true, new LlmQuotaStore.RequestWindow(limit, limit - state.requests - 1, reset(now, MINUTE)));
        }
        plan.limits.add(state);
    }

    private void reclaim(JdbcLlmQuotaSnapshot snapshot, long now) {
        states.entrySet()
                .removeIf(entry -> entry.getValue().day < now / DAY
                        && entry.getValue().inFlight == 0
                        && !snapshot.limits().containsKey(entry.getKey()));
        if (states.size() >= MAX_COUNTERS) throw new IllegalStateException("Local LLM quota counters are full");
    }

    private void checkPolicies(
            Plan plan,
            JdbcLlmQuotaSnapshot snapshot,
            List<LlmQuotaPolicy> policies,
            String credential,
            LlmRegistry.Model model,
            long now) {
        var when = Instant.ofEpochMilli(now);
        for (var policy : policies) {
            var rule = policy.definition();
            // Observe version changes even if this particular request has no matching bucket.
            var counters = observe(snapshot, policy, now);
            var bucket = rule.bucket(credential, model, when);
            if (bucket == null) continue;
            var state = counters.buckets.get(bucket);
            if (state == null) state = newBucket(snapshot, policy, counters, bucket, now);
            if (state.used >= rule.maxRequests()) {
                plan.reject(rule.targetOnly(), rule.window().retryAfter(now), null);
                continue;
            }
            plan.rates.add(state);
            plan.deferred.add(new JdbcLlmQuotaSnapshot.DeferredRate(
                    policy.id(), policy.version(), bucket, rule.window(), counters.slot));
        }
    }

    private RateState newBucket(
            JdbcLlmQuotaSnapshot snapshot, LlmQuotaPolicy policy, PolicyRates counters, String bucket, long now) {
        if (rateCounters >= MAX_COUNTERS) {
            sweepExpired(snapshot, now);
            if (rateCounters >= MAX_COUNTERS) throw new IllegalStateException("Local LLM rate counters are full");
        }
        var key = new JdbcLlmQuotaSnapshot.CounterKey(policy.id(), bucket);
        var state = new RateState(snapshot.counters().get(key), counters.slot);
        counters.buckets.put(bucket, state);
        rateCounters++;
        return state;
    }

    synchronized void finish(LlmUsageStore.Key request, LlmUsageStore.Counts counts) {
        var attempt = release(request);
        if (attempt == null || !attempt.metered() || counts == null) return;
        var delta = BigDecimal.valueOf(counts.total()).subtract(BigDecimal.ONE);
        for (var state : attempt.limits()) {
            if (state.minute == attempt.started() / MINUTE) state.minuteTokens = state.minuteTokens.add(delta);
            if (state.day == attempt.started() / DAY) state.dayTokens = state.dayTokens.add(delta);
        }
    }

    /** Undo an admission when a later local gate rejects before dispatch. */
    synchronized void cancel(LlmUsageStore.Key request) {
        var attempt = release(request);
        if (attempt == null) return;
        for (var state : attempt.limits()) {
            if (state.minute == attempt.started() / MINUTE) {
                state.requests--;
                if (attempt.metered()) state.minuteTokens = state.minuteTokens.subtract(BigDecimal.ONE);
            }
            if (attempt.metered() && state.day == attempt.started() / DAY)
                state.dayTokens = state.dayTokens.subtract(BigDecimal.ONE);
        }
        for (var rate : attempt.rates()) rate.used--;
    }

    private static LlmQuotaStore.Refusal refusal(LlmQuotaStore.Limits limits, State state, long now, boolean metered) {
        if (metered
                && limits.dailyTokens() != null
                && state.dayTokens.compareTo(BigDecimal.valueOf(limits.dailyTokens())) >= 0)
            return new LlmQuotaStore.Refusal(
                    LlmQuotaStore.Dimension.DAILY_TOKENS, limits.dailyTokens(), reset(now, DAY));
        if (limits.rpm() != null && state.requests >= limits.rpm())
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.RPM, limits.rpm(), reset(now, MINUTE));
        if (metered && limits.tpm() != null && state.minuteTokens.compareTo(BigDecimal.valueOf(limits.tpm())) >= 0)
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.TPM, limits.tpm(), reset(now, MINUTE));
        if (limits.concurrency() != null && state.inFlight >= limits.concurrency())
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.CONCURRENCY, limits.concurrency(), 0);
        return null;
    }

    private static long reset(long now, long window) {
        return (window - now % window + 999) / 1000;
    }
}
