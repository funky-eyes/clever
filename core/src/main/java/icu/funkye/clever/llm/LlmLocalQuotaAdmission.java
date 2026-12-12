package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;

import java.math.BigDecimal;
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

    private long nextExpiry = Long.MAX_VALUE;
    private final boolean localRatesOnly;

    LlmLocalQuotaAdmission() {
        this(false);
    }

    LlmLocalQuotaAdmission(boolean localRatesOnly) {
        this.localRatesOnly = localRatesOnly;
    }

    private static final class State {
        long minute, day, requests, concurrent;
        BigDecimal minuteTokens, dayTokens;

        State(JdbcLlmQuotaSnapshot.Window value, boolean localRatesOnly) {
            minute = value.minute();
            day = value.day();
            requests = localRatesOnly ? 0 : value.requests();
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
            boolean metered,
            LlmAccountingAttempt owner) {}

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

    LlmUsageStore.Admission begin(JdbcLlmQuotaSnapshot snapshot, LlmAccountingAttempt attempt) {
        boolean metered =
                !localRatesOnly && !attempt.countOnly && attempt.route.kind() != LlmRoutingSignal.Kind.FUN_ASR;
        return begin(
                snapshot,
                attempt.key,
                attempt.credential,
                attempt.model,
                attempt.started,
                attempt.leaseMillis,
                metered,
                attempt);
    }

    LlmUsageStore.Admission begin(
            JdbcLlmQuotaSnapshot snapshot,
            LlmUsageStore.Key request,
            String credential,
            LlmRegistry.Model model,
            long now,
            long leaseMillis,
            boolean metered) {
        return begin(snapshot, request, credential, model, now, leaseMillis, metered, null);
    }

    private synchronized LlmUsageStore.Admission begin(
            JdbcLlmQuotaSnapshot snapshot,
            LlmUsageStore.Key request,
            String credential,
            LlmRegistry.Model model,
            long now,
            long leaseMillis,
            boolean metered,
            LlmAccountingAttempt owner) {
        if (active.containsKey(request)) return LlmUsageStore.Admission.DUPLICATE;
        if (now >= nextExpiry) expire(now);
        var keys = List.of(
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.CALLER, credential),
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.MODEL, model.id()),
                new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.TARGET, model.providerId()));
        var selected = new ArrayList<JdbcLlmQuotaSnapshot.Key>(3);
        var selectedRates = new ArrayList<RateReservation>();
        LlmQuotaStore.Refusal callerRefusal = null, targetRefusal = null;
        for (var key : keys) {
            var window = snapshot.limits().get(key);
            if (window == null) continue;
            if (localRatesOnly
                    && window.limits().rpm() == null
                    && window.limits().concurrency() == null) continue;
            if (!states.containsKey(key) && states.size() >= MAX_COUNTERS) {
                states.entrySet()
                        .removeIf(entry -> entry.getValue().day != now / DAY
                                && !snapshot.limits().containsKey(entry.getKey())
                                && entry.getValue().concurrent == 0);
                if (states.size() >= MAX_COUNTERS) throw new IllegalStateException("Local LLM quota counters are full");
            }
            var state = states.computeIfAbsent(key, ignored -> new State(window, localRatesOnly));
            state.align(now);
            var refusal = refusal(window.limits(), state, now, metered);
            if (refusal != null) {
                if (key.scope() == LlmQuotaStore.Scope.TARGET) targetRefusal = longer(targetRefusal, refusal);
                else callerRefusal = longer(callerRefusal, refusal);
            }
            selected.add(key);
        }
        long callerPolicyWait = -1, targetPolicyWait = -1;
        for (var policy : snapshot.policies().getOrDefault(model.teamId(), List.of())) {
            var rule = policy.definition();
            if (!rule.match().includes(credential, model) || !rule.active(java.time.Instant.ofEpochMilli(now)))
                continue;
            var key = new JdbcLlmQuotaSnapshot.CounterKey(
                    policy.id(), rule.group().bucket(model.teamId(), credential));
            var state = rates.get(key);
            if (state == null || state.group != rule.group() || state.window != rule.window()) {
                if (state == null && rates.size() >= MAX_COUNTERS) {
                    rates.entrySet()
                            .removeIf(entry -> entry.getValue().slot
                                    != entry.getValue().window.slot(now));
                    if (rates.size() >= MAX_COUNTERS)
                        throw new IllegalStateException("Local LLM rate counters are full");
                }
                state = new RateState(
                        rule, localRatesOnly ? null : snapshot.counters().get(key), now);
                rates.put(key, state);
            }
            if (state.slot != rule.window().slot(now)) {
                state.slot = rule.window().slot(now);
                state.used = 0;
            }
            if (state.used < rule.maxRequests()) {
                selectedRates.add(new RateReservation(state, state.slot));
                if (owner != null && !localRatesOnly) {
                    if (owner.rates.isEmpty()) owner.rates = new ArrayList<>();
                    owner.rates.add(new JdbcLlmQuotaSnapshot.DeferredRate(
                            policy.id(), policy.version(), key.bucket(), rule.window(), state.slot));
                }
            } else if (rule.match().providerId() != null)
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
        if (selected.isEmpty() && selectedRates.isEmpty()) return LlmUsageStore.Admission.ADMITTED;
        if (active.size() >= MAX_ACTIVE) throw new IllegalStateException("Local LLM quota tracking is full");
        long expires = Math.addExact(now, leaseMillis);
        if (owner != null) {
            owner.quotaTracked = true;
            if (!localRatesOnly) owner.quotaScopes = scopes(selected);
        }
        for (var key : selected) {
            var state = states.get(key);
            state.concurrent++;
            state.requests++;
            if (metered) {
                state.minuteTokens = state.minuteTokens.add(BigDecimal.ONE);
                state.dayTokens = state.dayTokens.add(BigDecimal.ONE);
            }
        }
        for (var rate : selectedRates) rate.state().used++;
        active.put(request, new Active(selected, selectedRates, now, expires, metered, owner));
        nextExpiry = Math.min(nextExpiry, expires);
        var callerKey = keys.getFirst();
        var callerWindow = snapshot.limits().get(callerKey);
        if (callerWindow == null || callerWindow.limits().rpm() == null) return LlmUsageStore.Admission.ADMITTED;
        long limit = callerWindow.limits().rpm();
        return new LlmUsageStore.Admission(
                true,
                new LlmQuotaStore.RequestWindow(
                        limit, Math.max(0, limit - states.get(callerKey).requests), reset(now, MINUTE)));
    }

    private static List<LlmQuotaStore.Scope> scopes(List<JdbcLlmQuotaSnapshot.Key> keys) {
        return switch (keys.size()) {
            case 0 -> List.of();
            case 1 -> List.of(keys.getFirst().scope());
            case 2 -> List.of(keys.getFirst().scope(), keys.getLast().scope());
            default -> List.of(LlmQuotaStore.Scope.CALLER, LlmQuotaStore.Scope.MODEL, LlmQuotaStore.Scope.TARGET);
        };
    }

    // A stale lower bound only causes an early scan. Never scan all live streams on every admission.
    private void expire(long now) {
        nextExpiry = Long.MAX_VALUE;
        for (var entries = active.values().iterator(); entries.hasNext(); ) {
            var attempt = entries.next();
            if (attempt.expires() > now) {
                nextExpiry = Math.min(nextExpiry, attempt.expires());
            } else if (attempt.owner() != null && attempt.owner().reserving()) {
                // Keep the charge refundable while admission waits. Retry at most once per clock tick.
                nextExpiry = Math.min(nextExpiry, now + 1);
            } else {
                entries.remove();
                release(attempt);
            }
        }
    }

    private void release(Active attempt) {
        for (var key : attempt.keys()) states.get(key).concurrent--;
    }

    synchronized void finish(LlmUsageStore.Key request, LlmUsageStore.Counts counts) {
        var attempt = active.remove(request);
        if (attempt == null) return;
        release(attempt);
        if (!attempt.metered() || counts == null || counts.total() == 1) return;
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
        release(attempt);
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

    private LlmQuotaStore.Refusal refusal(LlmQuotaStore.Limits limits, State state, long now, boolean metered) {
        if (metered
                && limits.dailyTokens() != null
                && state.dayTokens.compareTo(BigDecimal.valueOf(limits.dailyTokens())) >= 0)
            return new LlmQuotaStore.Refusal(
                    LlmQuotaStore.Dimension.DAILY_TOKENS, limits.dailyTokens(), reset(now, DAY));
        if (limits.rpm() != null && state.requests >= limits.rpm())
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.RPM, limits.rpm(), reset(now, MINUTE));
        if (metered && limits.tpm() != null && state.minuteTokens.compareTo(BigDecimal.valueOf(limits.tpm())) >= 0)
            return new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.TPM, limits.tpm(), reset(now, MINUTE));
        if (limits.concurrency() != null && state.concurrent >= limits.concurrency())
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
