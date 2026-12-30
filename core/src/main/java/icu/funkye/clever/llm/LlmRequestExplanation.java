package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestBinding;
import org.slf4j.LoggerFactory;

import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Bounded routing observations and the result of any enforced output stream. */
final class LlmRequestExplanation {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(LlmRequestExplanation.class);
    private static final int MAX_SKIPS = 12;
    private static final RequestBinding<LlmRequestExplanation> CURRENT = new RequestBinding<>();

    private final String requestId;
    private final LlmUsageStore store;
    private final List<LlmUsageStore.RouteSkip> skips = new ArrayList<>();
    private final List<LlmUsageStore.RouteAttemptFailure> attemptFailures = new ArrayList<>();
    private LlmUsageStore.ExplanationOwner owner;
    private String auditSubject;
    private String alias;
    private String strategy;
    private String reason;
    private boolean guardedStream;

    LlmRequestExplanation(String requestId, LlmUsageStore store) {
        this.requestId = requestId;
        this.store = store;
    }

    String requestId() {
        return requestId;
    }

    <T> T call(java.util.concurrent.Callable<T> action) throws Exception {
        return CURRENT.call(this, action);
    }

    static LlmRequestExplanation currentOrNull() {
        return CURRENT.current();
    }

    static LlmRequestExplanation current() {
        var value = currentOrNull();
        if (value == null) throw new java.util.NoSuchElementException();
        return value;
    }

    static LlmRequestExplanation observeGuardedStream() {
        var explanation = currentOrNull();
        if (explanation == null) return null;
        explanation.guardedStream = true;
        return explanation;
    }

    static void authenticated(LlmCallerAccess.Caller caller) {
        var explanation = currentOrNull();
        if (explanation == null) return;
        // Local token owners are verified against the identity store. OIDC uses its
        // configured internal caller ID, without copying the external JWT subject.
        explanation.auditSubject =
                caller.localTokenOwner() == null ? "llm-caller:" + caller.credentialId() : caller.localTokenOwner();
    }

    void caller(LlmCallerAccess.Caller caller) {
        String scope;
        try {
            scope = LlmCallerAccess.singleTeam(caller.teams());
        } catch (LlmCallerAccess.Denied e) {
            return;
        }
        var identity = caller.cacheIdentity();
        owner = new LlmUsageStore.ExplanationOwner(
                scope, caller.credentialId(), identityKey(caller), identity != null && identity.startsWith("local:"));
    }

    String auditSubject() {
        return auditSubject;
    }

    static String identityKey(LlmCallerAccess.Caller caller) {
        String identity = caller.cacheIdentity();
        return identity == null ? null : StableKeyHash.sha256(identity);
    }

    void alias(String name) {
        alias = name;
    }

    void strategy(String value) {
        strategy = value;
    }

    static void failure(String code) {
        var explanation = currentOrNull();
        if (explanation != null) explanation.reason = code;
    }

    static String throttleReason(OpenAiApi.Failure failure) {
        return failure.quotaExhausted ? "upstream_quota_exhausted" : "upstream_rate_limited";
    }

    void skip(LlmRegistry.Route route, String code) {
        if (skips.size() >= MAX_SKIPS) return;
        var skip = new LlmUsageStore.RouteSkip(route.providerId(), code);
        if (!skips.contains(skip)) skips.add(skip);
    }

    List<LlmRegistry.Route> filterHealthy(List<LlmRegistry.Route> routes) {
        for (var route : routes) {
            var health = route.health();
            if (health == null || health.phase() == null || !health.phase().blocked()) continue;
            // Preserve the diagnostic order and skip cap when several kinds of failure coexist.
            var kept = filter(
                    routes,
                    r -> r.health() == null || r.health().phase() != LlmHealthStore.Phase.COOLDOWN,
                    "target_cooldown");
            kept = filter(
                    kept,
                    r -> r.health() == null || r.health().phase() != LlmHealthStore.Phase.RECOVERING,
                    "target_recovery_in_progress");
            return filter(
                    kept,
                    r -> r.health() == null || r.health().phase() != LlmHealthStore.Phase.UNHEALTHY,
                    "target_background_unhealthy");
        }
        return List.copyOf(routes);
    }

    List<LlmRegistry.Route> filter(List<LlmRegistry.Route> routes, Predicate<LlmRegistry.Route> eligible, String code) {
        // Most eligible pools pass every check. Copy only on the first exclusion.
        ArrayList<LlmRegistry.Route> kept = null;
        int index = 0;
        for (var route : routes) {
            if (!eligible.test(route)) {
                if (kept == null) {
                    kept = new ArrayList<>(routes.size());
                    for (int i = 0; i < index; i++) kept.add(routes.get(i));
                }
                skip(route, code);
            } else if (kept != null) {
                kept.add(route);
            }
            index++;
        }
        return List.copyOf(kept == null ? routes : kept);
    }

    void attemptFailure(int ordinal, Exception failure) {
        if (attemptFailures.size() >= MAX_SKIPS) return;
        String code;
        if (failure instanceof OpenAiApi.Failure upstream) {
            code = switch (upstream.upstreamStatus) {
                case 429 -> throttleReason(upstream);
                case 503, 529 -> "upstream_overloaded";
                default -> "upstream_error";
            };
        } else if (LlmRetryPolicy.preDispatchFailure(failure)) code = "upstream_connect_failed";
        else if (failure instanceof HttpTimeoutException) code = "upstream_timeout";
        else code = "upstream_error";
        attemptFailures.add(new LlmUsageStore.RouteAttemptFailure(ordinal, code));
    }

    void skipRemaining(List<LlmRegistry.Route> routes, int from, String code) {
        routes.subList(from, routes.size()).forEach(route -> skip(route, code));
    }

    void save(GatewayResponse response) {
        if (store == null || owner == null) return;
        var cache = response.headers().get("x-clever-cache");
        String statusReason;
        if (response.status() != 200) statusReason = reason == null ? "other_error" : reason;
        else if (response.streaming() && guardedStream) statusReason = LlmUsageStore.GUARDED_STREAM_PENDING;
        else if ("hit".equals(cache)) statusReason = "cache_hit";
        else if ("semantic-hit".equals(cache)) statusReason = "semantic_cache_hit";
        else statusReason = response.streaming() ? "stream_opened" : "completed";
        try {
            store.saveExplanation(
                    requestId,
                    owner,
                    new LlmUsageStore.RouteExplanation(
                            alias, strategy, response.status(), statusReason, skips, attemptFailures));
        } catch (SQLException | RuntimeException e) {
            LOG.warn("LLM routing explanation could not be stored");
        }
    }

    void finishGuardedStream(LlmUsageStore.GuardedStreamOutcome outcome) {
        if (store == null || owner == null) return;
        try {
            store.finishGuardedStreamExplanation(owner, requestId, outcome);
        } catch (SQLException | RuntimeException e) {
            LOG.warn("LLM guarded stream explanation could not be completed");
        }
    }
}
