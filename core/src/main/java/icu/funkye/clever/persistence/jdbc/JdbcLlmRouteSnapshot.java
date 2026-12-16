package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmHealthStore;
import icu.funkye.clever.llm.LlmProviderAccountStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmWildcardAlias;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable token-granted route registrations loaded in the enclosing consistent-read transaction. */
public final class JdbcLlmRouteSnapshot {
    public record Key(String tokenId, String teamId, String registration) {}

    private final Map<Key, List<LlmRegistry.Route>> routes;
    private final Map<Key, List<JdbcLlmRegistry.CapturedRoute>> credentials;
    private final Map<Key, LlmRegistry.ChatPolicy> policies;
    private final Map<String, JdbcLlmProviderAccountStore.AccountState> accounts;
    private final Map<String, List<String>> registrations;
    private final Map<String, List<LlmCallerStore.PassthroughMount>> mounts;
    private final Map<LlmHealthStore.Target, HealthBinding> backgroundHealth;

    private JdbcLlmRouteSnapshot(
            Map<Key, List<LlmRegistry.Route>> routes,
            Map<Key, List<JdbcLlmRegistry.CapturedRoute>> credentials,
            Map<Key, LlmRegistry.ChatPolicy> policies,
            Map<String, JdbcLlmProviderAccountStore.AccountState> accounts,
            Map<String, List<String>> registrations,
            Map<String, List<LlmCallerStore.PassthroughMount>> mounts,
            Map<LlmHealthStore.Target, HealthBinding> backgroundHealth) {
        this.routes = Map.copyOf(routes);
        this.credentials = Map.copyOf(credentials);
        this.policies = Map.copyOf(policies);
        this.accounts = Map.copyOf(accounts);
        this.registrations = Map.copyOf(registrations);
        this.mounts = Map.copyOf(mounts);
        this.backgroundHealth = Map.copyOf(backgroundHealth);
    }

