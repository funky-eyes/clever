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
import java.util.concurrent.locks.ReentrantLock;

/** Shared data-plane authorization for model discovery and each outbound LLM attempt. */
public final class LlmCallerAccess {
    private final ReentrantLock lock = new ReentrantLock();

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
                auth, store, targets, oidcCallers, registry, providerAccounts, LlmClientIp.fromSystem(), () -> {
                    // A missing snapshot fails closed like an expired one instead of dereferencing null.
                    var snapshot = snapshots.get();
                    if (snapshot == null) throw new BoundedSnapshot.SnapshotUnavailableException();
                    return snapshot.authentication();
                });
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
        boolean memory = asyncUsage != null && asyncUsage.usesSnapshotDelegation();
        if (memory && snapshot == null) throw new BoundedSnapshot.SnapshotUnavailableException();
        if (httpPolicy != null && httpPolicy.generation() != snapshot) {
            httpPolicy.requireCurrent();
        }
        if (snapshot != null) snapshot = reconcileHealth(snapshot);
        var verified = memory
                ? oidcCallers.verifyForMemoryUsage(request, auth, authenticationSnapshots)
                : oidcCallers.verifyForUsage(request, auth, authenticationSnapshots);
        var caller = new Caller(
                verified.identity(),
                sourceIp.resolve(request),
                snapshot,
                llmSnapshots,
                httpPolicy,
                verified.attribution(),
                verified.tags());
        // The local bearer has already passed the token and owner checks for this mode.
        // Only literal address parsing intervenes. OIDC and legacy callers still need their first check.
        if (snapshot != null && caller.localTokenOwner() != null) caller.requireCurrentPolicy();
        else caller.current();
        // Record the verified subject's identity for this request, once, so a later change confined to OTHER
        // subjects does not fence it. A change to this subject, its tokens or anything else still does. The
        // identity is built only when there is a router-level binding to record it in; without one, or for a
        // subject the snapshot cannot vouch for, nothing is bound and the ordinary generation check applies.
        String subject = caller.localTokenOwner();
        if (httpPolicy != null && subject != null && snapshot != null) {
            var identity = snapshot.subjectIdentity(subject);
            if (identity != null) httpPolicy.bindCaller(identity);
        }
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
            LlmUsageAttribution attribution,
            LlmOidcCallers.VerifiedTags tags) {
        LlmRegistry.Model withTags(LlmRegistry.Model selected) {
            return LlmBudgetTags.bind(selected, credentialId(), tags);
        }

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
            // Surface an observed revocation before judging a changed policy generation. This reads the newest
            // snapshot once; every check below is made against that same read.
            var current = identity.current();
            if (snapshot == null) {
                // No LLM snapshot for this request: the router-level generation keeps its original check.
                if (httpPolicy != null) httpPolicy.requireCurrent();
                return current;
            }
            var latest = snapshots.get();
            // A request that started with a snapshot needs one now; its absence is not an exemption.
            if (latest == null) throw new BoundedSnapshot.SnapshotUnavailableException();
            if (snapshot.samePolicyGeneration(latest)) {
                if (httpPolicy != null) httpPolicy.requireCurrent();
                return current;
            }
            // The generation changed: continue only on the caller's bound identity, never by comparing
            // snapshot content. An unbound caller is refused.
            if (!latest.carriesSubjectIdentity(subjectIdentity()))
                throw new BoundedSnapshot.SnapshotUnavailableException();
            return current;
        }

        /** Only immediately after live authentication. A new generation may itself revoke the caller. */
        void requireCurrentPolicy() throws AuthenticationException {
            var latest = snapshots.get();
            if (latest == null) throw new BoundedSnapshot.SnapshotUnavailableException();
            if (!snapshot.samePolicyGeneration(latest)) {
                current();
                return;
            }
            if (httpPolicy != null) httpPolicy.requireCurrent();
        }

        /** In-memory lookups only. Check before releasing even a denial, so a revocation still takes precedence. */
        private <T> T snapshotRead(java.util.function.Supplier<T> lookup) throws AuthenticationException {
            try {
                return lookup.get();
            } finally {
                current();
            }
        }

        /**
         * The newest snapshot, when this request may continue on it. The caller has been authenticated by now.
         * An unchanged generation passes at once. A changed one is accepted only when the authenticated caller
         * still carries the identity it had in the snapshot the request started with, which excludes every change
         * to that caller, its tokens and anything not confined to other subjects' own user records. Null means
         * the request must not continue.
         */
        JdbcLlmCompositeSnapshotLoader.Snapshot latestSnapshot() {
            var latest = snapshot == null ? null : snapshots.get();
            if (snapshot == null || latest == null || snapshot.samePolicyGeneration(latest)) return latest;
            // Continue on the bound identity only, never by comparing snapshot content.
            return latest.carriesSubjectIdentity(subjectIdentity()) ? latest : null;
        }

        /** The identity of the verified subject in the snapshot this request started with. */
        private Object subjectIdentity() {
            String subject = localTokenOwner();
            return subject == null ? null : snapshot.subjectIdentity(subject);
        }
    }

    public <T> T invoke(GatewayRequest request, String alias, Dispatch<T> transport) throws Exception {
        return invoke(verify(request), alias, transport);
    }

    <T> T invoke(Caller caller, String alias, Dispatch<T> transport) throws Exception {
        return dispatch(caller, candidates(caller, alias).getFirst(), transport);
    }

    record InitialChat(List<LlmRegistry.Route> routes, LlmRegistry.ChatPolicy policy) {}

    /** Only an unambiguous, untagged Chat route can select its policy before request-specific filtering. */
    InitialChat initialChat(Caller caller, String alias) throws AuthenticationException {
        return caller.snapshotRead(() -> {
            var routes = snapshotCandidates(caller, alias);
            var route = routes.getFirst();
            var policy = routes.size() == 1
                            && route.capability() == LlmRegistry.Capability.CHAT
                            && route.routingTags().isEmpty()
                    ? caller.snapshot().routes().policyForRoute(route)
                    : null;
            return new InitialChat(routes, policy);
        });
    }

    private List<LlmRegistry.Route> snapshotCandidates(Caller caller, String alias) {
        var routes = caller.snapshot().routes().resolve(caller.credentialId(), singleTeam(caller.teams()), alias);
        return allowedRoutes(
                caller,
                routes.stream()
                        .map(route -> {
                            var health = route.health();
                            return health == null ? route : route.withHealth(localHealth.candidate(health));
                        })
                        .toList());
    }

    List<LlmRegistry.Route> candidates(Caller caller, String alias) throws Exception {
        if (caller.snapshot() != null) return caller.snapshotRead(() -> snapshotCandidates(caller, alias));
        caller.current();
        var routes = store.candidates(caller.credentialId(), singleTeam(caller.teams()), alias);
        try {
            return allowedRoutes(caller, routes);
        } finally {
            caller.current();
        }
    }

    private static List<LlmRegistry.Route> allowedRoutes(Caller caller, List<LlmRegistry.Route> routes) {
        if (routes.isEmpty()) throw new Denied();
        var allowed = routes.stream()
                .filter(route -> route.networks().allows(caller.address()))
                .toList();
        if (allowed.isEmpty()) throw new IpRestricted();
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
        if (caller.snapshot() != null)
            return caller.snapshotRead(() -> caller.snapshot().routes().policyForRoute(route));
        caller.current();
        var policy = registry == null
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

    LlmRoutingSignal.Attempt routingAttempt(
            Caller caller,
            LlmRegistry.Route route,
            LlmRoutingSignal.Kind kind,
            long leaseMillis,
            boolean fallback,
            LlmSpendStore.Pricing rankedPrice)
            throws AuthenticationException {
        // The three inputs belong to one immutable generation. Cost ranking pins its own price revision.
        var snapshot = caller.snapshot();
        var price = rankedPrice == null ? snapshotPricing(caller, route) : rankedPrice;
        if (rankedPrice != null) caller.current();
        return new LlmRoutingSignal.Attempt(
                kind,
                route.providerVersion(),
                leaseMillis,
                rankedPrice == null ? null : rankedPrice.version(),
                fallback,
                price,
                rankedPrice != null || snapshot != null,
                snapshot == null ? null : snapshot.quotas(),
                snapshot == null ? null : snapshot.budgets(),
                caller.attribution());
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
                snapshot.budgets(), caller.credentialId(), caller.withTags(model), snapshotPricing(caller, route), now);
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

    private JdbcLlmCompositeSnapshotLoader.Snapshot reconcileHealth(JdbcLlmCompositeSnapshotLoader.Snapshot snapshot) {
        lock.lock();
        try {
            var latest = llmSnapshots.get();
            if (!snapshot.samePolicyGeneration(latest)) throw new BoundedSnapshot.SnapshotUnavailableException();
            snapshot = latest;
            if (healthGeneration == snapshot) return snapshot;
            if (healthGeneration != null)
                snapshot.routes()
                        .changedHealthTargets(healthGeneration.routes())
                        .forEach(localHealth::reset);
            localHealth.retainTargets(snapshot.routes().healthTargets());
            healthGeneration = snapshot;
            return snapshot;
        } finally {
            lock.unlock();
        }
    }

    <T> T dispatch(Caller caller, LlmRegistry.Route route, Dispatch<T> transport) throws Exception {
        String id = caller.credentialId();
        var guardedTransport = (LlmRegistry.Dispatch<T>) (model, adapter, uri, key) -> {
            requireSource(caller, model.networks());
            return transport.send(id, caller.withTags(model), adapter, uri, key);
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
        if (caller.snapshot() != null) {
            record SnapshotPlan(JdbcLlmCompositeSnapshotLoader.Snapshot snapshot, LlmProviderAccountStore.Plan plan) {}
            var selected = caller.snapshotRead(() -> {
                var currentSnapshot = caller.latestSnapshot();
                if (currentSnapshot == null) throw new BoundedSnapshot.SnapshotUnavailableException();
                return new SnapshotPlan(
                        currentSnapshot, currentSnapshot.routes().accountPlan(route));
            });
            // Applying a generation can discard local cooldowns. Only a live caller may advance it.
            var available = accountCooldowns.apply(selected.snapshot(), route, selected.plan());
            caller.requireCurrentPolicy();
            return available;
        }
        caller.current();
        var plan = providerAccounts == null || !LlmProviderAccountStore.supports(route.adapter())
                ? new LlmProviderAccountStore.Plan(false, List.of())
                : providerAccounts.plan(route);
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
            var selected = caller.withTags(model);
            return LlmProviderThrottle.inspectOpenAi(adapter, () -> transport.send(id, selected, adapter, uri, secret));
        };
        if (caller.snapshot() != null) {
            caller.current();
            var latest = caller.latestSnapshot();
            if (latest == null) throw new BoundedSnapshot.SnapshotUnavailableException();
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
