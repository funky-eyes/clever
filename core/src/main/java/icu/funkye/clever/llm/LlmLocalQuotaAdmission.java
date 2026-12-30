package icu.funkye.clever.llm;

import icu.funkye.clever.llm.LlmQuotaLimits.Metric;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.snapshot.BoundedSnapshot;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/** Per-process quota accounting. No database operation runs on the request thread. */
final class LlmLocalQuotaAdmission {
    private final ReentrantLock lock = new ReentrantLock();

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
    final LlmEstimatedQuota estimates;

    LlmLocalQuotaAdmission() {
        this(false);
    }

    LlmLocalQuotaAdmission(boolean deferExpiry) {
        this(deferExpiry, LlmEstimatedQuota.CHARGE);
    }

    LlmLocalQuotaAdmission(boolean deferExpiry, LlmEstimatedQuota estimates) {
        this.deferExpiry = deferExpiry;
        this.estimates = estimates;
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
            Completion completion,
            long started,
            long expires,
            boolean metered) {}

    /** Only the explicitly selected token dimensions charge in the window observed at settlement. */
    private record Completion(List<Bucket> buckets, LongSupplier clock) {
        void charge(long total) {
            long now;
            try {
                now = clock.getAsLong();
            } catch (RuntimeException unavailable) {
                // Keep the last observed slot. A broken quota clock must not skip durable settlement.
                now = Long.MIN_VALUE;
            }
            var tokens = BigInteger.valueOf(total);
            for (var bucket : buckets) {
                var time = bucket.time;
                time.slot = Math.max(time.slot, time.next(now));
                var current = bucket.current();
                current.tokens = current.tokens.add(tokens);
            }
        }
    }

