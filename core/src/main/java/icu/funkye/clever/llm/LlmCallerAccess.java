package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.DataPlaneAuthenticationSnapshot;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.net.InetAddress;
import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Shared data-plane authorization for model discovery and each outbound LLM attempt. */
public final class LlmCallerAccess {
    private final AuthService auth;
    private final LlmCallerStore store;
    private final LlmRegistry registry;
    private final LlmProviderAccountStore providerAccounts;
    private final LlmOidcCallers oidcCallers;
    private final UpstreamTargetPolicy targets;
    private final LlmClientIp sourceIp;
    private final java.util.function.Supplier<DataPlaneAuthenticationSnapshot> authenticationSnapshots;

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
        this(auth, store, targets, oidcCallers, registry, providerAccounts, LlmClientIp.DIRECT);
    }

    public static LlmCallerAccess fromSystem(
            AuthService auth,
            LlmCallerStore store,
            UpstreamTargetPolicy targets,
            LlmOidcCallers oidcCallers,
            LlmRegistry registry,
            LlmProviderAccountStore providerAccounts) {
        return new LlmCallerAccess(
                auth, store, targets, oidcCallers, registry, providerAccounts, LlmClientIp.fromSystem());
    }

    public static LlmCallerAccess fromSystem(
            AuthService auth,
            LlmCallerStore store,
            UpstreamTargetPolicy targets,
            LlmOidcCallers oidcCallers,
            LlmRegistry registry,
            LlmProviderAccountStore providerAccounts,
            java.util.function.Supplier<DataPlaneAuthenticationSnapshot> snapshots) {
        return new LlmCallerAccess(
                auth, store, targets, oidcCallers, registry, providerAccounts, LlmClientIp.fromSystem(), snapshots);
    }

    LlmCallerAccess(
            AuthService auth,
            LlmCallerStore store,
            UpstreamTargetPolicy targets,
            LlmOidcCallers oidcCallers,
            LlmRegistry registry,
            LlmProviderAccountStore providerAccounts,
            LlmClientIp sourceIp) {
        this(auth, store, targets, oidcCallers, registry, providerAccounts, sourceIp, null);
    }

    private LlmCallerAccess(
            AuthService auth,
            LlmCallerStore store,
            UpstreamTargetPolicy targets,
            LlmOidcCallers oidcCallers,
            LlmRegistry registry,
            LlmProviderAccountStore providerAccounts,
            LlmClientIp sourceIp,
            java.util.function.Supplier<DataPlaneAuthenticationSnapshot> authenticationSnapshots) {
        this.auth = auth;
        this.authenticationSnapshots = authenticationSnapshots;
        this.providerAccounts = providerAccounts;
        this.oidcCallers = oidcCallers;
        this.store = store;
        this.registry = registry;
        this.targets = targets;
        this.sourceIp = sourceIp;
    }

    UpstreamTargetPolicy targetPolicy() {
        return targets;
    }

    public List<LlmCallerStore.Alias> discover(GatewayRequest request) throws Exception {
        return discover(verify(request));
    }

    List<LlmCallerStore.Alias> discover(Caller caller) throws AuthenticationException, SQLException {
        var record = caller.current();
        return store.discover(record.jti(), team(record));
    }

    Caller verify(GatewayRequest request) throws AuthenticationException {
        return new Caller(oidcCallers.verify(request, auth, authenticationSnapshots), sourceIp.resolve(request));
    }

    List<LlmCallerStore.Alias> reachableModels(Caller caller) throws AuthenticationException, SQLException {
        return discover(caller).stream()
                .filter(alias -> alias.networks().allows(caller.address()))
                .toList();
    }

    record Caller(AuthService.ApiCaller identity, InetAddress address) {
        String credentialId() {
            return identity.credentialId();
        }

        Set<String> teams() {
            return identity.teams();
        }

        String cacheIdentity() {
            return identity.cacheIdentity();
        }

        String localTokenOwner() {
            return identity.localTokenOwner();
        }

        ApiTokenRecord current() throws AuthenticationException {
            return identity.current();
        }
    }

    public <T> T invoke(GatewayRequest request, String alias, Dispatch<T> transport) throws Exception {
        return invoke(verify(request), alias, transport);
    }

    <T> T invoke(Caller caller, String alias, Dispatch<T> transport) throws Exception {
        return dispatch(caller, candidates(caller, alias).getFirst(), transport);
    }

    List<LlmRegistry.Route> candidates(Caller caller, String alias) throws Exception {
        var routes = store.candidates(caller.credentialId(), singleTeam(caller.teams()), alias);
        if (routes.isEmpty()) {
            caller.current();
            throw new Denied();
        }
        var allowed = routes.stream()
                .filter(route -> route.networks().allows(caller.address()))
                .toList();
        if (allowed.isEmpty()) {
            caller.current();
            throw new IpRestricted();
        }
        return allowed;
    }

    LlmCallerStore.PassthroughMount passthroughMount(Caller caller, String host, String path)
            throws AuthenticationException, SQLException {
        return store.passthroughMount(team(caller.current()), host, path).orElse(null);
    }

    LlmRegistry.ChatPolicy chatPolicy(LlmRegistry.Route route) throws SQLException {
        return registry == null
                ? LlmRegistry.ChatPolicy.DISABLED
                : registry.chatPolicy(route.teamId(), route.modelId());
    }

    LlmRegistry.Route semanticEmbeddingRoute(Caller caller, String team, String modelId) throws Exception {
        return semanticAuxiliaryRoute(
                caller, team, modelId, LlmRegistry.Capability.EMBEDDINGS, route -> "openai".equals(route.adapter()));
    }

    LlmRegistry.Route semanticClassifierRoute(Caller caller, String team, LlmNativeClassifier.Settings input)
            throws Exception {
        return semanticAuxiliaryRoute(
                caller,
                team,
                input.modelId(),
                LlmRegistry.Capability.SEMANTIC_CLASSIFIER,
                route -> input.backend().adapter.equals(route.adapter())
                        && LlmNativeClassifier.supportsModel(route.adapter(), route.providerModel()));
    }

    private LlmRegistry.Route semanticAuxiliaryRoute(
            Caller caller,
            String team,
            String modelId,
            LlmRegistry.Capability capability,
            java.util.function.Predicate<LlmRegistry.Route> allowed)
            throws Exception {
        if (registry == null || !team.equals(singleTeam(caller.teams()))) return null;
        var model = registry.model(team, modelId).orElse(null);
        if (model == null
                || !team.equals(model.teamId())
                || !modelId.equals(model.id())
                || !model.enabled()
                || model.capability() != capability) return null;
        try {
            return candidates(caller, model.name()).stream()
                    .filter(route -> modelId.equals(route.modelId())
                            && route.capability() == capability
                            && route.priority() == 0
                            && (route.health() == null
                                    || !route.health().phase().blocked()))
                    .filter(allowed)
                    .findFirst()
                    .orElse(null);
        } catch (IpRestricted restricted) {
            return null;
        }
    }

    Map<String, LlmRoutingSignal> routingSignals(
            List<LlmRegistry.Route> routes, LlmRoutingSignal.Kind kind, boolean streaming) throws SQLException {
        return store.routingSignals(routes, kind, streaming);
    }

    LlmHealthStore healthStore() {
        return store.healthStore();
    }

    <T> T dispatch(Caller caller, LlmRegistry.Route route, Dispatch<T> transport) throws Exception {
        String id = caller.credentialId();
        return store.dispatchGranted(
                id,
                route,
                null,
                caller.localTokenOwner(),
                targets,
                () -> recheck(caller, route),
                (model, adapter, uri, key) -> {
                    requireSource(caller, model.networks());
                    return transport.send(id, model, adapter, uri, key);
                });
    }

    LlmProviderAccountStore.Plan providerAccounts(LlmRegistry.Route route) throws SQLException {
        return providerAccounts == null || !LlmProviderAccountStore.supports(route.adapter())
                ? new LlmProviderAccountStore.Plan(false, List.of())
                : providerAccounts.plan(route);
    }

    <T> T dispatchAccount(
            Caller caller, LlmRegistry.Route route, LlmProviderAccountStore.Selection account, Dispatch<T> transport)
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
                (model, adapter, uri, secret) -> {
                    requireSource(caller, model.networks());
                    return LlmProviderThrottle.inspectOpenAi(
                            adapter, () -> transport.send(id, model, adapter, uri, secret));
                });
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

    void recheck(Caller caller, LlmRegistry.Route route) throws AuthenticationException {
        if (!route.teamId().equals(team(caller.current()))) throw new Denied();
        requireSource(caller, route.networks());
    }

    private static void requireSource(Caller caller, LlmModelNetworks networks) {
        if (!networks.allows(caller.address())) throw new IpRestricted();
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

    public static class Denied extends RuntimeException {
        public Denied() {
            super("Model access denied");
        }
    }

    static final class IpRestricted extends Denied {}
}
