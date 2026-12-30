package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/** Replica-local spend holds; durable settlement remains asynchronous. */
final class LlmLocalBudgetAdmission {
    private final ReentrantLock lock = new ReentrantLock();

    private static final int MAX_ACTIVE = 8192;
    private static final int MAX_COUNTERS = 65_536;

    private record Key(String team, String kind, String target) {}

    private static final class State {
        final long start;
        long reset;
        final LlmSpendStore.Currency currency;
        BigDecimal estimated = BigDecimal.ZERO;
        BigDecimal uncertain = BigDecimal.ZERO;
        BigDecimal reserved = BigDecimal.ZERO;

        State(long start, long reset, LlmSpendStore.Currency currency) {
            this.start = start;
            this.reset = reset;
            this.currency = currency;
        }

        boolean contains(Reservation reservation) {
            return currency == reservation.price().currency()
                    && start <= reservation.started()
                    && reservation.started() < reset;
        }

        BigDecimal charged(Entry entry, boolean preview) {
            if (entry.baselineStart() != start) return estimated.add(uncertain).add(reserved);
            var baseline = entry.baseline();
            // Only settled estimates are monotonic. Pending database holds (even expired ones)
            // can still be refunded. A local in-flight hold has not entered the write queue yet.
            // Until the first durable write begins, queued charges are still local reservations.
            var settled = estimated.max(baseline.estimated());
            if (!preview) estimated = settled;
            return settled.add(uncertain.max(baseline.uncertain()))
                    .max(baseline.charged())
                    .add(reserved);
        }
    }

    private record Entry(
            Key key,
            LlmSpendStore.Currency currency,
            BigDecimal limit,
            LlmSpendStore.Period period,
            String timezone,
            long baselineStart,
            LlmSpendStore.Totals baseline,
            LlmSpendStore.Scope scope,
            boolean conditional,
            boolean targetOnly) {}

    private record Reservation(
            List<Key> keys, long started, long expires, LlmSpendStore.Price price, LlmRoutingSignal.Kind kind) {}

    private final Map<Key, State> states = new HashMap<>();
    private final Map<LlmUsageStore.Key, Reservation> active = new HashMap<>();

    private record Waiting(Reservation reservation, BigDecimal actual) {
        BigDecimal amount() {
            return actual == null ? reservation.price().hold() : actual;
        }
    }

    private final Map<LlmUsageStore.Key, Waiting> waiting = new HashMap<>();
    private final LlmBillingHealth health;

    LlmLocalBudgetAdmission() {
        this(LlmBillingHealth.configured(Map.of()));
    }

    LlmLocalBudgetAdmission(LlmBillingHealth health) {
        this.health = health;
    }