    static JdbcLlmRouteSnapshot load(Connection connection, JdbcLlmRegistry registry) throws SQLException {
        var registrations = new LinkedHashMap<String, List<String>>();
        try (var statement =
                        connection.prepareStatement("SELECT team_id,name FROM clever_llm_model ORDER BY team_id,name");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                registrations
                        .computeIfAbsent(rows.getString(1), ignored -> new ArrayList<>())
                        .add(rows.getString(2));
            }
        }
        registrations.replaceAll((team, names) -> List.copyOf(names));
        var mounts = new LinkedHashMap<String, List<LlmCallerStore.PassthroughMount>>();
        for (var team : registrations.keySet()) mounts.put(team, JdbcLlmRegistry.passthroughMounts(connection, team));
        var keys = new ArrayList<Key>();
        try (var statement = connection.prepareStatement(
                        """
                SELECT g.token_id,g.team_id,m.name
                FROM clever_llm_token_model g
                JOIN clever_llm_model m ON m.id=g.model_id AND m.team_id=g.team_id
                ORDER BY g.token_id,g.team_id,m.name
                """);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                keys.add(new Key(rows.getString(1), rows.getString(2), rows.getString(3)));
            }
        }
        var routes = new LinkedHashMap<Key, List<LlmRegistry.Route>>();
        var credentials = new LinkedHashMap<Key, List<JdbcLlmRegistry.CapturedRoute>>();
        var policies = new LinkedHashMap<Key, LlmRegistry.ChatPolicy>();
        var accounts = new LinkedHashMap<String, JdbcLlmProviderAccountStore.AccountState>();
        for (var key : keys) {
            var selected = JdbcLlmRegistry.loadRoutes(connection, key.tokenId(), key.teamId(), key.registration());
            if (!selected.isEmpty()) {
                var captured = new ArrayList<JdbcLlmRegistry.CapturedRoute>(selected.size());
                for (var route : selected) {
                    captured.add(registry.captureRoute(connection, route));
                    if (!accounts.containsKey(route.providerId())) {
                        var account = registry.captureAccounts(connection, route);
                        if (account != null) accounts.put(route.providerId(), account);
                    }
                }
                routes.put(key, List.copyOf(selected));
                credentials.put(key, List.copyOf(captured));
                policies.put(
                        key,
                        registry.chatPolicy(
                                connection, key.teamId(), selected.getFirst().modelId()));
            }
        }
        var backgroundHealth = new LinkedHashMap<LlmHealthStore.Target, HealthBinding>();
        for (var configured : JdbcLlmBackgroundHealth.configured(connection)) {
            for (var route : JdbcLlmRegistry.loadRoutes(connection, null, configured.team(), configured.alias())) {
                if (route.priority() != 0
                        || route.health() == null
                        || route.health().target().policy().background() == null) continue;
                var captured = registry.captureRoute(connection, route);
                var account = registry.captureAccounts(connection, route);
                backgroundHealth.put(route.health().target(), new HealthBinding(captured, account, route.baseUrl()));
            }
        }
        return new JdbcLlmRouteSnapshot(
                routes, credentials, policies, accounts, registrations, mounts, backgroundHealth);
    }

    boolean sameData(JdbcLlmRouteSnapshot other) {
        return sameData(other, true);
    }

    /** Compare the routing and credential policy without transient account cooldowns. */
    public boolean samePolicyData(JdbcLlmRouteSnapshot other) {
        return sameData(other, false);
    }

    private boolean sameData(JdbcLlmRouteSnapshot other, boolean includeCooldown) {
        if (other == null
                || !routes.equals(other.routes)
                || !registrations.equals(other.registrations)
                || !mounts.equals(other.mounts)
                || !policies.equals(other.policies)
                || !credentials.keySet().equals(other.credentials.keySet())
                || !accounts.keySet().equals(other.accounts.keySet())
                || !backgroundHealth.keySet().equals(other.backgroundHealth.keySet())) return false;
        for (var entry : backgroundHealth.entrySet())
            if (!entry.getValue().sameData(other.backgroundHealth.get(entry.getKey()), includeCooldown)) return false;
        for (var entry : accounts.entrySet()) {
            var account = other.accounts.get(entry.getKey());
            if (!(includeCooldown
                    ? entry.getValue().sameData(account)
                    : entry.getValue().sameConfiguration(account))) return false;
        }
        for (var entry : credentials.entrySet()) {
            var left = entry.getValue();
            var right = other.credentials.get(entry.getKey());
            if (left.size() != right.size()) return false;
            for (int i = 0; i < left.size(); i++) {
                if (!left.get(i).sameData(right.get(i))) return false;
            }
        }
        return true;
    }

    private record HealthBinding(
            JdbcLlmRegistry.CapturedRoute route, JdbcLlmProviderAccountStore.AccountState account, String baseUrl) {
        boolean sameData(HealthBinding other) {
            return sameData(other, true);
        }

        boolean sameData(HealthBinding other, boolean includeCooldown) {
            return other != null
                    && route.sameData(other.route)
                    && baseUrl.equals(other.baseUrl)
                    && (account == null
                            ? other.account == null
                            : includeCooldown
                                    ? account.sameData(other.account)
                                    : account.sameConfiguration(other.account));
        }
    }

    private Map<LlmHealthStore.Target, HealthBinding> healthBindings() {
        var result = new LinkedHashMap<LlmHealthStore.Target, HealthBinding>(backgroundHealth);
        for (var entry : routes.entrySet()) {
            var captured = credentials.get(entry.getKey());
            for (int i = 0; i < entry.getValue().size(); i++) {
                var route = entry.getValue().get(i);
                if (route.health() != null)
                    result.putIfAbsent(
                            route.health().target(),
                            new HealthBinding(captured.get(i), accounts.get(route.providerId()), route.baseUrl()));
            }
        }
        return result;
    }

    public Set<LlmHealthStore.Target> healthTargets() {
        return Set.copyOf(healthBindings().keySet());
    }

    /** Identify changed credentials without exposing secrets to the caller. */
    public Set<LlmHealthStore.Target> changedHealthTargets(JdbcLlmRouteSnapshot previous) {
        if (previous == null) return Set.of();
        var old = previous.healthBindings();
        var changed = new java.util.HashSet<LlmHealthStore.Target>();
        healthBindings().forEach((target, current) -> {
            var prior = old.get(target);
            if (prior != null && !current.sameData(prior)) changed.add(target);
        });
        return Set.copyOf(changed);
    }

    public List<LlmCallerStore.Alias> discover(String tokenId, String teamId) {
        return routes.entrySet().stream()
                .filter(entry -> entry.getKey().tokenId().equals(tokenId)
                        && entry.getKey().teamId().equals(teamId)
                        && !LlmWildcardAlias.wildcard(entry.getKey().registration()))
                .map(entry -> {
                    var route = entry.getValue().getFirst();
                    return new LlmCallerStore.Alias(
                            route.modelId(),
                            route.registrationAlias(),
                            route.networks().withoutTarget());
                })
                .sorted(java.util.Comparator.comparing(LlmCallerStore.Alias::name))
                .toList();
    }

    public LlmRegistry.Model model(String tokenId, String teamId, String modelId) {
        for (var entry : routes.entrySet()) {
            if (!entry.getKey().tokenId().equals(tokenId)
                    || !entry.getKey().teamId().equals(teamId)) continue;
            if (entry.getValue().getFirst().modelId().equals(modelId)) {
                return credentials.get(entry.getKey()).getFirst().model();
            }
        }
        return null;
    }

    public LlmRegistry.ChatPolicy policy(String tokenId, String teamId, String registration) {
        return policies.get(new Key(tokenId, teamId, registration));
    }

    public LlmRegistry.ChatPolicy policyForRoute(LlmRegistry.Route route) {
        for (var entry : routes.entrySet()) {
            if (entry.getKey().teamId().equals(route.teamId())
                    && entry.getKey().registration().equals(route.registrationAlias())
                    && entry.getValue().stream()
                            .anyMatch(candidate -> candidate.modelId().equals(route.modelId()))) {
                return policies.get(entry.getKey());
            }
        }
        throw new LlmRegistry.Conflict();
    }

    public LlmCallerStore.PassthroughMount passthroughMount(String team, String host, String path) {
        LlmCallerStore.PassthroughMount winner = null;
        for (var mount : mounts.getOrDefault(team, List.of())) {
            if (!mount.match().matches(host, path)) continue;
            if (winner != null && mount.match().compareSpecificity(winner.match()) <= 0) continue;
            winner = mount;
        }
        return winner;
    }

    public LlmProviderAccountStore.Plan accountPlan(LlmRegistry.Route route) {
        var state = accounts.get(route.providerId());
        return state == null ? new LlmProviderAccountStore.Plan(false, List.of()) : state.plan(route);
    }

    /** Compare credential identity without exposing its encrypted or plaintext values. */
    public boolean sameAccountCredential(JdbcLlmRouteSnapshot previous, String provider) {
        if (previous == null) return false;
        var account = accounts.get(provider);
        return account != null && account.sameCredential(previous.accounts.get(provider));
    }

    /**
     * The guard must recheck authentication and this generation after endpoint validation.
     * The caller supplies an owner only when it is an enabled member in that same generation.
     */
    public <T> T dispatch(
            String tokenId,
            LlmRegistry.Route selected,
            LlmProviderAccountStore.Selection account,
            String memberId,
            UpstreamTargetPolicy targets,
            LlmCallerStore.Recheck guard,
            LlmRegistry.Dispatch<T> transport)
            throws Exception {
        var prepared = prepare(tokenId, selected, account, memberId);
        var endpoint = targets.validate(selected.baseUrl());
        guard.run();
        return transport.send(prepared.model(), prepared.adapter(), endpoint, prepared.secret());
    }

    /** Same grant, credential selection and provider tags as dispatch, without exposing credentials. */
    public LlmRegistry.Model budgetModel(
            String tokenId, LlmRegistry.Route selected, LlmProviderAccountStore.Selection account, String memberId) {
        return prepare(tokenId, selected, account, memberId).model();
    }

    private JdbcLlmRegistry.CapturedRoute prepare(
            String tokenId, LlmRegistry.Route selected, LlmProviderAccountStore.Selection account, String memberId) {
        var key = new Key(tokenId, selected.teamId(), selected.registrationAlias());
        var selectedRoutes = resolve(tokenId, selected.teamId(), selected.alias());
        int index = -1;
        for (int i = 0; i < selectedRoutes.size(); i++) {
            var current = selectedRoutes.get(i);
            boolean sameHealthTarget = current.health() == null
                    ? selected.health() == null
                    : selected.health() != null
                            && current.health()
                                    .target()
                                    .equals(selected.health().target());
            if (sameHealthTarget && current.equals(selected.withHealth(current.health()))) {
                index = i;
                break;
            }
        }
        var captured = credentials.get(key);
        if (index < 0 || captured == null || index >= captured.size()) throw new LlmRegistry.Conflict();
        var saved = captured.get(index);
        String secret = saved.secret();
        String accountId = saved.model().selectedAccountId();
        var accountTags = saved.model().selectedAccountTags();
        if (account != null) {
            var state = accounts.get(selected.providerId());
            if (state == null) throw new LlmProviderAccountStore.Unavailable();
            var credential = state.credential(selected, account);
            secret = credential.secret();
            accountId = account.id();
            accountTags = credential.tags();
        }
        var old = saved.model();
        var model = new LlmRegistry.Model(
                old.id(),
                old.teamId(),
                selected.alias(),
                old.providerId(),
                selected.providerModel(),
                old.enabled(),
                old.version(),
                old.capability(),
                old.catalogModelId(),
                old.anthropicPromptCache(),
                old.selectedProviderTags(),
                accountId,
                accountTags,
                memberId,
                old.networks(),
                old.passthroughMatch(),
                old.requestParameters());
        if (!LlmRegistry.supportsModel(saved.adapter(), model.capability(), model.providerModel()))
            throw new LlmRegistry.Conflict();
        return new JdbcLlmRegistry.CapturedRoute(model, saved.adapter(), secret);
    }

    JdbcLlmProviderAccountStore.AccountState accounts(String providerId) {
        return accounts.get(providerId);
    }

    /** Resolve exact registrations first, then the most specific wildcard before checking grants. */
    public List<LlmRegistry.Route> resolve(String tokenId, String teamId, String alias) {
        var names = registrations.getOrDefault(teamId, List.of());
        if (names.contains(alias) || !LlmWildcardAlias.concrete(alias)) return exact(tokenId, teamId, alias);
        String registration = names.stream()
                .filter(name -> LlmWildcardAlias.wildcard(name) && LlmWildcardAlias.capture(name, alias) != null)
                .sorted(java.util.Comparator.comparingInt(String::length)
                        .reversed()
                        .thenComparing(name -> name))
                .findFirst()
                .orElse(null);
        if (registration == null) return List.of();
        var templates = exact(tokenId, teamId, registration);
        if (templates.isEmpty()) return List.of();
        var route = templates.getFirst();
        if (route.priority() != 0 || route.capability() == LlmRegistry.Capability.PASSTHROUGH) return List.of();
        String model = LlmWildcardAlias.upstream(route.providerModel(), LlmWildcardAlias.capture(registration, alias));
        if (model == null || model.isBlank() || !LlmRegistry.supportsModel(route.adapter(), route.capability(), model))
            return List.of();
        return List.of(new LlmRegistry.Route(
                route.teamId(),
                alias,
                route.modelId(),
                route.modelVersion(),
                route.providerId(),
                route.providerVersion(),
                route.baseUrl(),
                route.priority(),
                route.adapter(),
                route.strategy(),
                route.weight(),
                route.retryPolicy(),
                route.health(),
                model,
                route.capability(),
                route.priorityTier(),
                route.routingTags(),
                registration,
                route.timeouts(),
                route.networks(),
                route.responsesSurface(),
                route.effortMapping(),
                route.instructionPolicy(),
                route.routingOptions()));
    }

    public List<LlmRegistry.Route> exact(String tokenId, String teamId, String registration) {
        return routes.getOrDefault(new Key(tokenId, teamId, registration), List.of());
    }
}
