package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/** Shared data-plane authorization for model discovery and each outbound LLM attempt. */
public final class LlmCallerAccess {
    private final AuthService auth;
    private final LlmCallerStore store;
    private final LlmRegistry registry;
    private final LlmProviderAccountStore providerAccounts;
    private final LlmOidcCallers oidcCallers;
    private final UpstreamTargetPolicy targets;

    public LlmCallerAccess(AuthService auth, LlmCallerStore store, UpstreamTargetPolicy targets) {
        this(auth, store, targets, LlmOidcCallers.disabled());
    }

    public LlmCallerAccess(
            AuthService auth, LlmCallerStore store, UpstreamTargetPolicy targets, LlmOidcCallers oidcCallers) {
        this(auth, store, targets, oidcCallers, store instanceof LlmRegistry registered ? registered : null);
    }

    public LlmCallerAccess(
            AuthService auth,
            LlmCallerStore store,
            UpstreamTargetPolicy targets,
            LlmOidcCallers oidcCallers,
            LlmRegistry registry) {
        this(auth, store, targets, oidcCallers, registry, null);
    }

    public LlmCallerAccess(
            AuthService auth,
            LlmCallerStore store,
            UpstreamTargetPolicy targets,
            LlmOidcCallers oidcCallers,
            LlmRegistry registry,
            LlmProviderAccountStore providerAccounts) {
        this.auth = auth;
        this.providerAccounts = providerAccounts;
        this.oidcCallers = oidcCallers;
        this.store = store;
        this.registry = registry;
        this.targets = targets;
    }

    UpstreamTargetPolicy targetPolicy() {
        return targets;
    }

    public List<LlmCallerStore.Alias> discover(GatewayRequest request) throws Exception {
        return discover(verify(request));
    }

    List<LlmCallerStore.Alias> discover(AuthService.ApiCaller caller) throws AuthenticationException, SQLException {
        var record = caller.current();
        return store.discover(record.jti(), team(record));
    }

    AuthService.ApiCaller verify(GatewayRequest request) throws AuthenticationException {
        return oidcCallers.verify(request, auth);
    }

    public <T> T invoke(GatewayRequest request, String alias, Dispatch<T> transport) throws Exception {
        return invoke(verify(request), alias, transport);
    }

    <T> T invoke(AuthService.ApiCaller caller, String alias, Dispatch<T> transport) throws Exception {
        return dispatch(caller, candidates(caller, alias).getFirst(), transport);
    }

    List<LlmRegistry.Route> candidates(AuthService.ApiCaller caller, String alias) throws Exception {
        var routes = store.candidates(caller.credentialId(), singleTeam(caller.teams()), alias);
        if (routes.isEmpty()) {
            caller.current();
            throw new Denied();
        }
        return routes;
    }

    LlmRegistry.ChatPolicy chatPolicy(LlmRegistry.Route route) throws SQLException {
        return registry == null
                ? LlmRegistry.ChatPolicy.DISABLED
                : registry.chatPolicy(route.teamId(), route.modelId());
    }

    LlmRegistry.Route semanticEmbeddingRoute(AuthService.ApiCaller caller, String team, String modelId)
            throws Exception {
        if (registry == null || !team.equals(singleTeam(caller.teams()))) return null;
        var embedding = registry.model(team, modelId).orElse(null);
        if (embedding == null
                || !team.equals(embedding.teamId())
                || !modelId.equals(embedding.id())
                || !embedding.enabled()
                || embedding.capability() != LlmRegistry.Capability.EMBEDDINGS) return null;
        return candidates(caller, embedding.name()).stream()
                .filter(route -> modelId.equals(route.modelId())
                        && route.capability() == LlmRegistry.Capability.EMBEDDINGS
                        && route.priority() == 0
                        && "openai".equals(route.adapter())
                        && (route.health() == null || !route.health().phase().blocked()))
                .findFirst()
                .orElse(null);
    }

    Map<String, LlmRoutingSignal> routingSignals(
            List<LlmRegistry.Route> routes, LlmRoutingSignal.Kind kind, boolean streaming) throws SQLException {
        return store.routingSignals(routes, kind, streaming);
    }

    LlmHealthStore healthStore() {
        return store.healthStore();
    }

    <T> T dispatch(AuthService.ApiCaller caller, LlmRegistry.Route route, Dispatch<T> transport) throws Exception {
        String id = caller.credentialId();
        return store.dispatchGranted(
                id,
                route,
                null,
                caller.localTokenOwner(),
                targets,
                () -> recheck(caller, route),
                (model, adapter, uri, key) -> transport.send(id, model, adapter, uri, key));
    }

    LlmProviderAccountStore.Plan providerAccounts(LlmRegistry.Route route) throws SQLException {
        return providerAccounts == null || !LlmProviderAccountStore.supports(route.adapter())
                ? new LlmProviderAccountStore.Plan(false, List.of())
                : providerAccounts.plan(route);
    }

    <T> T dispatchAccount(
            AuthService.ApiCaller caller,
            LlmRegistry.Route route,
            LlmProviderAccountStore.Selection account,
            Dispatch<T> transport)
            throws Exception {
        if (account == null) return dispatch(caller, route, transport);
        String id = caller.credentialId();
        return store.dispatchGranted(
                id,
                route,
                account,
                caller.localTokenOwner(),
                targets,
                () -> recheck(caller, route),
                (model, adapter, uri, secret) -> LlmProviderThrottle.inspectOpenAi(
                        adapter, () -> transport.send(id, model, adapter, uri, secret)));
    }

    void accountLimited(
            LlmRegistry.Route route,
            LlmProviderAccountStore.Selection account,
            OpenAiApi.Failure failure,
            boolean pooled)
            throws SQLException {
        if (account == null) return;
        long cooldown = pooled ? Math.clamp(failure.retryAfterMs, 1_000, 300_000) : 0;
        providerAccounts.limited(route, account, cooldown, failure.quotaExhausted ? "quota_exhausted" : "rate_limited");
    }

    void recheck(AuthService.ApiCaller caller, LlmRegistry.Route route) throws AuthenticationException {
        if (!route.teamId().equals(team(caller.current()))) throw new Denied();
    }

    static String team(ApiTokenRecord token) {
        if (!(token.permissions().contains("llm.invoke") || token.permissions().contains("*"))) throw new Denied();
        return singleTeam(token.teams());
    }

    static String singleTeam(java.util.Set<String> teams) {
        if (teams == null || teams.size() > 1) throw new Denied();
        if (teams.isEmpty()) return LlmRegistry.PLATFORM;
        if (teams.contains(LlmRegistry.PLATFORM)) throw new Denied();
        return teams.iterator().next();
    }

    @FunctionalInterface
    public interface Dispatch<T> {
        T send(String credentialId, LlmRegistry.Model model, String adapter, URI endpoint, String providerSecret)
                throws Exception;
    }

    public static final class Denied extends RuntimeException {
        public Denied() {
            super("Model access denied");
        }
    }
}
