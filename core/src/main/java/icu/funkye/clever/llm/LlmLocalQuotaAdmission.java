package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Per-process quota accounting. No database operation runs on the request thread. */
final class LlmLocalQuotaAdmission {
    private static final long MINUTE = 60_000, DAY = 86_400_000;
    private static final int MAX_ACTIVE = 8192;
    private static final int MAX_COUNTERS = 65_536;
    private final Map<JdbcLlmQuotaSnapshot.Key, State> states = new HashMap<>();
    private final Map<JdbcLlmQuotaSnapshot.CounterKey, RateState> rates = new HashMap<>();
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
            List<JdbcLlmQuotaSnapshot.Key> keys,
            List<RateReservation> rates,
            long started,
            long expires,
            boolean metered) {}

    private record RateReservation(RateState state, long slot) {}

    private static final class RateState {
        final LlmQuotaPolicy.Group group;
        final LlmQuotaPolicy.Window window;
        long slot;
        long used;

        RateState(LlmQuotaPolicy.Definition definition, JdbcLlmQuotaSnapshot.Counter baseline, long now) {
            group = definition.group();
            window = definition.window();
            slot = window.slot(now);
            used = baseline != null && baseline.slot() == slot ? baseline.used() : 0;
        }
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
        for (var policy : snapshot.policies().getOrDefault(model.teamId(), List.of())) {
            var rule = policy.definition();
            var bucket = rule.bucket(credential, model, Instant.ofEpochMilli(now));
            if (bucket == null) continue;
            var key = new JdbcLlmQuotaSnapshot.CounterKey(policy.id(), bucket);
            var state = rates.get(key);
            if (state == null || !state.group.equals(rule.group()) || state.window != rule.window()) {
                if (state == null && rates.size() >= MAX_COUNTERS) {
                    rates.entrySet()
                            .removeIf(entry -> entry.getValue().slot
                                    != entry.getValue().window.slot(now));
                    if (rates.size() >= MAX_COUNTERS)
                        throw new IllegalStateException("Local LLM rate counters are full");
                }
                state = new RateState(rule, snapshot.counters().get(key), now);
                rates.put(key, state);
            }
            if (state.slot != rule.window().slot(now)) {
                state.slot = rule.window().slot(now);
                state.used = 0;
            }
            if (state.used < rule.maxRequests()) {
                selectedRates.add(state);
                deferred.add(new JdbcLlmQuotaSnapshot.DeferredRate(
                        policy.id(), policy.version(), bucket, rule.window(), state.slot));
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
                        selectedRates.stream()
                                .map(state -> new RateReservation(state, state.slot))
                                .toList(),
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
        for (var rate : attempt.rates()) if (rate.state().slot == rate.slot()) rate.state().used--;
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
