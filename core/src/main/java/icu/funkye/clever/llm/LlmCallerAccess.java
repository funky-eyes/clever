package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.DataPlaneAuthenticationSnapshot;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.snapshot.BoundedSnapshot;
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
    private java.util.function.Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> llmSnapshots;
    private LlmAsyncUsageStore asyncUsage;
    private final LlmLocalAccountCooldowns accountCooldowns = new LlmLocalAccountCooldowns();
    private final LlmLocalHealthStore localHealth = new LlmLocalHealthStore();
    private JdbcLlmCompositeSnapshotLoader.Snapshot healthGeneration;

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

    public static LlmCallerAccess fromSystemWithSnapshot(
            AuthService auth,
            LlmCallerStore store,
            UpstreamTargetPolicy targets,
            LlmOidcCallers oidcCallers,
            LlmRegistry registry,
            LlmProviderAccountStore providerAccounts,
            java.util.function.Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> snapshots,
            LlmAsyncUsageStore asyncUsage) {
        var access = new LlmCallerAccess(
                auth, store, targets, oidcCallers, registry, providerAccounts, LlmClientIp.fromSystem(), () -> snapshots
                        .get()
                        .authentication());
        access.llmSnapshots = snapshots;
        access.asyncUsage = asyncUsage;
        return access;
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
        var result = caller.snapshot() == null
                ? store.discover(record.jti(), team(record))
                : caller.snapshot().routes().discover(record.jti(), team(record));
        caller.current();
        return result;
    }

    Caller verify(GatewayRequest request) throws AuthenticationException {
        return verify(request, icu.funkye.clever.routing.Router.selectedLlmHttpSnapshot());
    }

    Caller verify(GatewayRequest request, icu.funkye.clever.routing.Router.McpHttpSnapshot httpPolicy)
            throws AuthenticationException {
        var snapshot = llmSnapshots == null ? null : llmSnapshots.get();
        if (httpPolicy != null && httpPolicy.generation() != snapshot) {
            httpPolicy.requireCurrent();
        }
        if (snapshot != null) snapshot = reconcileHealth(snapshot);
        var verified = oidcCallers.verifyForUsage(request, auth, authenticationSnapshots);
        var caller = new Caller(
                verified.identity(),
                sourceIp.resolve(request),
                snapshot,
                llmSnapshots,
                httpPolicy,
                verified.attribution());
        caller.current();
        LlmRequestExplanation.authenticated(caller);
        return caller;
    }

    List<LlmCallerStore.Alias> reachableModels(Caller caller) throws AuthenticationException, SQLException {
        return discover(caller).stream()
                .filter(alias -> alias.networks().allows(caller.address()))
                .toList();
    }

    record Caller(
            AuthService.ApiCaller identity,
            InetAddress address,
            JdbcLlmCompositeSnapshotLoader.Snapshot snapshot,
            java.util.function.Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> snapshots,
            icu.funkye.clever.routing.Router.McpHttpSnapshot httpPolicy,
            LlmUsageAttribution attribution) {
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
            // Surface an observed revocation before rejecting a changed policy generation.
            var current = identity.current();
            if (httpPolicy != null) httpPolicy.requireCurrent();
            if (snapshot != null && !snapshot.samePolicyGeneration(snapshots.get()))
                throw new BoundedSnapshot.SnapshotUnavailableException();
            return current;
        }
    }

    public <T> T invoke(GatewayRequest request, String alias, Dispatch<T> transport) throws Exception {
        return invoke(verify(request), alias, transport);
    }

    <T> T invoke(Caller caller, String alias, Dispatch<T> transport) throws Exception {
        return dispatch(caller, candidates(caller, alias).getFirst(), transport);
    }

    List<LlmRegistry.Route> candidates(Caller caller, String alias) throws Exception {
        caller.current();
        var routes = caller.snapshot() == null
                ? store.candidates(caller.credentialId(), singleTeam(caller.teams()), alias)
                : caller.snapshot().routes().resolve(caller.credentialId(), singleTeam(caller.teams()), alias);
        if (caller.snapshot() != null)
            routes = routes.stream()
                    .map(route -> {
                        var health = route.health();
                        return health == null
                                ? route
                                : route.withHealth(new LlmHealthStore.Candidate(
                                        health.target(), localHealth.phase(health.target()), health.background()));
                    })
                    .toList();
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
        caller.current();
        return allowed;
    }

    LlmCallerStore.PassthroughMount passthroughMount(Caller caller, String host, String path)
            throws AuthenticationException, SQLException {
        String team = team(caller.current());
        var mount = caller.snapshot() == null
                ? store.passthroughMount(team, host, path).orElse(null)
                : caller.snapshot().routes().passthroughMount(team, host, path);
        caller.current();
        return mount;
    }

    LlmRegistry.ChatPolicy chatPolicy(Caller caller, LlmRegistry.Route route)
            throws SQLException, AuthenticationException {
        caller.current();
        var policy = caller.snapshot() != null
                ? caller.snapshot().routes().policyForRoute(route)
                : registry == null
                        ? LlmRegistry.ChatPolicy.DISABLED
                        : registry.chatPolicy(route.teamId(), route.modelId());
        caller.current();
        return policy;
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
        caller.current();
        var model = caller.snapshot() == null
                ? registry.model(team, modelId).orElse(null)
                : caller.snapshot().routes().model(caller.credentialId(), team, modelId);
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

    boolean hasLlmSnapshot(Caller caller) {
        return caller.snapshot() != null;
    }

    icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot snapshotQuotas(Caller caller)
            throws AuthenticationException {
        caller.current();
        return caller.snapshot() == null ? null : caller.snapshot().quotas();
    }

    icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot snapshotBudgets(Caller caller)
            throws AuthenticationException {
        caller.current();
        return caller.snapshot() == null ? null : caller.snapshot().budgets();
    }

    LlmSpendStore.Pricing snapshotPricing(Caller caller, LlmRegistry.Route route) throws AuthenticationException {
        caller.current();
        return caller.snapshot() == null
                ? null
                : caller.snapshot()
                        .prices()
                        .get(new JdbcLlmUsageStore.PriceKey(
                                route.providerId(), StableKeyHash.sha256(route.providerModel())));
    }

    boolean budgetExcluded(Caller caller, LlmRegistry.Route route, LlmProviderAccountStore.Selection account, long now)
            throws AuthenticationException {
        var snapshot = caller.snapshot();
        String owner = caller.localTokenOwner();
        String member = owner != null && snapshot.authentication().activeMember(owner, route.teamId()) ? owner : null;
        var model = snapshot.routes().budgetModel(caller.credentialId(), route, account, member);
        return asyncUsage.budgetExcluded(
                snapshot.budgets(), caller.credentialId(), model, snapshotPricing(caller, route), now);
    }

    boolean hasTargetBudgets(Caller caller) throws AuthenticationException {
        var budgets = snapshotBudgets(caller);
        return asyncUsage != null
                && budgets != null
                && (!budgets.scoped().isEmpty() || !budgets.conditional().isEmpty());
    }

    Map<String, LlmRoutingSignal> routingSignals(
            Caller caller, List<LlmRegistry.Route> routes, LlmRoutingSignal.Kind kind, boolean streaming)
            throws SQLException, AuthenticationException {
        if (caller.snapshot() != null && asyncUsage != null) {
            caller.current();
            var prices = caller.snapshot().prices();
            return asyncUsage.routingSignals(
                    routes,
                    kind,
                    streaming,
                    route -> prices.get(new JdbcLlmUsageStore.PriceKey(
                            route.providerId(), StableKeyHash.sha256(route.providerModel()))));
        }
        return store.routingSignals(routes, kind, streaming);
    }

    public LlmHealthStore healthStore() {
        return llmSnapshots == null ? store.healthStore() : localHealth;
    }

    public LlmLocalHealthStore localHealthForManagement() {
        if (llmSnapshots == null) return null;
        reconcileHealth(llmSnapshots.get());
        return localHealth;
    }

    private synchronized JdbcLlmCompositeSnapshotLoader.Snapshot reconcileHealth(
            JdbcLlmCompositeSnapshotLoader.Snapshot snapshot) {
        var latest = llmSnapshots.get();
        if (!snapshot.samePolicyGeneration(latest)) throw new BoundedSnapshot.SnapshotUnavailableException();
        snapshot = latest;
        if (healthGeneration == snapshot) return snapshot;
        if (healthGeneration != null)
            snapshot.routes().changedHealthTargets(healthGeneration.routes()).forEach(localHealth::reset);
        localHealth.retainTargets(snapshot.routes().healthTargets());
        healthGeneration = snapshot;
        return snapshot;
    }

    <T> T dispatch(Caller caller, LlmRegistry.Route route, Dispatch<T> transport) throws Exception {
        String id = caller.credentialId();
        var guardedTransport = (LlmRegistry.Dispatch<T>) (model, adapter, uri, key) -> {
            requireSource(caller, model.networks());
            return transport.send(id, model, adapter, uri, key);
        };
        if (caller.snapshot() != null)
            return caller.snapshot()
                    .dispatch(
                            id,
                            route,
                            null,
                            caller.localTokenOwner(),
                            targets,
                            () -> recheck(caller, route),
                            guardedTransport);
        return store.dispatchGranted(
                id, route, null, caller.localTokenOwner(), targets, () -> recheck(caller, route), guardedTransport);
    }

    LlmProviderAccountStore.Plan providerAccounts(Caller caller, LlmRegistry.Route route)
            throws SQLException, AuthenticationException {
        caller.current();
        var currentSnapshot =
                caller.snapshot() == null ? null : caller.snapshots().get();
        if (caller.snapshot() != null && !caller.snapshot().samePolicyGeneration(currentSnapshot))
            throw new BoundedSnapshot.SnapshotUnavailableException();
        var plan = currentSnapshot != null
                ? currentSnapshot.routes().accountPlan(route)
                : providerAccounts == null || !LlmProviderAccountStore.supports(route.adapter())
                        ? new LlmProviderAccountStore.Plan(false, List.of())
                        : providerAccounts.plan(route);
        if (currentSnapshot != null) plan = accountCooldowns.apply(currentSnapshot, route, plan);
        caller.current();
        return plan;
    }

    <T> T dispatchAccount(
            Caller caller, LlmRegistry.Route route, LlmProviderAccountStore.Selection account, Dispatch<T> transport)
            throws Exception {
        if (account == null) return dispatch(caller, route, transport);
        String id = caller.credentialId();
        var guardedTransport = (LlmRegistry.Dispatch<T>) (model, adapter, uri, secret) -> {
            requireSource(caller, model.networks());
            return LlmProviderThrottle.inspectOpenAi(adapter, () -> transport.send(id, model, adapter, uri, secret));
        };
        if (caller.snapshot() != null) {
            caller.current();
            var latest = caller.snapshots().get();
            if (!caller.snapshot().samePolicyGeneration(latest))
                throw new BoundedSnapshot.SnapshotUnavailableException();
            return latest.dispatch(
                    id,
                    route,
                    account,
                    caller.localTokenOwner(),
                    targets,
                    () -> {
                        recheck(caller, route);
                        var current = providerAccounts(caller, route);
                        if (current.pooled()
                                && current.choices().stream()
                                        .noneMatch(choice -> choice.id().equals(account.id())
                                                && choice.version() == account.version()
                                                && choice.primary() == account.primary()
                                                && choice.cooldownRemainingMillis() <= 0))
                            throw new LlmProviderAccountStore.Unavailable();
                    },
                    guardedTransport);
        }
        return store.dispatchGranted(
                id, route, account, caller.localTokenOwner(), targets, () -> recheck(caller, route), guardedTransport);
    }

    void accountLimited(
            Caller caller,
            LlmRegistry.Route route,
            LlmProviderAccountStore.Selection account,
            OpenAiApi.Failure failure,
            boolean pooled)
            throws SQLException {
        if (account == null) return;
        long cooldown = pooled ? Math.clamp(failure.retryAfterMs, 1_000, 300_000) : 0;
        String reason = failure.quotaExhausted ? "quota_exhausted" : "rate_limited";
        if (caller.snapshot() != null && asyncUsage != null) {
            accountCooldowns.limited(caller.snapshot(), route, account, cooldown);
            var generation = caller.snapshot();
            asyncUsage.submitAccountLimit(route.providerId(), account.id(), () -> {
                var current = llmSnapshots.get();
                if (current.routes().sameAccountCredential(generation.routes(), route.providerId()))
                    providerAccounts.limited(route, account, cooldown, reason);
            });
        } else providerAccounts.limited(route, account, cooldown, reason);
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