    // Ordering is advisory only. Read the published totals and any more recent local holds.
    // Never create a counter, change a baseline or acquire a reservation while ranking candidates.
    boolean excluded(
            JdbcLlmBudgetSnapshot snapshot,
            String caller,
            LlmRegistry.Model model,
            LlmSpendStore.Pricing pricing,
            long now) {
        lock.lock();
        try {
            var price = pricing == null ? null : pricing.price();
            for (var entry : entries(snapshot, caller, model)) {
                if (entry.limit().signum() == 0) return entry.targetOnly();
                if (price == null || price.currency() != entry.currency()) return false;
                var window = entry.period().window(now, entry.timezone());
                var current = states.get(entry.key());
                if (current == null || current.start != window.startsAtMs() || current.currency != entry.currency())
                    current = new State(window.startsAtMs(), window.resetsAtMs(), entry.currency());
                if (overLimit(entry, current.charged(entry, true), price)) return entry.targetOnly();
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    private static boolean overLimit(Entry entry, BigDecimal charged, LlmSpendStore.Price price) {
        boolean teamUtc =
                entry.scope() == null && !entry.conditional() && entry.period().isUtcDay(entry.timezone());
        return (!teamUtc && charged.compareTo(entry.limit()) >= 0)
                || charged.add(price.hold()).compareTo(entry.limit()) > 0;
    }

    boolean begin(
            JdbcLlmBudgetSnapshot snapshot,
            LlmUsageStore.Key request,
            String caller,
            LlmRegistry.Model model,
            LlmSpendStore.Pricing pricing,
            LlmRoutingSignal.Kind kind,
            long now,
            long leaseMillis) {
        lock.lock();
        try {
            if (active.containsKey(request) || waiting.containsKey(request)) return false;
            var entries = entries(snapshot, caller, model);
            if (entries.isEmpty()) return true;
            // A routing lease does not end an ongoing stream. Only reclaim abandoned entries under
            // capacity pressure, retaining their uncertain cost without scanning every live request.
            if (active.size() >= MAX_ACTIVE) {
                active.values().removeIf(item -> {
                    if (item.expires() > now) return false;
                    settle(item, null, item.price().hold());
                    return true;
                });
                if (active.size() >= MAX_ACTIVE) throw new LlmBillingHealth.Unverified();
            }
            var price = pricing == null ? null : pricing.price();
            if (kind == LlmRoutingSignal.Kind.FUN_ASR && price != null && price.audioPerSecond() == null) price = null;
            var selected = new ArrayList<Key>();
            for (var entry : entries) {
                var window = entry.period().window(now, entry.timezone());
                if (entry.limit().signum() == 0) throw exceeded(entry, window, now);
                if (price == null || price.currency() != entry.currency()) throw priceRequired(entry);
                if (overLimit(entry, state(entry, window).charged(entry, false), price))
                    throw exceeded(entry, window, now);
                selected.add(entry.key());
            }
            health.requireVerified();
            long expires = Math.addExact(now, leaseMillis);
            for (var key : selected)
                states.get(key).reserved = states.get(key).reserved.add(price.hold());
            active.put(request, new Reservation(List.copyOf(selected), now, expires, price, kind));
            return true;
        } finally {
            lock.unlock();
        }
    }

    void finish(LlmUsageStore.Key request, LlmUsageStore.Counts counts, Long audioMillis, boolean refundable) {
        finish(request, counts, audioMillis, refundable, false);
    }

    void finish(
            LlmUsageStore.Key request,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            boolean refundable,
            boolean queued) {
        finish(request, counts, audioMillis, refundable, queued, LlmStreamOutcome.SUCCESS);
    }

    void finish(
            LlmUsageStore.Key request,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            boolean refundable,
            boolean queued,
            LlmStreamOutcome outcome) {
        lock.lock();
        try {
            var reservation = active.remove(request);
            if (reservation == null) return;
            var price = reservation.price();
            BigDecimal actual =
                    switch (reservation.kind()) {
                        case FUN_ASR -> price.estimateAudio(audioMillis);
                        case TRANSCRIPTION, TRANSLATION ->
                            LlmUsageStore.chargeableUpload(outcome, audioMillis)
                                    ? price.estimateAudio(audioMillis)
                                    : null;
                        case IMAGE_GENERATION, IMAGE_EDITING -> null;
                        default ->
                            counts == null
                                            || counts.estimated()
                                            || counts.input() < 0
                                            || counts.output() < 0
                                            || counts.cached() != null
                                                    && (counts.cached() < 0 || counts.cached() > counts.input())
                                    ? null
                                    : price.estimate(counts);
                    };
            if (actual == null && refundable) actual = BigDecimal.ZERO;
            var hold = price.hold();
            if (queued && (actual == null || actual.signum() > 0)) {
                var pending = new Waiting(reservation, actual);
                waiting.put(request, pending);
                // Missing usage keeps its original hold. Known usage replaces the hold immediately.
                var delta = pending.amount().subtract(hold);
                if (delta.signum() != 0) {
                    for (var key : reservation.keys()) {
                        var state = states.get(key);
                        if (state != null && state.contains(reservation)) state.reserved = state.reserved.add(delta);
                    }
                }
            } else {
                settle(reservation, actual, hold);
            }
        } finally {
            lock.unlock();
        }
    }

    // From the first JDBC attempt onward a transaction may already have committed, even if
    // its acknowledgement was lost. Keep the local estimate, but stop adding it to peer reads.
    void writing(LlmUsageStore.Key key) {
        lock.lock();
        try {
            var pending = waiting.remove(key);
            if (pending != null) settle(pending.reservation(), pending.actual(), pending.amount());
        } finally {
            lock.unlock();
        }
    }

    private void settle(Reservation reservation, BigDecimal actual, BigDecimal hold) {
        for (var key : reservation.keys()) {
            var state = states.get(key);
            if (state == null || !state.contains(reservation)) continue;
            state.reserved = state.reserved.subtract(hold);
            if (actual == null) state.uncertain = state.uncertain.add(hold);
            else state.estimated = state.estimated.add(actual);
        }
    }

    void cancel(LlmUsageStore.Key request) {
        lock.lock();
        try {
            finish(request, null, null, true);
        } finally {
            lock.unlock();
        }
    }

    private State state(Entry entry, LlmSpendStore.Window window) {
        var current = states.get(entry.key());
        if (current == null || current.start != window.startsAtMs() || current.currency != entry.currency()) {
            if (current == null && states.size() >= MAX_COUNTERS) {
                states.entrySet().removeIf(item -> item.getValue().reset <= window.startsAtMs());
                if (states.size() >= MAX_COUNTERS)
                    throw new IllegalStateException("Local LLM budget counters are full");
            }
            var next = new State(window.startsAtMs(), window.resetsAtMs(), entry.currency());
            // A calendar edit may move the start without releasing reservations in the new window.
            if (current != null && next.start < current.reset) {
                for (var item : active.values()) {
                    if (item.keys().contains(entry.key()) && next.contains(item))
                        next.reserved = next.reserved.add(item.price().hold());
                }
                for (var pending : waiting.values()) {
                    var item = pending.reservation();
                    if (item.keys().contains(entry.key()) && next.contains(item))
                        next.reserved = next.reserved.add(pending.amount());
                }
            }
            current = next;
            states.put(entry.key(), current);
        } else current.reset = window.resetsAtMs();
        return current;
    }

    private static List<Entry> entries(JdbcLlmBudgetSnapshot snapshot, String caller, LlmRegistry.Model model) {
        var result = new ArrayList<Entry>();
        var team = snapshot.teams().get(model.teamId());
        if (team != null && team.budget().limit() != null) {
            var b = team.budget();
            result.add(new Entry(
                    new Key(model.teamId(), "team", ""),
                    b.currency(),
                    b.limit(),
                    b.period(),
                    b.timezone(),
                    team.startsAtMs(),
                    team.totals(),
                    null,
                    false,
                    false));
        }
        if (!snapshot.scoped().isEmpty()) {
            for (var scope : LlmSpendStore.Scope.values()) {
                String target =
                        switch (scope) {
                            case CALLER -> caller;
                            case PROVIDER -> model.providerId();
                            case MEMBER -> model.selectedMemberId();
                        };
                if (target == null) continue;
                String hash = StableKeyHash.sha256(target);
                var key = new JdbcLlmBudgetSnapshot.ScopedKey(model.teamId(), scope, hash);
                var policy = scope == LlmSpendStore.Scope.MEMBER
                        ? new JdbcLlmBudgetSnapshot.ScopedKey(
                                model.teamId(), scope, StableKeyHash.sha256(model.teamId()))
                        : key;
                var scoped = snapshot.scoped().get(policy);
                if (scoped == null || scoped.budget().enforcement() != LlmSpendStore.Enforcement.BLOCK) continue;
                var b = scoped.budget();
                result.add(new Entry(
                        new Key(model.teamId(), scope.name(), hash),
                        b.currency(),
                        b.limit(),
                        b.period(),
                        b.timezone(),
                        scoped.startsAtMs(),
                        snapshot.members().getOrDefault(key, scoped.totals()),
                        scope,
                        false,
                        scope == LlmSpendStore.Scope.PROVIDER));
            }
        }
        for (var state : snapshot.conditional().getOrDefault(model.teamId(), List.of())) {
            var b = state.budget();
            if (!b.selectors().matches(caller, model)) continue;
            var terms = b.terms();
            result.add(new Entry(
                    new Key(model.teamId(), "conditional", b.id()),
                    terms.currency(),
                    terms.limit(),
                    terms.period(),
                    terms.timezone(),
                    state.startsAtMs(),
                    state.totals(),
                    null,
                    true,
                    b.selectors().targetOnly(model)));
        }
        // A target denial may advance routing only after all request-wide checks pass.
        result.sort(Comparator.comparing(Entry::targetOnly));
        return result;
    }

    private static LlmSpendStore.Exceeded exceeded(Entry entry, LlmSpendStore.Window window, long now) {
        long wait = (window.resetsAtMs() - now + 999) / 1000;
        return entry.conditional()
                ? LlmSpendStore.Exceeded.conditional(wait, entry.period(), window.resetsAtMs(), entry.targetOnly())
                : new LlmSpendStore.Exceeded(wait, entry.scope(), entry.period(), window.resetsAtMs());
    }

    private static LlmSpendStore.PriceRequired priceRequired(Entry entry) {
        return entry.conditional()
                ? LlmSpendStore.PriceRequired.conditional()
                : entry.scope() == null
                        ? new LlmSpendStore.PriceRequired()
                        : new LlmSpendStore.PriceRequired(entry.scope());
    }
}
