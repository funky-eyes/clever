package icu.funkye.clever.llm;

import icu.funkye.clever.llm.LlmRegistry.Route;
import icu.funkye.clever.llm.LlmRegistry.RoutingStrategy;
import icu.funkye.clever.persistence.StableKeyHash;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** Orders targets after protocol eligibility and before the per-attempt registry and quota gates. */
final class LlmTargetSelection {
    private final ReentrantLock lock = new ReentrantLock();

    static final String SESSION_HEADER = "X-Clever-Session-ID";
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9._~-]{1,128}");
    private static final int MAX_SCHEDULES = 4096;
    private static final Comparator<Route> TIER_ORDER =
            Comparator.comparingInt(Route::priorityTier).reversed();

    private record Member(String providerId, int weight) {}

    private record Pool(String modelId, long version, List<Member> members, int total, int hash) {
        boolean matches(List<Route> routes) {
            var first = routes.getFirst();
            if (version != first.modelVersion()
                    || !Objects.equals(modelId, first.modelId())
                    || members.size() != routes.size()) return false;
            for (int i = 0; i < members.size(); i++) {
                var member = members.get(i);
                var route = routes.get(i);
                if (member.weight() != route.weight() || !Objects.equals(member.providerId(), route.providerId()))
                    return false;
            }
            return true;
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private record ScoredRoute(Route route, double score) {}

    // Round-robin state belongs to one replica and one versioned set of compatible targets.
    private final LinkedHashMap<Pool, int[]> scores = new LinkedHashMap<>(16, 0.75f, true);

    // Only immutable keys, never routes or scores. Collisions and concurrent replacements just cost a key rebuild.
    private final AtomicReferenceArray<Pool> recentPools = new AtomicReferenceArray<>(1024);

    List<Route> order(List<Route> routes, String callerId, List<String> sessionHeaders) {
        return order(routes, callerId, sessionHeaders, Map.of(), 0, 0);
    }

    List<Route> order(
            List<Route> routes,
            String callerId,
            List<String> sessionHeaders,
            Map<String, LlmRoutingSignal> signals,
            long input,
            long output) {
        if (routes.isEmpty()) return routes;
        var strategy = routes.getFirst().strategy();
        if (strategy.usesSignals()) return scored(routes, signals, input, output);
        int tierId = routes.getFirst().priorityTier();
        boolean singleTier = true;
        for (var route : routes) {
            if (route.priorityTier() != tierId) {
                singleTier = false;
                break;
            }
        }
        if (strategy == RoutingStrategy.FAILOVER)
            return singleTier
                    ? List.copyOf(routes)
                    : routes.stream().sorted(TIER_ORDER).toList();
        if (singleTier) return orderTier(List.copyOf(routes), strategy, callerId, sessionHeaders);
        var tiers = new java.util.TreeMap<Integer, List<Route>>(Comparator.reverseOrder());
        for (var route : routes)
            tiers.computeIfAbsent(route.priorityTier(), ignored -> new ArrayList<>())
                    .add(route);
        var ordered = new ArrayList<Route>(routes.size());
        for (var tier : tiers.values()) ordered.addAll(orderTier(tier, strategy, callerId, sessionHeaders));
        return ordered;
    }

    static String sessionId(List<String> headers) {
        if (headers.size() != 1 || !SESSION_ID.matcher(headers.getFirst()).matches())
            throw OpenAiApi.Failure.invalid(null, "Expected one valid X-Clever-Session-ID.");
        return headers.getFirst();
    }

    private List<Route> orderTier(
            List<Route> routes, RoutingStrategy strategy, String callerId, List<String> sessionHeaders) {
        if (strategy == RoutingStrategy.CONSISTENT_HASH && !sessionHeaders.isEmpty()) {
            String session = sessionId(sessionHeaders);
            if (routes.size() == 1) return routes;
            return rendezvous(routes, callerId, session);
        }
        if (routes.size() <= 1) return routes;
        int selected = weightedRoundRobin(routes);
        if (selected == 0) return routes;
        var ordered = new ArrayList<>(routes);
        if (strategy == RoutingStrategy.ROUND_ROBIN
                && routes.getFirst().routingOptions().cyclic()) java.util.Collections.rotate(ordered, -selected);
        else ordered.addFirst(ordered.remove(selected));
        return ordered;
    }

    private static List<Route> scored(
            List<Route> routes, Map<String, LlmRoutingSignal> signals, long input, long output) {
        return switch (routes.getFirst().strategy()) {
            case LEAST_COST -> leastCost(routes, signals, input, output);
            case LEAST_LATENCY ->
                routes.stream()
                        .sorted(TIER_ORDER
                                .thenComparing(
                                        (Route r) -> signal(signals, r).latencyNanos(),
                                        Comparator.nullsLast(Comparator.naturalOrder()))
                                .thenComparingInt(Route::priority))
                        .toList();
            case LEAST_BUSY ->
                routes.stream()
                        .sorted(TIER_ORDER
                                .thenComparingDouble(
                                        (Route r) -> (1.0 + signal(signals, r).inFlight()) / r.weight())
                                .thenComparingInt(Route::priority))
                        .toList();
            default -> throw new IllegalArgumentException("Expected metric-based routing strategy");
        };
    }

    private static final LlmRoutingSignal MISSING_SIGNAL = new LlmRoutingSignal(null, null, 0);

    private static LlmRoutingSignal signal(Map<String, LlmRoutingSignal> signals, Route r) {
        return signals.getOrDefault(r.providerId(), MISSING_SIGNAL);
    }

    private static List<Route> leastCost(
            List<Route> routes, Map<String, LlmRoutingSignal> signals, long input, long output) {
        var priced =
                routes.stream().filter(r -> currentPrice(signals, r) != null).toList();
        if (priced.isEmpty()) throw priceUnavailable();
        var currency = currentPrice(signals, priced.getFirst()).currency();
        if (priced.stream().anyMatch(r -> currentPrice(signals, r).currency() != currency)) throw priceUnavailable();
        var workload = new LlmUsageStore.Counts(input, output, null, input + output);
        return priced.stream()
                .sorted(TIER_ORDER
                        .thenComparing((Route r) -> currentPrice(signals, r).estimate(workload))
                        .thenComparingInt(Route::priority))
                .toList();
    }

    private static LlmSpendStore.Price currentPrice(Map<String, LlmRoutingSignal> signals, Route route) {
        var quote = signal(signals, route).price();
        return quote == null || quote.version() <= 0 ? null : quote.price();
    }

    private static OpenAiApi.Failure priceUnavailable() {
        return new OpenAiApi.Failure(
                503,
                "server_error",
                "routing_price_unavailable",
                null,
                "Least-cost routing needs comparable current target prices.");
    }

    private Pool pool(List<Route> routes) {
        var first = routes.getFirst();
        int modelHash = Objects.hashCode(first.modelId());
        int slot = Math.floorMod(31 * modelHash + Objects.hashCode(first.providerId()), recentPools.length());
        var cached = recentPools.get(slot);
        if (cached != null && cached.matches(routes)) return cached;
        var members = new Member[routes.size()];
        int total = 0;
        for (int i = 0; i < routes.size(); i++) {
            var route = routes.get(i);
            members[i] = new Member(route.providerId(), route.weight());
            total += route.weight();
        }
        var snapshot = List.of(members);
        int hash = 31 * (31 * modelHash + Long.hashCode(first.modelVersion())) + snapshot.hashCode();
        var pool = new Pool(first.modelId(), first.modelVersion(), snapshot, total, hash);
        recentPools.set(slot, pool);
        return pool;
    }

    private int weightedRoundRobin(List<Route> routes) {
        var pool = pool(routes);
        lock.lock();
        try {
            var current = scores.get(pool);
            if (current == null) {
                current = new int[routes.size()];
                scores.put(pool, current);
                if (scores.size() > MAX_SCHEDULES) scores.pollFirstEntry();
            }
            int selected = 0;
            for (int i = 0; i < current.length; i++) {
                current[i] += pool.members().get(i).weight();
                if (current[i] > current[selected]) selected = i;
            }
            current[selected] -= pool.total();
            return selected;
        } finally {
            lock.unlock();
        }
    }

    private static List<Route> rendezvous(List<Route> routes, String callerId, String sessionId) {
        var callerSession = StableKeyHash.composite(callerId, sessionId);
        return routes.stream()
                .map(route -> new ScoredRoute(route, score(route, callerSession)))
                .sorted(Comparator.comparingDouble(ScoredRoute::score)
                        .thenComparing(entry -> entry.route().providerId()))
                .map(ScoredRoute::route)
                .toList();
    }

    private static double score(Route route, String callerSession) {
        // Weighted rendezvous hashing uses a stable exponentially distributed score per target.
        // Excluding row versions and priorities avoids moving unrelated sessions on a pool change.
        var modelTarget = StableKeyHash.composite(route.modelId(), route.providerId());
        var digest = StableKeyHash.composite(callerSession, modelTarget);
        long bits = Long.parseLong(digest, 0, 13, 16);
        double uniform = (bits + 0.5) * 0x1.0p-52;
        return -StrictMath.log(uniform) / route.weight();
    }
}
