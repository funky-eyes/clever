package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.snapshot.BoundedSnapshot;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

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

    private static final class State {
        long minute, day, requests;
        BigDecimal minuteTokens, dayTokens;

        State(JdbcLlmQuotaSnapshot.Window value) {
            minute = value.minute();
            day = value.day();
            requests = value.requests();
            minuteTokens = value.minuteTokens();
            dayTokens = value.dayTokens();
        }

        void align(long now) {
            if (minute != now / MINUTE) {
                minute = now / MINUTE;
                requests = 0;
                minuteTokens = BigDecimal.ZERO;
            }
            if (day != now / DAY) {
                day = now / DAY;
                dayTokens = BigDecimal.ZERO;
            }
        }
    }

    private record Active(
            List<JdbcLlmQuotaSnapshot.Key> keys, List<RateState> rates, long started, long expires, boolean metered) {}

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

    synchronized Result begin(
            JdbcLlmQuotaSnapshot snapshot,
            LlmUsageStore.Key request,
            String credential,
            LlmRegistry.Model model,
            long now,
            long leaseMillis,
            boolean metered) {
        if (active.containsKey(request)) return Result.DUPLICATE;
        active.values().removeIf(attempt -> attempt.expires() <= now);
        var keys = List.of(
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.CALLER, credential),
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.MODEL, model.id()),
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.TARGET, model.providerId()));
        var selected = new ArrayList<JdbcLlmQuotaSnapshot.Key>();
        var selectedRates = new ArrayList<RateState>();
        LlmQuotaStore.Refusal callerRefusal = null, targetRefusal = null;
        for (var key : keys) {
            var window = snapshot.limits().get(key);
            if (window == null) continue;
            if (!states.containsKey(key) && states.size() >= MAX_COUNTERS) {
                states.entrySet()
                        .removeIf(entry -> entry.getValue().day != now / DAY
                                && !snapshot.limits().containsKey(entry.getKey())
                                && active.values().stream()
                                        .noneMatch(attempt -> attempt.keys().contains(entry.getKey())));
                if (states.size() >= MAX_COUNTERS) throw new IllegalStateException("Local LLM quota counters are full");
            }
            var state = states.computeIfAbsent(key, ignored -> new State(window));
            state.align(now);
            var refusal = refusal(window.limits(), state, key, now, metered);
            if (refusal != null) {
                if (key.scope() == LlmQuotaStore.Scope.TARGET) targetRefusal = longer(targetRefusal, refusal);
                else callerRefusal = longer(callerRefusal, refusal);
            }
            selected.add(key);
        }
        var deferred = new ArrayList<JdbcLlmQuotaSnapshot.DeferredRate>();
        long callerPolicyWait = -1, targetPolicyWait = -1;
        if (now / MINUTE > lastSweep / MINUTE) sweepExpired(snapshot, now);
        for (var policy : snapshot.policies().getOrDefault(model.teamId(), List.of())) {
            var rule = policy.definition();
            var counters = observe(snapshot, policy, now);
            var bucket = rule.bucket(credential, model, Instant.ofEpochMilli(now));
            if (bucket == null) continue;
            var state = counters.buckets.get(bucket);
            if (state == null) {
                if (rateCounters >= MAX_COUNTERS) {
                    sweepExpired(snapshot, now);
                    if (rateCounters >= MAX_COUNTERS)
                        throw new IllegalStateException("Local LLM rate counters are full");
                }
                var key = new JdbcLlmQuotaSnapshot.CounterKey(policy.id(), bucket);
                state = new RateState(snapshot.counters().get(key), counters.slot);
                counters.buckets.put(bucket, state);
                rateCounters++;
            }
            if (state.used < rule.maxRequests()) {
                selectedRates.add(state);
                deferred.add(new JdbcLlmQuotaSnapshot.DeferredRate(
                        policy.id(), policy.version(), bucket, rule.window(), counters.slot));
            } else if (rule.targetOnly())
                targetPolicyWait = Math.max(targetPolicyWait, rule.window().retryAfter(now));
            else callerPolicyWait = Math.max(callerPolicyWait, rule.window().retryAfter(now));
        }
        if (callerRefusal != null || targetRefusal != null || callerPolicyWait >= 0 || targetPolicyWait >= 0) {
            long callerWait = Math.max(callerRefusal == null ? -1 : callerRefusal.waitSeconds(), callerPolicyWait);
            long targetWait = Math.max(targetRefusal == null ? -1 : targetRefusal.waitSeconds(), targetPolicyWait);
            boolean targetOnly = callerWait < 0;
            var refusal = targetOnly ? targetRefusal : callerRefusal;
            long wait = targetOnly ? targetWait : callerWait;
            throw new LlmQuotaStore.Exceeded(
                    wait, targetOnly, refusal != null && refusal.waitSeconds() == wait ? refusal : null);
        }
        if (selected.isEmpty() && selectedRates.isEmpty()) return Result.ADMITTED;
        if (active.size() >= MAX_ACTIVE) throw new IllegalStateException("Local LLM quota tracking is full");
        for (var key : selected) {
            var state = states.get(key);
            state.requests++;
            if (metered) {
                state.minuteTokens = state.minuteTokens.add(BigDecimal.ONE);
                state.dayTokens = state.dayTokens.add(BigDecimal.ONE);
            }
        }
        selectedRates.forEach(state -> state.used++);
        active.put(
                request,
                new Active(
                        List.copyOf(selected),
                        List.copyOf(selectedRates),
                        now,
                        Math.addExact(now, leaseMillis),
                        metered));
        var callerKey = keys.getFirst();
        var callerWindow = snapshot.limits().get(callerKey);
        var admission = LlmUsageStore.Admission.ADMITTED;
        if (callerWindow != null && callerWindow.limits().rpm() != null) {
            long limit = callerWindow.limits().rpm();
            admission = new LlmUsageStore.Admission(
                    true,
                    new LlmQuotaStore.RequestWindow(
                            limit, Math.max(0, limit - states.get(callerKey).requests), reset(now, MINUTE)));
        }
        return new Result(
                admission,
                selected.stream().map(JdbcLlmQuotaSnapshot.Key::scope).toList(),
                List.copyOf(deferred));
    }

    synchronized void finish(LlmUsageStore.Key request, LlmUsageStore.Counts counts) {
        var attempt = active.remove(request);
        if (attempt == null || !attempt.metered() || counts == null) return;
        var delta = BigDecimal.valueOf(counts.total()).subtract(BigDecimal.ONE);
        for (var key : attempt.keys()) {
            var state = states.get(key);
            if (state == null) continue;
            if (state.minute == attempt.started() / MINUTE) state.minuteTokens = state.minuteTokens.add(delta);
            if (state.day == attempt.started() / DAY) state.dayTokens = state.dayTokens.add(delta);
        }
    }

    /** Undo an admission when a later local gate rejects before dispatch. */
    synchronized void cancel(LlmUsageStore.Key request) {
        var attempt = active.remove(request);
        if (attempt == null) return;
        for (var key : attempt.keys()) {
            var state = states.get(key);
            if (state == null) continue;
            if (state.minute == attempt.started() / MINUTE) {
                state.requests--;
                if (attempt.metered()) state.minuteTokens = state.minuteTokens.subtract(BigDecimal.ONE);
            }
            if (attempt.metered() && state.day == attempt.started() / DAY)
                state.dayTokens = state.dayTokens.subtract(BigDecimal.ONE);
        }
        for (var rate : attempt.rates()) rate.used--;
    }

    private LlmQuotaStore.Refusal refusal(
            LlmQuotaStore.Limits limits, State state, JdbcLlmQuotaSnapshot.Key key, long now, boolean metered) {
        if (metered
                && limits.dailyTokens() != null
                && state.dayTokens.compareTo(BigDecimal.valueOf(limits.dailyTokens())) >= 0)
            return new LlmQuotaStore.Refusal(
                    LlmQuotaStore.Dimension.DAILY_TOKENS, limits.dailyTokens(), reset(now, DAY));
        if (limits.rpm() != null && state.requests >= limits.rpm())
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.RPM, limits.rpm(), reset(now, MINUTE));
        if (metered && limits.tpm() != null && state.minuteTokens.compareTo(BigDecimal.valueOf(limits.tpm())) >= 0)
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.TPM, limits.tpm(), reset(now, MINUTE));
        if (limits.concurrency() != null
                && active.values().stream().filter(a -> a.keys().contains(key)).count() >= limits.concurrency())
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.CONCURRENCY, limits.concurrency(), 0);
        return null;
    }

    private static LlmQuotaStore.Refusal longer(LlmQuotaStore.Refusal first, LlmQuotaStore.Refusal second) {
        return first == null || second.waitSeconds() > first.waitSeconds() ? second : first;
    }

    private static long reset(long now, long window) {
        return (window - now % window + 999) / 1000;
    }
}
