package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Replica-local spend holds; durable settlement remains asynchronous. */
final class LlmLocalBudgetAdmission {
    private static final int MAX_ACTIVE = 8192;
    private static final int MAX_COUNTERS = 65_536;

    private record Key(String team, String kind, String target) {}

    private static final class State {
        long start, reset;
        LlmSpendStore.Currency currency;
        BigDecimal charged;

        State(long start, long reset, LlmSpendStore.Currency currency, BigDecimal charged) {
            this.start = start;
            this.reset = reset;
            this.currency = currency;
            this.charged = charged;
        }
    }

    private record Entry(
            Key key,
            LlmSpendStore.Currency currency,
            BigDecimal limit,
            LlmSpendStore.Period period,
            String timezone,
            long baselineStart,
            BigDecimal baseline,
            LlmSpendStore.Scope scope,
            boolean conditional) {}

    private record Reservation(
            List<Key> keys, long started, long expires, LlmSpendStore.Price price, LlmRoutingSignal.Kind kind) {}

    private final Map<Key, State> states = new HashMap<>();
    private final Map<LlmUsageStore.Key, Reservation> active = new HashMap<>();

    synchronized boolean begin(
            JdbcLlmBudgetSnapshot snapshot,
            LlmUsageStore.Key request,
            String caller,
            LlmRegistry.Model model,
            LlmSpendStore.Pricing pricing,
            LlmRoutingSignal.Kind kind,
            long now,
            long leaseMillis) {
        if (active.containsKey(request)) return false;
        var entries = entries(snapshot, caller, model);
        if (entries.isEmpty()) return true;
        active.values().removeIf(item -> item.expires() <= now);
        if (active.size() >= MAX_ACTIVE) throw new IllegalStateException("Local LLM budget tracking is full");
        var price = pricing == null ? null : pricing.price();
        if (kind == LlmRoutingSignal.Kind.FUN_ASR && price != null && price.audioPerSecond() == null) price = null;
        var selected = new ArrayList<Key>();
        for (var entry : entries) {
            var window = entry.period().window(now, entry.timezone());
            if (entry.limit().signum() == 0) throw exceeded(entry, window, now);
            if (price == null || price.currency() != entry.currency()) throw priceRequired(entry);
            var state = state(entry, window);
            boolean teamUtc = entry.scope() == null
                    && !entry.conditional()
                    && entry.period().isUtcDay(entry.timezone());
            if ((!teamUtc && state.charged.compareTo(entry.limit()) >= 0)
                    || state.charged.add(price.hold()).compareTo(entry.limit()) > 0) throw exceeded(entry, window, now);
            selected.add(entry.key());
        }
        for (var key : selected)
            states.get(key).charged = states.get(key).charged.add(price.hold());
        active.put(request, new Reservation(List.copyOf(selected), now, Math.addExact(now, leaseMillis), price, kind));
        return true;
    }

    synchronized void finish(
            LlmUsageStore.Key request, LlmUsageStore.Counts counts, Long audioMillis, boolean refundable) {
        var reservation = active.remove(request);
        if (reservation == null) return;
        var price = reservation.price();
        BigDecimal actual =
                switch (reservation.kind()) {
                    case FUN_ASR -> price.estimateAudio(audioMillis);
                    case IMAGE_GENERATION, IMAGE_EDITING, TRANSCRIPTION, TRANSLATION -> null;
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
        if (actual == null && !refundable) return;
        BigDecimal delta = (actual == null ? BigDecimal.ZERO : actual).subtract(price.hold());
        for (var key : reservation.keys()) {
            var state = states.get(key);
            if (state != null && state.start <= reservation.started() && reservation.started() < state.reset)
                state.charged = state.charged.add(delta);
        }
    }

    synchronized void cancel(LlmUsageStore.Key request) {
        finish(request, null, null, true);
    }

    private State state(Entry entry, LlmSpendStore.Window window) {
        var current = states.get(entry.key());
        BigDecimal baseline = entry.baselineStart() == window.startsAtMs() ? entry.baseline() : BigDecimal.ZERO;
        if (current == null || current.start != window.startsAtMs() || current.currency != entry.currency()) {
            if (current == null && states.size() >= MAX_COUNTERS) {
                states.entrySet().removeIf(item -> item.getValue().reset <= window.startsAtMs());
                if (states.size() >= MAX_COUNTERS)
                    throw new IllegalStateException("Local LLM budget counters are full");
            }
            current = new State(window.startsAtMs(), window.resetsAtMs(), entry.currency(), baseline);
            states.put(entry.key(), current);
        } else current.charged = current.charged.max(baseline);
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
                    team.totals().charged(),
                    null,
                    false));
        }
        for (var scope : LlmSpendStore.Scope.values()) {
            String target = scope == LlmSpendStore.Scope.CALLER ? caller : model.providerId();
            String hash = StableKeyHash.sha256(target);
            var scoped = snapshot.scoped().get(new JdbcLlmBudgetSnapshot.ScopedKey(model.teamId(), scope, hash));
            if (scoped == null || scoped.budget().enforcement() != LlmSpendStore.Enforcement.BLOCK) continue;
            var b = scoped.budget();
            result.add(new Entry(
                    new Key(model.teamId(), scope.name(), hash),
                    b.currency(),
                    b.limit(),
                    b.period(),
                    b.timezone(),
                    scoped.startsAtMs(),
                    scoped.totals().charged(),
                    scope,
                    false));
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
                    state.totals().charged(),
                    null,
                    true));
        }
        return result;
    }

    private static LlmSpendStore.Exceeded exceeded(Entry entry, LlmSpendStore.Window window, long now) {
        long wait = (window.resetsAtMs() - now + 999) / 1000;
        return entry.conditional()
                ? LlmSpendStore.Exceeded.conditional(wait, entry.period(), window.resetsAtMs())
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
