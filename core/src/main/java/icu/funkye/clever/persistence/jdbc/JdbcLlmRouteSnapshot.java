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

    private record Owner(String token, String team) {}

    private static final int MODEL_CHUNK = 256;

    // Only grants vary by token. All route data is immutable and shared within this generation.
    private final Map<Owner, Map<String, String>> grants;
    private final Map<String, List<LlmRegistry.Route>> routes;
    private final Map<String, List<JdbcLlmRegistry.CapturedRoute>> credentials;
    private final Map<String, LlmRegistry.ChatPolicy> policies;
    private final Map<String, JdbcLlmProviderAccountStore.AccountState> accounts;
    private final Map<String, List<String>> registrations;
    private final Map<String, List<LlmCallerStore.PassthroughMount>> mounts;
    private final Map<LlmHealthStore.Target, HealthBinding> backgroundHealth;

    private JdbcLlmRouteSnapshot(
            Map<Owner, Map<String, String>> grants,
            Map<String, List<LlmRegistry.Route>> routes,
            Map<String, List<JdbcLlmRegistry.CapturedRoute>> credentials,
            Map<String, LlmRegistry.ChatPolicy> policies,
            Map<String, JdbcLlmProviderAccountStore.AccountState> accounts,
            Map<String, List<String>> registrations,
            Map<String, List<LlmCallerStore.PassthroughMount>> mounts,
            Map<LlmHealthStore.Target, HealthBinding> backgroundHealth) {
        this.grants = Map.copyOf(grants);
        this.routes = Map.copyOf(routes);
        this.credentials = Map.copyOf(credentials);
        this.policies = Map.copyOf(policies);
        this.accounts = Map.copyOf(accounts);
        this.registrations = Map.copyOf(registrations);
        this.mounts = Map.copyOf(mounts);
        this.backgroundHealth = Map.copyOf(backgroundHealth);
    }

    private record Registration(String id, String team, String name) {}

    // Group by byte-exact identifiers, even if the database uses a case-insensitive collation.
    // A typed array preserves arbitrary model IDs, including punctuation. Keep the joined token
    // for the exact Java equality check used on all three databases.
    private static final String ACTIVE_GRANTS =
            """
            FROM clever_llm_token_model g
            JOIN clever_api_token t ON t.jti=g.token_id
            WHERE t.revoked_at IS NULL AND t.suspended=FALSE AND t.expires_at>?
            """;
    private static final String GROUPED_GRANTS =
            """
            SELECT g.token_id COLLATE "C",g.team_id COLLATE "C",array_agg(g.model_id),t.jti COLLATE "C"
            """
                    + ACTIVE_GRANTS + " GROUP BY 1,2,4";
    private static final String INDIVIDUAL_GRANTS = "SELECT g.token_id,g.team_id,g.model_id,t.jti " + ACTIVE_GRANTS;

    private static void grant(
            Map<String, Registration> byId, String team, String id, Map<String, String> aliases, Set<String> ids) {
        var model = byId.get(id);
        if (model == null || !model.team().equals(team)) return;
        aliases.put(model.name(), model.id());
        ids.add(model.id());
    }

    static JdbcLlmRouteSnapshot load(Connection connection, JdbcLlmRegistry registry) throws SQLException {
        return load(connection, registry, java.time.Instant.now().getEpochSecond());
    }

    static JdbcLlmRouteSnapshot load(Connection connection, JdbcLlmRegistry registry, long cutoff) throws SQLException {
        var registrations = new LinkedHashMap<String, List<String>>();
        var byId = new java.util.HashMap<String, Registration>();
        try (var statement = connection.prepareStatement("SELECT m.team_id,m.name,m.id,s.id FROM clever_llm_model m "
                        + "LEFT JOIN clever_llm_scope s ON s.id=m.team_id ORDER BY m.team_id,m.name");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String team = rows.getString(1);
                String name = rows.getString(2);
                registrations
                        .computeIfAbsent(team, ignored -> new ArrayList<>())
                        .add(name);
                // Keep the original exact scope check even on case-insensitive databases.
                if (team.equals(rows.getString(4))) {
                    var id = rows.getString(3);
                    byId.put(id, new Registration(id, team, name));
                }
            }
        }
        registrations.replaceAll((team, names) -> List.copyOf(names));
        var mounts = JdbcLlmRegistry.snapshotMounts(connection);
        var grants = new LinkedHashMap<Owner, Map<String, String>>();
        var ids = new java.util.LinkedHashSet<String>();
        boolean grouped = "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName());
        try (var statement = connection.prepareStatement(grouped ? GROUPED_GRANTS : INDIVIDUAL_GRANTS)) {
            statement.setLong(1, cutoff);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var token = rows.getString(1);
                    if (!token.equals(rows.getString(4))) continue;
                    var team = rows.getString(2);
                    var aliases = grants.computeIfAbsent(new Owner(token, team), ignored -> new LinkedHashMap<>());
                    if (!grouped) {
                        grant(byId, team, rows.getString(3), aliases, ids);
                        continue;
                    }
                    var models = rows.getArray(3);
                    try {
                        for (var id : (String[]) models.getArray()) grant(byId, team, id, aliases, ids);
                    } finally {
                        models.free();
                    }
                }
            }
        }
        var routes = new LinkedHashMap<String, List<LlmRegistry.Route>>();
        var credentials = new LinkedHashMap<String, List<JdbcLlmRegistry.CapturedRoute>>();
        var policies = new LinkedHashMap<String, LlmRegistry.ChatPolicy>();
        var accounts = new LinkedHashMap<String, JdbcLlmProviderAccountStore.AccountState>();
        var providers = new java.util.HashSet<String>();
        var models = List.copyOf(ids);
        for (int start = 0; start < models.size(); start += MODEL_CHUNK) {
            var targets = registry.snapshotTargets(
                    connection, models.subList(start, Math.min(start + MODEL_CHUNK, models.size())));
            policies.putAll(registry.snapshotPolicies(connection, targets));
            var pending = new LinkedHashMap<String, LlmRegistry.Route>();
            for (var entry : targets.entrySet()) {
                var selected = entry.getValue().stream()
                        .map(JdbcLlmRegistry.SnapshotTarget::route)
                        .toList();
                for (var route : selected) {
                    if (LlmProviderAccountStore.supports(route.adapter()) && providers.add(route.providerId()))
                        pending.put(route.providerId(), route);
                }
                routes.put(entry.getKey(), selected);
                credentials.put(
                        entry.getKey(),
                        entry.getValue().stream()
                                .map(JdbcLlmRegistry.SnapshotTarget::captured)
                                .toList());
            }
            accounts.putAll(registry.captureAccountBatch(connection, pending));
        }
        grants.replaceAll((owner, names) -> {
            names.values().removeIf(id -> !routes.containsKey(id));
            return Map.copyOf(names);
        });
        grants.values().removeIf(Map::isEmpty);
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
                grants, routes, credentials, policies, accounts, registrations, mounts, backgroundHealth);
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
                || !grants.equals(other.grants)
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

    private Map<String, String> granted(String token, String team) {
        return grants.getOrDefault(new Owner(token, team), Map.of());
    }

    public List<LlmCallerStore.Alias> discover(String tokenId, String teamId) {
        return granted(tokenId, teamId).entrySet().stream()
                .filter(entry -> !LlmWildcardAlias.wildcard(entry.getKey()))
                .map(entry -> {
                    var route = routes.get(entry.getValue()).getFirst();
                    return new LlmCallerStore.Alias(
                            route.modelId(),
                            route.registrationAlias(),
                            route.networks().withoutTarget());
                })
                .sorted(java.util.Comparator.comparing(LlmCallerStore.Alias::name))
                .toList();
    }

    public LlmRegistry.Model model(String tokenId, String teamId, String modelId) {
        var group = credentials.get(modelId);
        if (group == null) return null;
        var model = group.getFirst().model();
        return modelId.equals(granted(tokenId, teamId).get(model.name())) ? model : null;
    }

    public LlmRegistry.ChatPolicy policy(String tokenId, String teamId, String registration) {
        var id = granted(tokenId, teamId).get(registration);
        return id == null ? null : policies.get(id);
    }

    public LlmRegistry.ChatPolicy policyForRoute(LlmRegistry.Route route) {
        var group = routes.get(route.modelId());
        if (group != null
                && group.getFirst().teamId().equals(route.teamId())
                && group.getFirst().registrationAlias().equals(route.registrationAlias()))
            return policies.get(route.modelId());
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
        var key = granted(tokenId, selected.teamId()).get(selected.registrationAlias());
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
        var captured = key == null ? null : credentials.get(key);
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
        var id = granted(tokenId, teamId).get(registration);
        return id == null ? List.of() : routes.get(id);
    }
}