    /** Completion, cancellation and expiry release concurrency exactly once. Only cancellation refunds requests. */
    private Active release(LlmUsageStore.Key key) {
        var attempt = active.remove(key);
        if (attempt != null) {
            deadlines.remove(attempt);
            var limits = attempt.limits();
            for (int i = 0; i < limits.size(); i++) limits.get(i).inFlight--;
            for (var rate : attempt.rates()) if (rate.metric == Metric.CONCURRENCY) rate.used--;
            if (attempt.completion() != null)
                for (var bucket : attempt.completion().buckets()) bucket.pending--;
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

    /** Cap edits retain each compatible counter. A removed dimension leaves held reservations detached. */
    private static final class PolicyRates {
        final long version;
        final LlmQuotaPolicy.Group group;
        final boolean combined;
        final List<Limit> limits;

        PolicyRates(LlmQuotaPolicy policy, PolicyRates previous) {
            var rule = policy.definition();
            version = policy.version();
            group = rule.group();
            combined = rule.limits() != null;
            var same =
                    previous != null && combined == previous.combined && group.equals(previous.group) ? previous : null;
            if (combined) {
                var caps = rule.limits().caps();
                limits = new ArrayList<>(caps.size());
                caps.forEach((metric, cap) ->
                        limits.add(limit(metric, cap, rule.limits().sliding(), same)));
            } else {
                limits = List.of(limit(Metric.requests(rule.window()), rule.maxRequests(), rule.sliding(), same));
            }
        }

        private static Limit limit(Metric metric, long cap, boolean sliding, PolicyRates previous) {
            int slots = metric.window == null ? 1 : metric.window.slots(sliding);
            if (previous != null) {
                for (var limit : previous.limits) {
                    var old = limit.counters();
                    if (old.time.metric == metric && old.slots == slots) return new Limit(cap, old);
                }
            }
            return new Limit(cap, new WindowCounters(metric, slots, sliding));
        }

        int size() {
            int count = 0;
            for (var limit : limits) count += limit.counters().buckets.size();
            return count;
        }
    }

    private record Limit(long cap, WindowCounters counters) {}

    private static final class WindowCounters {
        final WindowClock time;
        final int slots;
        Map<String, Bucket> buckets = new HashMap<>();

        WindowCounters(Metric metric, int slots, boolean sliding) {
            time = new WindowClock(metric, sliding);
            this.slots = slots;
        }
    }

    /** A pending completion needs the monotonic slot but must not retain a retired policy's group map. */
    private static final class WindowClock {
        final Metric metric;
        final long step;
        long slot = Long.MIN_VALUE;

        WindowClock(Metric metric, boolean sliding) {
            this.metric = metric;
            // A concurrency counter never rotates. Use seconds only to reclaim idle groups during a sweep.
            step = metric.window == null ? 1000 : metric.window.stepMillis(sliding);
        }

        long next(long now) {
            return Math.floorDiv(now, step);
        }
    }

    private static final class RateState {
        private static final BigInteger MAXIMUM = BigInteger.valueOf(Long.MAX_VALUE);
        final long slot;
        final Metric metric;
        long used;
        BigInteger tokens;

        RateState(Metric metric, long slot, JdbcLlmQuotaSnapshot.Counter baseline) {
            this.slot = slot;
            this.metric = metric;
            if (baseline != null && baseline.slot() > slot) throw new BoundedSnapshot.SnapshotUnavailableException();
            used = baseline != null && baseline.slot() == slot ? baseline.used() : 0;
            if (metric.token()) tokens = BigInteger.ZERO;
        }

        long units() {
            // Report at most the largest representable cap, but keep the exact sum for later refunds.
            return tokens == null ? used : tokens.min(MAXIMUM).longValue();
        }

        void reserve() {
            if (tokens != null) tokens = tokens.add(BigInteger.ONE);
            else used++;
        }

        void cancel() {
            if (tokens != null) tokens = tokens.subtract(BigInteger.ONE);
            else if (metric != Metric.CONCURRENCY) used--;
        }
    }

    /** A fixed bucket needs one entry. A rolling bucket also includes the preceding whole window. */
    private static final class Bucket {
        final RateState[] ring;
        final WindowClock time;
        long latest;
        int pending;

        Bucket(WindowCounters counters, JdbcLlmQuotaSnapshot.Counter baseline) {
            ring = new RateState[counters.slots];
            time = counters.time;
            latest = time.slot;
            ring[Math.floorMod(latest, ring.length)] = new RateState(time.metric, latest, baseline);
        }

        boolean expired() {
            if (pending > 0) return false;
            if (time.metric == Metric.CONCURRENCY) return latest < time.slot && ring[0].used == 0;
            return time.slot - latest >= ring.length;
        }

        RateState current() {
            long slot = time.slot;
            latest = slot;
            if (time.metric == Metric.CONCURRENCY) return ring[0];
            int index = Math.floorMod(slot, ring.length);
            var state = ring[index];
            if (state == null || state.slot != slot) {
                // Active requests retain this exact charge. Late cancellation cannot debit a reused slot.
                ring[index] = state = new RateState(time.metric, slot, null);
            }
            return state;
        }

        /** Negative means available. Zero means the limit has no predictable reset time. */
        long retryAfter(long remaining, long now) {
            if (time.metric == Metric.CONCURRENCY) return ring[0].used >= remaining ? 0 : -1;
            // Count newest first. The oldest charge needed to reach the cap determines when to retry,
            // including when an edit has lowered the cap below usage. Subtraction avoids overflow.
            for (int age = 0; age < ring.length; age++) {
                long slot = time.slot - age;
                var state = ring[Math.floorMod(slot, ring.length)];
                if (state == null || state.slot != slot) continue;
                long used = state.units();
                if (used >= remaining) {
                    long step = time.step;
                    return ((ring.length - age) * step - Math.floorMod(now, step) + 999) / 1000;
                }
                remaining -= used;
            }
            return -1;
        }
    }

    private PolicyRates observe(JdbcLlmQuotaSnapshot snapshot, LlmQuotaPolicy policy, long now) {
        var current = rates.get(policy.id());
        if (current != null && current.version > policy.version())
            throw new BoundedSnapshot.SnapshotUnavailableException();
        if (current == null || current.version != policy.version()) {
            if (current == null && rates.size() >= MAX_COUNTERS) {
                sweepExpired(snapshot, now);
                if (rates.size() >= MAX_COUNTERS) throw new IllegalStateException("Local LLM rate policies are full");
            }
            var replacement = new PolicyRates(policy, current);
            if (current != null) rateCounters -= current.size();
            rateCounters += replacement.size();
            current = replacement;
            rates.put(policy.id(), current);
        }
        for (var limit : current.limits) {
            var counters = limit.counters();
            var time = counters.time;
            long next = time.next(now);
            if (next < time.slot) throw new BoundedSnapshot.SnapshotUnavailableException();
            if (next != time.slot && policy.definition().persistentWindow() && !counters.buckets.isEmpty()) {
                // Reload any durable baseline on the first request of a new legacy fixed window.
                rateCounters -= counters.buckets.size();
                counters.buckets = new HashMap<>();
            }
            time.slot = next;
        }
        return current;
    }

    private void sweepExpired(JdbcLlmQuotaSnapshot snapshot, long now) {
        // The shortest window is a second. Even at capacity, scan policies at most once per second.
        if (now / 1000 <= lastSweep / 1000) return;
        lastSweep = now;
        var expired = new HashSet<String>();
        rates.forEach((id, policy) -> {
            for (var limit : policy.limits) {
                var counters = limit.counters();
                var time = counters.time;
                long slot = time.next(now);
                if (time.slot > slot) continue;
                // Keep the monotonic fence even when the last bucket expires for an unrelated team.
                time.slot = slot;
                int before = counters.buckets.size();
                counters.buckets.values().removeIf(Bucket::expired);
                rateCounters -= before - counters.buckets.size();
                if (before > 0 && counters.buckets.isEmpty()) counters.buckets = new HashMap<>();
            }
            if (policy.size() == 0) expired.add(id);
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
            List<JdbcLlmQuotaSnapshot.DeferredRate> rates,
            boolean tracked) {
        static final Result ADMITTED = new Result(LlmUsageStore.Admission.ADMITTED, List.of(), List.of(), false);
        static final Result DUPLICATE = new Result(LlmUsageStore.Admission.DUPLICATE, List.of(), List.of(), false);
    }

    private record NewBucket(WindowCounters counters, String key, Bucket bucket) {}

    /** A checked attempt, still uncharged until every direct and conditional limit agrees. */
    private static final class Plan {
        final List<State> limits;
        final List<RateState> rates;
        final List<JdbcLlmQuotaSnapshot.DeferredRate> deferred;
        final List<NewBucket> created;
        List<Bucket> completions = List.of();
        LlmQuotaStore.Exceeded rejection;
        LlmUsageStore.Admission admission = LlmUsageStore.Admission.ADMITTED;

        Plan(boolean direct, int policies) {
            limits = direct ? new ArrayList<>(3) : List.of();
            rates = policies == 0 ? List.of() : new ArrayList<>(Math.min(policies, 4));
            deferred = policies == 0 ? List.of() : new ArrayList<>(Math.min(policies, 4));
            created = policies == 0 ? List.of() : new ArrayList<>();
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
            for (int i = 0; i < rates.size(); i++) rates.get(i).reserve();
            for (var bucket : completions) bucket.pending++;
            for (var entry : created) entry.counters().buckets.put(entry.key(), entry.bucket());
            return new Result(admission, List.of(scopes), List.copyOf(deferred), true);
        }
    }

    Result begin(JdbcLlmQuotaSnapshot snapshot, LlmAccountingAttempt attempt, boolean metered, LongSupplier clock) {
        return begin(snapshot, attempt, metered, clock, null);
    }

    boolean heldByCurrentThread() {
        return lock.isHeldByCurrentThread();
    }

    Result begin(
            JdbcLlmQuotaSnapshot snapshot,
            LlmAccountingAttempt attempt,
            boolean metered,
            LongSupplier clock,
            LlmRequestQuota.Claim claim) {
        lock.lock();
        try {
            // Sample under the window lock. Only opt-in conditional tokens take a new sample on completion.
            attempt.started = clock.getAsLong();
            return begin(
                    snapshot,
                    attempt.key,
                    attempt.credential,
                    attempt.model,
                    attempt.started,
                    attempt.leaseMillis,
                    metered,
                    !attempt.countOnly && attempt.route.kind() != LlmRoutingSignal.Kind.FUN_ASR,
                    clock,
                    claim);
        } finally {
            lock.unlock();
        }
    }

    Result begin(
            JdbcLlmQuotaSnapshot snapshot,
            LlmUsageStore.Key request,
            String credential,
            LlmRegistry.Model model,
            long now,
            long leaseMillis,
            boolean metered) {
        lock.lock();
        try {
            return begin(snapshot, request, credential, model, now, leaseMillis, metered, metered, () -> now, null);
        } finally {
            lock.unlock();
        }
    }

    private Result begin(
            JdbcLlmQuotaSnapshot snapshot,
            LlmUsageStore.Key request,
            String credential,
            LlmRegistry.Model model,
            long now,
            long leaseMillis,
            boolean metered,
            boolean conditionalTokens,
            LongSupplier clock,
            LlmRequestQuota.Claim claim) {
        if (active.containsKey(request)) return Result.DUPLICATE;
        expire(now);
        if (now / MINUTE > lastSweep / MINUTE) sweepExpired(snapshot, now);
        var policies = snapshot.policies().getOrDefault(model.teamId(), List.of());
        boolean direct = !snapshot.limits().isEmpty();
        if (!direct && policies.isEmpty()) return Result.ADMITTED;

        var plan = new Plan(direct, policies.size());
        if (direct) checkLimits(plan, snapshot, credential, model, now, metered);
        // In database mode direct token limits are checked by JDBC. Conditional limits remain per gateway.
        if (!policies.isEmpty())
            checkPolicies(plan, snapshot, policies, credential, model, now, conditionalTokens, claim);
        if (plan.rejection == null && rateCounters + plan.created.size() > MAX_COUNTERS) {
            sweepExpired(snapshot, now);
            if (rateCounters + plan.created.size() > MAX_COUNTERS)
                throw new IllegalStateException("Local LLM rate counters are full");
        }
        return commit(plan, request, now, leaseMillis, metered, clock);
    }

    private Result commit(
            Plan plan, LlmUsageStore.Key request, long now, long leaseMillis, boolean metered, LongSupplier clock) {
        if (plan.rejection != null) throw plan.rejection;
        if (plan.limits.isEmpty() && plan.rates.isEmpty() && plan.completions.isEmpty()) return Result.ADMITTED;
        if (active.size() >= MAX_ACTIVE) throw new IllegalStateException("Local LLM quota tracking is full");
        var completion = plan.completions.isEmpty() ? null : new Completion(plan.completions, clock);
        var attempt =
                new Active(request, plan.limits, plan.rates, completion, now, Math.addExact(now, leaseMillis), metered);
        var result = plan.reserve(metered);
        rateCounters += plan.created.size();
        active.put(request, attempt);
        // A pending JDBC admission must remain refundable even if the lease elapses while blocked.
        if (!deferExpiry) deadlines.add(attempt);
        return result;
    }

    void activate(LlmUsageStore.Key key) {
        lock.lock();
        try {
            deadlines.add(active.get(key));
        } finally {
            lock.unlock();
        }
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
            long now,
            boolean conditionalTokens,
            LlmRequestQuota.Claim claim) {
        var when = Instant.ofEpochMilli(now);
        for (var policy : policies) {
            var rule = policy.definition();
            // Observe version changes even if this particular request has no matching bucket.
            var counters = observe(snapshot, policy, now);
            var group = rule.bucket(credential, model, when);
            if (group == null) continue;
            boolean alreadyPaid = claim != null
                    && rule.limits() != null
                    && rule.limits().sharesRequests()
                    && claim.alreadyPaid(policy, group, credential, model);
            for (var limit : counters.limits) {
                var dimension = limit.counters();
                boolean token = dimension.time.metric.token();
                if (!conditionalTokens && token) continue;
                if (limit.cap() == 0) {
                    plan.reject(rule.targetOnly(credential, model), 0, null);
                    continue;
                }
                if (alreadyPaid && dimension.time.metric.request()) continue;
                var bucket = dimension.buckets.get(group);
                if (bucket == null) {
                    var baseline = rule.persistentWindow()
                            ? snapshot.counters().get(new JdbcLlmQuotaSnapshot.CounterKey(policy.id(), group))
                            : null;
                    bucket = new Bucket(dimension, baseline);
                    // Don't retain new groups from rejected requests or partially full plans.
                    plan.created.add(new NewBucket(dimension, group, bucket));
                }
                long delay = bucket.retryAfter(limit.cap(), now);
                if (delay >= 0) {
                    plan.reject(rule.targetOnly(credential, model), delay, null);
                    continue;
                }
                if (token && rule.limits().chargeAtCompletion()) {
                    // Keep this group through a capacity sweep even though no tokens are reserved.
                    bucket.latest = dimension.time.slot;
                    if (plan.completions.isEmpty()) plan.completions = new ArrayList<>(2);
                    plan.completions.add(bucket);
                } else {
                    plan.rates.add(bucket.current());
                }
                if (rule.persistentWindow())
                    plan.deferred.add(new JdbcLlmQuotaSnapshot.DeferredRate(
                            policy.id(), policy.version(), group, rule.window(), dimension.time.slot));
            }
        }
    }

    void finish(LlmUsageStore.Key request, LlmUsageStore.Counts counts) {
        lock.lock();
        try {
            var attempt = release(request);
            if (attempt == null) return;
            long settled = estimates.tokens(counts);
            if (settled < 0) return;
            if (attempt.completion() != null && settled > 0)
                attempt.completion().charge(settled);
            for (var rate : attempt.rates()) {
                if (rate.tokens != null) rate.tokens = rate.tokens.add(BigInteger.valueOf(settled - 1));
            }
            if (!attempt.metered()) return;
            var delta = BigDecimal.valueOf(settled - 1);
            for (var state : attempt.limits()) {
                if (state.minute == attempt.started() / MINUTE) state.minuteTokens = state.minuteTokens.add(delta);
                if (state.day == attempt.started() / DAY) state.dayTokens = state.dayTokens.add(delta);
            }
        } finally {
            lock.unlock();
        }
    }

    /** Undo an admission when a later local gate rejects before dispatch. */
    void cancel(LlmUsageStore.Key request) {
        lock.lock();
        try {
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
            for (var rate : attempt.rates()) rate.cancel();
        } finally {
            lock.unlock();
        }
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
