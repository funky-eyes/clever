package icu.funkye.clever.llm;

import icu.funkye.clever.llm.LlmRegistry.Route;
import icu.funkye.clever.llm.LlmRegistry.RoutingStrategy;
import icu.funkye.clever.persistence.StableKeyHash;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

/** Orders targets after protocol eligibility and before the per-attempt registry and quota gates. */
final class LlmTargetSelection {
    static final String SESSION_HEADER = "X-Clever-Session-ID";
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9._~-]{1,128}");
    private static final int MAX_SCHEDULES = 4096;

    private record Member(String providerId, int weight) {}

    private record Pool(String modelId, long version, List<Member> members) {}

    private record ScoredRoute(Route route, double score) {}

    // Round-robin state belongs to one replica and one versioned set of compatible targets.
    private final LinkedHashMap<Pool, int[]> scores = new LinkedHashMap<>(16, 0.75f, true);

    List<Route> order(List<Route> routes, String callerId, List<String> sessionHeaders) {
        if (routes.isEmpty() || routes.getFirst().strategy() == RoutingStrategy.FAILOVER) return routes;
        if (routes.getFirst().strategy() == RoutingStrategy.CONSISTENT_HASH && !sessionHeaders.isEmpty()) {
            if (sessionHeaders.size() != 1
                    || !SESSION_ID.matcher(sessionHeaders.getFirst()).matches())
                throw OpenAiApi.Failure.invalid(null, "Expected one valid X-Clever-Session-ID.");
            if (routes.size() == 1) return routes;
            return rendezvous(routes, callerId, sessionHeaders.getFirst());
        }
        if (routes.size() <= 1) return routes;
        int selected = weightedRoundRobin(routes);
        if (selected == 0) return routes;
        var ordered = new ArrayList<>(routes);
        ordered.addFirst(ordered.remove(selected));
        return ordered;
    }

    private synchronized int weightedRoundRobin(List<Route> routes) {
        var first = routes.getFirst();
        var pool = new Pool(
                first.modelId(),
                first.modelVersion(),
                routes.stream()
                        .map(route -> new Member(route.providerId(), route.weight()))
                        .toList());
        var current = scores.computeIfAbsent(pool, ignored -> new int[routes.size()]);
        if (scores.size() > MAX_SCHEDULES) scores.pollFirstEntry();
        int selected = 0;
        int total = 0;
        for (int i = 0; i < routes.size(); i++) {
            int weight = routes.get(i).weight();
            total += weight;
            current[i] += weight;
            if (current[i] > current[selected]) selected = i;
        }
        current[selected] -= total;
        return selected;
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
