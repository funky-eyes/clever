package icu.funkye.clever.llm;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

public final class LlmManagementApi {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final ObjectReader INPUT = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final String BASE = "/teams/{team}/llm/";
    private static final String CATALOG = "/llm/";
    private static final String ADAPTER = "openai";
    private final AuthService auth;
    private final LlmRegistry registry;
    private final UpstreamTargetPolicy targets;
    private final AuditTrailService audit;
    private final LlmCallerAccess callers;

    public LlmManagementApi(
            AuthService auth, LlmRegistry registry, UpstreamTargetPolicy targets, AuditTrailService audit) {
        this(auth, registry, targets, audit, null);
    }

    public LlmManagementApi(
            AuthService auth,
            LlmRegistry registry,
            UpstreamTargetPolicy targets,
            AuditTrailService audit,
            LlmCallerAccess callers) {
        this.auth = auth;
        this.registry = registry;
        this.targets = targets;
        this.audit = audit;
        this.callers = callers;
    }

    public void register(Router router, LlmUsageStore usage) {
        register(router);
        for (String base : List.of(BASE, CATALOG))
            router.get(base + "usage", secure("llm_usage", AuditAction.READ, r -> {
                if (!Set.of("caller_id", "model_id", "provider_id")
                        .containsAll(r.queryParams().keySet())) throw new BadInput("Unsupported usage filter");
                var a = usage.aggregate(
                        team(r), filter(r, "caller_id", 64), filter(r, "model_id", 36), filter(r, "provider_id", 36));
                var result = JSON.createObjectNode()
                        .put("requests", a.requests())
                        .put("attempts", a.attempts())
                        .put("first_content_events", a.firstContentEvents());
                var estimates = a.estimates();
                result.putObject("usage_states")
                        .put("pending", a.pending())
                        .put("provider_reported", a.reported())
                        .put("estimated", estimates.successful())
                        .put("unavailable", a.unavailable())
                        .put("incomplete", a.incomplete());
                result.putObject("outcomes")
                        .put("success", a.succeeded())
                        .put("client_closed", a.clientClosed())
                        .put("timeout", a.timedOut())
                        .put("upstream_error", a.upstreamErrors())
                        .put("shutdown", a.shutdown());
                var tokens = result.putObject("tokens")
                        .put("input", a.input())
                        .put("output", a.output())
                        .put("cached", a.cached())
                        .put("total", a.total());
                if (a.cacheCreation() != null) tokens.put("cache_creation", a.cacheCreation());
                if (a.audioDurationMillis() != null) result.put("audio_duration_ms", a.audioDurationMillis());
                var estimatedTokens = result.putObject("estimated_tokens").put("attempts", estimates.attempts());
                if (estimates.attempts() > 0)
                    estimatedTokens
                            .put("input", estimates.input())
                            .put("output", estimates.output())
                            .put("total", estimates.total());
                return json(200, result);
            }));
        for (String base : List.of(BASE, CATALOG)) {
            router.get(
                    base + "usage/attempts",
                    secure("llm_usage", AuditAction.READ, "llm.manage", r -> diagnostics(r, usage)));
            router.get(base + "usage/explain", secure("llm_usage", AuditAction.READ, r -> {
                String id = requestId(r);
                if (id == null) throw new BadInput("Expected exactly one valid request_id");
                var principal = r.principal();
                String scope = team(r);
                boolean operate =
                        isPlatform(r) || PermissionPolicy.can(principal, "llm.manage", Visibility.TEAM, scope, null);
                String owner =
                        principal.managementSession() && principal.userIdentity() != null ? principal.subject() : null;
                return explain(usage, scope, id, operate, null, owner);
            }));
        }
        router.get(
                BASE + "usage/attribution",
                secure("llm_usage", AuditAction.READ, "llm.manage", r -> attribution(r, usage)));
        var spend = usage.spend();
        if (spend != null) registerSpend(router, spend);
    }

    private static GatewayResponse attribution(GatewayRequest request, LlmUsageStore usage) throws SQLException {
        String scope = team(request);
        if (!PermissionPolicy.can(request.principal(), "llm.read", Visibility.TEAM, scope, null)
                || !scope.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            return error(403, "Team permission required");
        Map<String, List<String>> query;
        try {
            query = request.queryParams();
        } catch (IllegalArgumentException malformed) {
            throw new BadInput("Invalid attribution query");
        }
        var result = JSON.createObjectNode().put("team_id", scope);
        var group = LlmUsageStore.AttributionGroup.IDENTITY;
        String id = null;
        long from = 0;
        long to = 0;
        if (query.containsKey("request_id")) {
            id = requestId(request);
            if (id == null) throw new BadInput("Expected exactly one valid request_id");
            result.put("request_id", id);
        } else {
            if (!Set.of("from_ms", "to_ms", "group_by").containsAll(query.keySet()))
                throw new BadInput("Unsupported attribution filter");
            from = attributionMillis(request, "from_ms");
            to = attributionMillis(request, "to_ms");
            if (to <= from || to - from > 86_400_000L) throw new BadInput("Expected a window of at most one day");
            result.put("from_ms", from).put("to_ms", to);
            if (query.containsKey("group_by")) {
                group = switch (filter(request, "group_by", 8)) {
                    case "identity" -> LlmUsageStore.AttributionGroup.IDENTITY;
                    case "user" -> LlmUsageStore.AttributionGroup.USER;
                    case "issuer" -> LlmUsageStore.AttributionGroup.ISSUER;
                    case "mapping" -> LlmUsageStore.AttributionGroup.MAPPING;
                    default -> throw new BadInput("Invalid attribution group");
                };
            }
        }
        result.put("group_by", group.name().toLowerCase(Locale.ROOT));
        var rows = usage.identityUsage(scope, from, to, id, group, 1001);
        if (rows.size() > 1000) throw new BadInput("Too many attribution groups. Narrow the time window");
        var items = result.putArray("items");
        for (var row : rows) {
            items.addObject()
                    .put("user_key", row.userKey())
                    .put("issuer_key", row.issuerKey())
                    .put("mapping_key", row.mappingKey())
                    .put("requests", row.requests())
                    .put("attempts", row.attempts())
                    .put("reported_attempts", row.reported())
                    .put("estimated_attempts", row.estimated())
                    .put("input_tokens", row.input().toBigIntegerExact())
                    .put("output_tokens", row.output().toBigIntegerExact())
                    .put("total_tokens", row.total().toBigIntegerExact())
                    .put("estimated_total_tokens", row.estimatedTotal().toBigIntegerExact());
        }
        return json(200, result);
    }

    private static long attributionMillis(GatewayRequest request, String field) {
        String value = filter(request, field, 15);
        if (value == null || !value.matches("0|[1-9][0-9]*")) throw new BadInput("Missing or invalid " + field);
        long millis = Long.parseLong(value);
        if (millis > 253_402_300_799_999L) throw new BadInput("Invalid " + field);
        return millis;
    }

    static String requestId(GatewayRequest request) {
        java.util.Map<String, List<String>> query;
        try {
            query = request.queryParams();
        } catch (IllegalArgumentException malformed) {
            return null;
        }
        if (!query.keySet().equals(Set.of("request_id"))) return null;
        var ids = query.get("request_id");
        if (ids.size() != 1) return null;
        var id = ids.getFirst();
        return id.length() == 36 && id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}") ? id : null;
    }

    private static GatewayResponse diagnostics(GatewayRequest request, LlmUsageStore usage) throws SQLException {
        if (!request.queryParams().keySet().equals(Set.of("request_id")))
            throw new BadInput("Expected exactly one request_id filter");
        String id = filter(request, "request_id", 36);
        if (!id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw new BadInput("Invalid request_id");
        var result = JSON.createObjectNode().put("request_id", id);
        appendAttempts(
                result.putArray("attempts"),
                usage.diagnostics(team(request), id),
                java.util.Map.of(),
                isPlatform(request));
        return json(200, result);
    }

    static GatewayResponse explain(
            LlmUsageStore usage, String scope, String id, boolean operator, String identityKey, String sessionSubject)
            throws SQLException {
        if (!(operator || identityKey != null || sessionSubject != null))
            return json(200, JSON.createObjectNode().put("request_id", id).putNull("explanation"))
                    .withNoStore();
        var explanation = usage.explanation(scope, id, identityKey, operator ? null : sessionSubject);
        return renderExplanation(usage, scope, id, operator, explanation, null);
    }

    static GatewayResponse explainCaller(LlmUsageStore usage, String scope, String id, String identityKey)
            throws SQLException {
        if (!(usage instanceof LlmAsyncUsageStore async)) return explain(usage, scope, id, false, identityKey, null);
        var view = async.callerExplanation(scope, id, identityKey);
        return renderExplanation(
                usage,
                scope,
                id,
                false,
                view == null ? null : view.explanation(),
                view == null ? java.util.List.of() : view.attempts());
    }

    private static GatewayResponse renderExplanation(
            LlmUsageStore usage,
            String scope,
            String id,
            boolean operator,
            LlmUsageStore.RouteExplanation explanation,
            java.util.List<LlmUsageStore.Attempt> callerAttempts)
            throws SQLException {
        var result = JSON.createObjectNode().put("request_id", id).putNull("explanation");
        if (explanation == null) {
            if (operator) {
                var attempts = usage.explanationAttempts(scope, id);
                if (!attempts.isEmpty()) {
                    var historical = result.putObject("explanation")
                            .put("alias", attempts.getFirst().alias())
                            .putNull("strategy")
                            .putNull("status")
                            .putNull("selected_provider_id")
                            .put("reason", "historical_attempts_only");
                    historical.putArray("skips");
                    appendAttempts(
                            historical.putArray("attempts"),
                            attempts,
                            java.util.Map.of(),
                            LlmRegistry.PLATFORM.equals(scope));
                }
            }
            return json(200, result).withNoStore();
        }
        var view = result.putObject("explanation")
                .put("alias", explanation.alias())
                .put("strategy", explanation.strategy())
                .put("status", explanation.status())
                .put("reason", explanation.reason());
        var rows = view.putArray("skips");
        var summaryReasons = new HashSet<String>();
        for (var skip : explanation.skips()) {
            if (!operator && !summaryReasons.add(skip.reason())) continue;
            var row = rows.addObject().put("reason", skip.reason());
            if (operator) row.put("provider_id", skip.providerId());
        }
        boolean streaming = "stream_opened".equals(explanation.reason());
        if (operator || streaming) {
            var attempts = callerAttempts == null ? usage.explanationAttempts(scope, id) : callerAttempts;
            // Semantic probes use a separately registered embedding alias, but share the request ID.
            var inference = attempts.reversed().stream()
                    .filter(attempt -> !LlmRoutingSignal.Kind.EMBEDDINGS.name().equals(attempt.operation())
                            || Objects.equals(explanation.alias(), attempt.alias()))
                    .findFirst()
                    .orElse(null);
            if (streaming && inference != null)
                view.put("attempt_outcome", inference.outcome().toLowerCase(Locale.ROOT));
            if (operator) {
                String reason = explanation.reason();
                view.put(
                        "selected_provider_id",
                        inference == null
                                        || "cache_hit".equals(reason)
                                        || "semantic_cache_hit".equals(reason)
                                        || "ensemble".equals(explanation.strategy())
                                ? null
                                : inference.providerId());
                var failures = new java.util.HashMap<Integer, String>();
                explanation.attemptFailures().forEach(failure -> failures.put(failure.ordinal(), failure.reason()));
                appendAttempts(view.putArray("attempts"), attempts, failures, LlmRegistry.PLATFORM.equals(scope));
            }
        }
        return json(200, result).withNoStore();
    }

    private static void appendAttempts(
            ArrayNode rows,
            List<LlmUsageStore.Attempt> attempts,
            java.util.Map<Integer, String> failures,
            boolean includeAccount) {
        for (var attempt : attempts) {
            var row = rows.addObject()
                    .put("attempt", attempt.ordinal())
                    .put(
                            "operation",
                            attempt.operation() == null
                                    ? null
                                    : attempt.operation().toLowerCase(Locale.ROOT))
                    .put("alias", attempt.alias())
                    .put("provider_id", attempt.providerId())
                    .put("provider_model", attempt.providerModel())
                    .put("fallback", attempt.fallback())
                    .put("streaming", attempt.streaming())
                    .put("started_ms", attempt.startedMillis())
                    .put("outcome", attempt.outcome().toLowerCase(Locale.ROOT))
                    .put("usage_state", attempt.usageState())
                    .put("duration_ns", attempt.durationNanos())
                    .put("first_content_ns", attempt.firstContentNanos());
            if (includeAccount) row.put("account_id", attempt.accountId());
            if (attempt.audioDurationMillis() != null) row.put("audio_duration_ms", attempt.audioDurationMillis());
            String failure = failures.get(attempt.ordinal());
            if (failure != null) row.put("reason", failure);
            row.putObject("tokens")
                    .put("input", attempt.inputTokens())
                    .put("output", attempt.outputTokens())
                    .put("total", attempt.totalTokens());
        }
    }

    private void registerSpend(Router router, LlmSpendStore spend) {
        for (String base : List.of(BASE, CATALOG)) {
            String pricing = base + "pricing/{id}";
            router.get(
                    pricing,
                    secure(
                            "llm_price",
                            AuditAction.READ,
                            r -> json(200, priceView(spend.pricing(id(r), pricedModel(r))))));
            router.put(pricing, secure("llm_price", AuditAction.UPDATE, r -> {
                String model = pricedModel(r);
                var b = body(r, "version", "price");
                var value = b.get("price");
                if (value == null) throw new BadInput("Expected price or explicit null");
                LlmSpendStore.Price price = value.isNull() ? null : price(value);
                return json(200, priceView(spend.replacePricing(id(r), model, version(b, false), price)));
            }));
            router.get(base + "spend", secure("llm_spend", AuditAction.READ, r -> {
                if (!Set.of("caller_id", "model_id", "provider_id")
                        .containsAll(r.queryParams().keySet())) throw new BadInput("Unsupported spend filter");
                var result = JSON.createObjectNode();
                var totals = result.putArray("estimated_spend");
                for (var total : spend.totals(
                        team(r), filter(r, "caller_id", 64), filter(r, "model_id", 36), filter(r, "provider_id", 36)))
                    totals.add(spendView(total));
                return json(200, result);
            }));
        }
        router.get(
                BASE + "budget",
                secure("llm_budget", AuditAction.READ, r -> json(200, budgetView(spend.budget(team(r))))));
        router.put(BASE + "budget", secure("llm_budget", AuditAction.UPDATE, r -> {
            var b = body(r, "version", "currency", "daily_limit", "period", "timezone", "limit");
            var terms = budgetTerms(b);
            LlmSpendStore.Budget budget;
            try {
                budget = new LlmSpendStore.Budget(
                        version(b, false), currency(b), terms.limit(), terms.period(), terms.timezone());
            } catch (IllegalArgumentException e) {
                throw new BadInput(e.getMessage());
            }
            if (b.has("daily_limit")) {
                var current = spend.budget(team(r)).budget();
                requireLegacyDayVersion(budget.version(), current.version(), current.period(), current.timezone());
            }
            return json(200, budgetView(spend.replaceBudget(team(r), budget)));
        }));
        for (var scope : LlmSpendStore.Scope.values()) {
            String path = BASE + "budgets/" + scope.wireName() + "/{id}";
            router.get(path, secure("llm_budget", AuditAction.READ, r -> {
                String subject = budgetSubject(r, scope);
                return json(200, scopedBudgetView(scope, subject, spend.scopedBudget(team(r), scope, subject)));
            }));
            router.put(path, secure("llm_budget", AuditAction.UPDATE, r -> {
                String subject = budgetSubject(r, scope);
                var input = body(
                        r,
                        "version",
                        "currency",
                        "daily_limit",
                        "period",
                        "timezone",
                        "limit",
                        "enforcement",
                        "thresholds_pct");
                var budget = scopedBudget(input);
                if (scope == LlmSpendStore.Scope.MEMBER
                        && (budget.enforcement() != LlmSpendStore.Enforcement.BLOCK
                                || !budget.thresholds().isEmpty()))
                    throw new BadInput("Per-member budgets require block enforcement without alerts");
                if (input.has("daily_limit")) {
                    var current = spend.scopedBudget(team(r), scope, subject).budget();
                    requireLegacyDayVersion(budget.version(), current.version(), current.period(), current.timezone());
                }
                return json(
                        200,
                        scopedBudgetView(scope, subject, spend.replaceScopedBudget(team(r), scope, subject, budget)));
            }));
        }
        registerConditionalBudgets(router, spend);
        String tagPath = BASE + "budget-tags/{kind}/{id}";
        router.get(
                tagPath,
                secure("llm_budget", AuditAction.READ, r -> json(200, budgetTagsView(spend.budgetTags(tagKey(r))))));
        router.put(tagPath, secure("llm_budget", AuditAction.UPDATE, r -> {
            var input = body(r, "version", "tags");
            var key = tagKey(r);
            try {
                var assignment =
                        new LlmBudgetTags.Assignment(version(input, false), LlmResourceTags.read(input.path("tags")));
                return json(200, budgetTagsView(spend.replaceBudgetTags(key, assignment)));
            } catch (IllegalArgumentException invalid) {
                throw new BadInput("Invalid budget tags");
            }
        }));
        router.get(BASE + "budget-alerts", secure("llm_budget_alert", AuditAction.READ, r -> {
            var result = JSON.createObjectNode();
            var items = result.putArray("items");
            for (var alert : spend.alerts(team(r), budgetAlertLimit(r))) items.add(budgetAlertView(alert));
            return json(200, result);
        }));
    }

    private static ObjectNode budgetTagsView(LlmBudgetTags.Assignment row) {
        var result = JSON.createObjectNode().put("version", row.version());
        row.tags().forEach(result.putObject("tags")::put);
        return result;
    }

    private static LlmBudgetTags.Key tagKey(GatewayRequest r) {
        String kind = r.pathParam("kind");
        String subject = id(r);
        if (!Set.of("team", "caller", "member", "model", "target").contains(kind)
                || !subject.matches(
                        switch (kind) {
                            case "caller" -> "[A-Za-z0-9_-]{1,64}";
                            case "target" -> "[A-Za-z0-9_-]{1,36}:[A-Za-z0-9_-]{1,36}";
                            default -> "[A-Za-z0-9_-]{1,36}";
                        })) throw new BadInput("Invalid budget tag subject");
        return new LlmBudgetTags.Key(team(r), kind + "/" + subject);
    }

    private void registerConditionalBudgets(Router router, LlmSpendStore spend) {
        var path = BASE + "conditional-budgets";
        var item = path + "/{id}";
        var resource = "llm_conditional_budget";
        router.get(path, secure(resource, AuditAction.READ, r -> {
            var result = JSON.createObjectNode();
            var items = result.putArray("items");
            for (var policy : spend.conditionalBudgets(team(r))) items.add(conditionalBudgetView(policy));
            return json(200, result);
        }));
        router.get(
                item,
                secure(
                        resource,
                        AuditAction.READ,
                        r -> json(
                                200, conditionalBudgetView(spend.conditionalBudget(team(r), conditionalBudgetId(r))))));
        router.post(path, secure(resource, AuditAction.CREATE, r -> {
            var input = body(r, "match", "currency", "period", "timezone", "limit");
            var match = conditionalBudgetMatch(team(r), input.get("match"));
            return json(
                    201, conditionalBudgetView(spend.createConditionalBudget(team(r), match, conditionalTerms(input))));
        }));
        router.put(item, secure(resource, AuditAction.UPDATE, r -> {
            var input = body(r, "version", "currency", "period", "timezone", "limit");
            return json(
                    200,
                    conditionalBudgetView(spend.replaceConditionalBudget(
                            team(r), conditionalBudgetId(r), version(input, false), conditionalTerms(input))));
        }));
        router.delete(item, secure(resource, AuditAction.DELETE, r -> {
            if (r.queryParams().size() != 1) throw new BadInput("Delete requires exactly one version");
            spend.deleteConditionalBudget(team(r), conditionalBudgetId(r), deleteVersion(r));
            return GatewayResponse.empty(204);
        }));
    }

    private static String conditionalBudgetId(GatewayRequest request) {
        String id = id(request);
        if (id == null || !id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new BadInput("Invalid conditional budget ID");
        return id;
    }

    private LlmSpendStore.ConditionalSelectors conditionalBudgetMatch(String team, JsonNode value) throws SQLException {
        if (!(value instanceof ObjectNode object) || object.isEmpty())
            throw new BadInput("Expected at least one conditional spend selector");
        var providerTags = new TreeMap<String, String>();
        var accountTags = new TreeMap<String, String>();
        var callerTags = new TreeMap<String, String>();
        var modelTags = new TreeMap<String, String>();
        for (var entry : object.properties()) {
            String key = entry.getKey();
            if (Set.of("caller_id", "model_id", "provider_id", "provider_account_id", "member_id")
                    .contains(key)) continue;
            if (!entry.getValue().isTextual()) throw new BadInput("Invalid conditional spend selector");
            if (key.startsWith("tag:"))
                callerTags.put(key.substring("tag:".length()), entry.getValue().textValue());
            else if (key.startsWith("model_tag:"))
                modelTags.put(
                        key.substring("model_tag:".length()), entry.getValue().textValue());
            else if (key.startsWith(LlmResourceTags.PROVIDER_CONDITION_PREFIX))
                providerTags.put(
                        key.substring(LlmResourceTags.PROVIDER_CONDITION_PREFIX.length()),
                        entry.getValue().textValue());
            else if (key.startsWith(LlmResourceTags.ACCOUNT_CONDITION_PREFIX))
                accountTags.put(
                        key.substring(LlmResourceTags.ACCOUNT_CONDITION_PREFIX.length()),
                        entry.getValue().textValue());
            else throw new BadInput("Invalid conditional spend selector");
        }
        String caller = object.has("caller_id") ? field(object, "caller_id", 64, null) : null;
        String model = object.has("model_id") ? field(object, "model_id", 36, null) : null;
        String provider = object.has("provider_id") ? field(object, "provider_id", 36, null) : null;
        String account = object.has("provider_account_id") ? field(object, "provider_account_id", 36, null) : null;
        String member = object.has("member_id") ? field(object, "member_id", 36, null) : null;
        LlmSpendStore.ConditionalSelectors match;
        try {
            match = new LlmSpendStore.ConditionalSelectors(
                    new LlmQuotaPolicy.Match(caller, model, provider),
                    providerTags,
                    account,
                    accountTags,
                    member,
                    callerTags,
                    modelTags);
        } catch (IllegalArgumentException e) {
            throw new BadInput(e.getMessage());
        }
        if (model != null)
            registry.model(team, model).filter(row -> model.equals(row.id())).orElseThrow();
        if (provider != null)
            registry.provider(team, provider)
                    .filter(row -> provider.equals(row.id()))
                    .orElseThrow();
        return match;
    }

    private static LlmSpendStore.ConditionalTerms conditionalTerms(ObjectNode input) {
        var terms = budgetTerms(input);
        try {
            return new LlmSpendStore.ConditionalTerms(currency(input), terms.limit(), terms.period(), terms.timezone());
        } catch (IllegalArgumentException e) {
            throw new BadInput(e.getMessage());
        }
    }

    private static ObjectNode conditionalBudgetView(LlmSpendStore.ConditionalBudgetState state) {
        var budget = state.budget();
        var terms = budget.terms();
        var result = budgetView(
                        budget.version(),
                        terms.limit(),
                        terms.period(),
                        terms.timezone(),
                        state.startsAtMs(),
                        state.resetsAtMs(),
                        state.totals())
                .put("id", budget.id());
        result.remove("daily_limit");
        var match = result.putObject("match");
        var selectors = budget.selectors();
        selectors.callerTags().forEach((key, value) -> match.put("tag:" + key, value));
        selectors.modelTags().forEach((key, value) -> match.put("model_tag:" + key, value));
        var ids = selectors.ids();
        if (ids.callerId() != null) match.put("caller_id", ids.callerId());
        if (ids.modelId() != null) match.put("model_id", ids.modelId());
        if (ids.providerId() != null) match.put("provider_id", ids.providerId());
        if (selectors.accountId() != null) match.put("provider_account_id", selectors.accountId());
        if (selectors.memberId() != null) match.put("member_id", selectors.memberId());
        selectors
                .providerTags()
                .forEach((key, value) -> match.put(LlmResourceTags.PROVIDER_CONDITION_PREFIX + key, value));
        selectors
                .accountTags()
                .forEach((key, value) -> match.put(LlmResourceTags.ACCOUNT_CONDITION_PREFIX + key, value));
        return result;
    }

    private String budgetSubject(GatewayRequest request, LlmSpendStore.Scope scope) throws SQLException {
        String subject = id(request);
        if (scope == LlmSpendStore.Scope.MEMBER && !team(request).equals(subject)) throw new NoSuchElementException();
        int max = scope == LlmSpendStore.Scope.PROVIDER ? 36 : 64;
        if (subject == null || subject.length() > max || !subject.matches("[A-Za-z0-9_-]+"))
            throw new BadInput("Invalid budget subject ID");
        if (scope == LlmSpendStore.Scope.PROVIDER)
            registry.provider(team(request), subject)
                    .filter(provider -> subject.equals(provider.id())
                            && (team(request).equals(provider.teamId())
                                    || LlmRegistry.PLATFORM.equals(provider.teamId())))
                    .orElseThrow();
        return subject;
    }

    private record BudgetTerms(BigDecimal limit, LlmSpendStore.Period period, String timezone) {}

    private static void requireLegacyDayVersion(
            long requested, long current, LlmSpendStore.Period period, String timezone) {
        if (requested != current || !period.isUtcDay(timezone)) throw new LlmRegistry.Conflict();
    }

    private static BudgetTerms budgetTerms(ObjectNode input) {
        if (input.has("daily_limit")) {
            if (input.has("limit") || input.has("period") || input.has("timezone"))
                throw new BadInput("Use daily_limit alone or specify period and limit");
            return new BudgetTerms(money(input, "daily_limit", true), LlmSpendStore.Period.DAY, "UTC");
        }
        if (!input.has("limit")) throw new BadInput("Expected a budget limit or explicit null");
        try {
            var period = LlmSpendStore.Period.fromWireName(field(input, "period", 7, null));
            return new BudgetTerms(money(input, "limit", true), period, field(input, "timezone", 64, "UTC"));
        } catch (IllegalArgumentException e) {
            throw new BadInput(e.getMessage());
        }
    }

    private static LlmSpendStore.ScopedBudget scopedBudget(ObjectNode input) {
        var terms = budgetTerms(input);
        var enforcement =
                switch (field(input, "enforcement", 5, null)) {
                    case "block" -> LlmSpendStore.Enforcement.BLOCK;
                    case "warn" -> LlmSpendStore.Enforcement.WARN;
                    default -> throw new BadInput("Expected block or warn enforcement");
                };
        var thresholdsNode = input.path("thresholds_pct");
        if (!thresholdsNode.isArray() || thresholdsNode.size() > 20)
            throw new BadInput("Expected up to 20 budget thresholds");
        var thresholds = new ArrayList<Integer>(thresholdsNode.size());
        for (var value : thresholdsNode) {
            if (!value.isIntegralNumber() || !value.canConvertToInt())
                throw new BadInput("Expected integer budget thresholds");
            thresholds.add(value.intValue());
        }
        try {
            return new LlmSpendStore.ScopedBudget(
                    version(input, false),
                    currency(input),
                    terms.limit(),
                    enforcement,
                    thresholds,
                    terms.period(),
                    terms.timezone());
        } catch (IllegalArgumentException e) {
            throw new BadInput(e.getMessage());
        }
    }

    private static int budgetAlertLimit(GatewayRequest request) {
        var params = request.queryParams();
        if (params.isEmpty()) return 50;
        var values = params.get("limit");
        if (params.size() != 1
                || values == null
                || values.size() != 1
                || !values.getFirst().matches("[1-9][0-9]{0,2}"))
            throw new BadInput("Expected one limit between 1 and 100");
        int limit = Integer.parseInt(values.getFirst());
        if (limit > 100) throw new BadInput("Expected one limit between 1 and 100");
        return limit;
    }

    private static ObjectNode budgetAlertView(LlmSpendStore.Alert alert) {
        var result = JSON.createObjectNode()
                .put("id", alert.id())
                .put("scope", alert.scope().name().toLowerCase(Locale.ROOT))
                .put("subject_id", alert.subject())
                .put("threshold_pct", alert.thresholdPercent())
                .put("period_start_ms", alert.startsAtMs())
                .put("resets_at_ms", alert.resetsAtMs())
                .put("currency", alert.currency().name())
                .put("period", alert.period().wireName())
                .put("limit", moneyText(alert.limit()))
                .put("charged", moneyText(alert.charged()))
                .put("created_at_ms", alert.createdAtMs())
                .put("status", alert.status().name().toLowerCase(Locale.ROOT))
                .put("attempts", alert.attempts())
                .put("next_attempt_at_ms", alert.nextAttemptAtMs());
        return alert.period() == LlmSpendStore.Period.DAY
                ? result.put("daily_limit", moneyText(alert.limit()))
                : result.putNull("daily_limit");
    }

    private String pricedModel(GatewayRequest r) throws SQLException {
        var provider = registry.provider(team(r), id(r)).orElseThrow();
        if (!provider.teamId().equals(team(r))) throw new NoSuchElementException();
        String model = filter(r, "model", 255);
        if (model == null || r.queryParams().size() != 1 || model.chars().anyMatch(Character::isISOControl))
            throw new BadInput("Expected one upstream model identifier");
        return model;
    }

    private static LlmSpendStore.Price price(JsonNode node) {
        if (!node.isObject()
                || !Set.of(
                                "currency",
                                "input_per_million",
                                "cached_input_per_million",
                                "output_per_million",
                                "hold",
                                "audio_per_second")
                        .containsAll(node.propertyNames())) throw new BadInput("Invalid upstream model price");
        try {
            return new LlmSpendStore.Price(
                    currency(node),
                    money(node, "input_per_million", false),
                    money(node, "cached_input_per_million", true),
                    money(node, "output_per_million", false),
                    money(node, "hold", false),
                    money(node, "audio_per_second", true));
        } catch (IllegalArgumentException e) {
            throw new BadInput(e.getMessage());
        }
    }

    private static LlmSpendStore.Currency currency(JsonNode node) {
        var value = node.path("currency");
        if (value.isTextual()) {
            try {
                return LlmSpendStore.Currency.valueOf(value.textValue());
            } catch (IllegalArgumentException ignored) {
                // Only currencies exposed by the operator contract are enabled.
            }
        }
        throw new BadInput("Unsupported currency");
    }

    private static BigDecimal money(JsonNode parent, String name, boolean optional) {
        var value = parent.get(name);
        if (optional && (value == null || value.isNull())) return null;
        if (value == null || !value.isTextual() || !value.textValue().matches("[0-9]{1,9}(\\.[0-9]{1,6})?"))
            throw new BadInput("Expected a decimal string for " + name);
        return new BigDecimal(value.textValue());
    }

    private static String moneyText(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static ObjectNode priceView(LlmSpendStore.Pricing pricing) {
        var result = JSON.createObjectNode().put("version", pricing.version());
        var price = pricing.price();
        if (price == null) return result.putNull("price");
        var fields = result.putObject("price")
                .put("currency", price.currency().name())
                .put("input_per_million", moneyText(price.input()))
                .put("cached_input_per_million", moneyText(price.cachedInput()))
                .put("output_per_million", moneyText(price.output()))
                .put("hold", moneyText(price.hold()));
        if (price.audioPerSecond() != null) fields.put("audio_per_second", moneyText(price.audioPerSecond()));
        return result;
    }

    private static ObjectNode spendView(LlmSpendStore.Totals total) {
        return JSON.createObjectNode()
                .put("currency", total.currency().name())
                .put("estimated", moneyText(total.estimated()))
                .put("held", moneyText(total.held()))
                .put("uncertain", moneyText(total.uncertain()));
    }

    private static ObjectNode budgetView(LlmSpendStore.BudgetState state) {
        var budget = state.budget();
        return budgetView(
                budget.version(),
                budget.limit(),
                budget.period(),
                budget.timezone(),
                state.startsAtMs(),
                state.resetsAtMs(),
                state.totals());
    }

    private static ObjectNode scopedBudgetView(
            LlmSpendStore.Scope scope, String subject, LlmSpendStore.ScopedBudgetState state) {
        var budget = state.budget();
        var result = budgetView(
                        budget.version(),
                        budget.limit(),
                        budget.period(),
                        budget.timezone(),
                        state.startsAtMs(),
                        state.resetsAtMs(),
                        state.totals())
                .put("scope", scope.wireName())
                .put("subject_id", subject)
                .put("enforcement", budget.enforcement().name().toLowerCase(Locale.ROOT));
        if (scope == LlmSpendStore.Scope.MEMBER) {
            result.put("totals_scope", "all_members").putNull("remaining").putNull("overrun");
        }
        var thresholds = result.putArray("thresholds_pct");
        budget.thresholds().forEach(thresholds::add);
        return result;
    }

    private static ObjectNode budgetView(
            long version,
            BigDecimal limit,
            LlmSpendStore.Period period,
            String timezone,
            long startsAt,
            long resetsAt,
            LlmSpendStore.Totals totals) {
        var result = spendView(totals)
                .put("version", version)
                .put("period", period.wireName())
                .put("timezone", timezone)
                .put("period_start_ms", startsAt)
                .put("resets_at_ms", resetsAt)
                .putNull("daily_limit");
        if (limit == null) return result.putNull("limit").putNull("remaining").putNull("overrun");
        if (period.isUtcDay(timezone)) result.put("daily_limit", moneyText(limit));
        BigDecimal balance = limit.subtract(totals.charged());
        return result.put("limit", moneyText(limit))
                .put("remaining", moneyText(balance.max(BigDecimal.ZERO)))
                .put("overrun", moneyText(balance.negate().max(BigDecimal.ZERO)));
    }

    public void register(Router router, LlmUsageStore usage, LlmQuotaStore quotas) {
        register(router, usage);
        new LlmQuotaManagementApi(quotas).register(router, this::secure, LlmManagementApi::body);
        for (String base : List.of(BASE, CATALOG)) {
            for (var scope : LlmQuotaStore.Scope.values()) {
                String path = base + "quotas/"
                        + (switch (scope) {
                            case CALLER -> "callers";
                            case MODEL -> "models";
                            case TARGET -> "targets";
                        }) + "/{id}";
                router.get(
                        path,
                        secure("llm_quota", AuditAction.READ, r -> json(200, view(quotas.get(team(r), scope, id(r))))));
                router.put(path, secure("llm_quota", AuditAction.UPDATE, r -> {
                    var b = body(r, "version", "rpm", "concurrency", "tpm", "daily_tokens");
                    var limits = new LlmQuotaStore.Limits(
                            limit(b, "rpm"), limit(b, "concurrency"), limit(b, "tpm"), limit(b, "daily_tokens"));
                    return json(200, view(quotas.replace(team(r), scope, id(r), version(b, false), limits)));
                }));
            }
        }
    }

    public void registerProviderAccounts(Router router, LlmProviderAccountStore accounts) {
        String path = CATALOG + "providers/{id}/accounts";
        router.get(
                path,
                secure(
                        "llm_provider_account",
                        AuditAction.READ,
                        r -> json(200, accountView(accounts.settings(id(r))))));
        router.put(path + "/primary", secure("llm_provider_account", AuditAction.UPDATE, r -> {
            var input = body(r, "provider_version", "tags");
            if (!input.has("tags")) throw new BadInput("Expected provider account tags");
            var provider = requireAccountProvider(r, accountProviderVersion(input));
            return json(
                    200,
                    accountView(accounts.replacePrimaryTags(provider.id(), provider.version(), accountTags(input))));
        }));
        router.put(path + "/secondary", secure("llm_provider_account", AuditAction.UPDATE, r -> {
            var input = body(r, "provider_version", "version", "enabled", "secret", "tags");
            if (!input.has("enabled")) throw new BadInput("Expected boolean enabled");
            boolean enabled = enabled(input, false);
            long version = version(input, false);
            long providerVersion = accountProviderVersion(input);
            var provider = requireAccountProvider(r, providerVersion);
            var tags = accountTags(input);
            boolean replace = input.has("secret");
            String secret = replace && !input.get("secret").isNull() ? field(input, "secret", 8192, null) : null;
            if (secret != null) validateProviderSecret(provider.adapter(), provider.baseUrl(), secret);
            try {
                return json(
                        200,
                        accountView(accounts.replaceSecondary(
                                provider.id(), providerVersion, version, enabled, replace, secret, tags)));
            } catch (IllegalArgumentException invalid) {
                throw new BadInput("An enabled secondary account requires a key for the current provider endpoint");
            }
        }));
    }

    private LlmRegistry.Provider requireAccountProvider(GatewayRequest request, long providerVersion)
            throws SQLException {
        var provider = registry.provider(LlmRegistry.PLATFORM, id(request)).orElseThrow();
        if (!LlmProviderAccountStore.supports(provider.adapter()))
            throw new BadInput("Provider adapter does not support API-key accounts");
        if (provider.version() != providerVersion) throw new LlmRegistry.Conflict();
        return provider;
    }

    private static Map<String, String> accountTags(ObjectNode input) {
        try {
            return input.has("tags") ? LlmResourceTags.read(input.get("tags")) : null;
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
    }

    private static long accountProviderVersion(ObjectNode input) {
        var value = input.get("provider_version");
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
            throw new BadInput("Updates require an integer provider_version");
        return value.longValue();
    }

    private static ObjectNode accountView(LlmProviderAccountStore.Settings settings) {
        var result = JSON.createObjectNode()
                .put("provider_id", settings.providerId())
                .put("provider_version", settings.providerVersion());
        var accounts = result.putArray("accounts");
        for (var account : settings.accounts()) {
            var row = accounts.addObject()
                    .put("id", account.id())
                    .put("slot", account.primary() ? "primary" : "secondary")
                    .put("version", account.version())
                    .put("enabled", account.enabled())
                    .put("has_secret", account.hasSecret())
                    .put("needs_rotation", account.needsRotation())
                    .put("cooldown_until_ms", account.cooldownUntilMillis())
                    .put("last_rate_limit_at_ms", account.lastRateLimitAtMillis())
                    .put("rate_limit_count", account.rateLimitCount())
                    .put("attempts_24h", account.attempts24h())
                    .put("input_tokens_24h", account.inputTokens24h())
                    .put("output_tokens_24h", account.outputTokens24h())
                    .put("last_reason", account.lastReason());
            account.tags().forEach(row.putObject("tags")::put);
        }
        return result;
    }

    private static Long limit(ObjectNode b, String field) {
        var value = b.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1)
            throw new BadInput("Expected a positive integer for " + field);
        return value.longValue();
    }

    private static ObjectNode view(LlmQuotaStore.Policy p) {
        return JSON.createObjectNode()
                .put("version", p.version())
                .put("rpm", p.limits().rpm())
                .put("concurrency", p.limits().concurrency())
                .put("tpm", p.limits().tpm())
                .put("daily_tokens", p.limits().dailyTokens());
    }

    private static String filter(GatewayRequest r, String name, int max) {
        var values = r.queryParams().get(name);
        if (values == null) return null;
        if (values.size() != 1
                || values.getFirst().isBlank()
                || values.getFirst().length() > max) throw new BadInput("Invalid usage filter");
        return values.getFirst();
    }

    public void register(Router router) {
        registerRegistry(router, BASE);
        registerRegistry(router, CATALOG);
        String grants = CATALOG + "models/{id}/teams";
        router.get(grants, secure("llm_team_grant", AuditAction.READ, r -> {
            registry.model(LlmRegistry.PLATFORM, id(r)).orElseThrow();
            var teams = registry.modelTeams(id(r), after(r), PAGE_SIZE + 1);
            var page = JSON.createObjectNode();
            var items = page.putArray("items");
            teams.stream().limit(PAGE_SIZE).forEach(items::add);
            if (teams.size() > PAGE_SIZE) page.put("next", teams.get(PAGE_SIZE - 1));
            return json(200, page);
        }));
        router.put(grants + "/{grant_team}", secure("llm_team_grant", AuditAction.CREATE, r -> {
            body(r);
            registry.grantModel(id(r), grantTeam(r));
            return GatewayResponse.empty(204);
        }));
        router.delete(grants + "/{grant_team}", secure("llm_team_grant", AuditAction.DELETE, r -> {
            registry.revokeModel(id(r), grantTeam(r));
            return GatewayResponse.empty(204);
        }));
    }

    private void registerRegistry(Router router, String base) {
        String providers = base + "providers";
        String models = base + "models";
        router.get(providers, secure("llm_provider", AuditAction.READ, this::listProviders));
        router.get(
                providers + "/{id}",
                secure(
                        "llm_provider",
                        AuditAction.READ,
                        r -> json(200, view(registry.provider(team(r), id(r)).orElseThrow(), team(r)))));
        router.post(providers, secure("llm_provider", AuditAction.CREATE, this::saveProvider));
        router.put(providers + "/{id}", secure("llm_provider", AuditAction.UPDATE, this::saveProvider));
        router.delete(providers + "/{id}", secure("llm_provider", AuditAction.DELETE, r -> {
            registry.deleteProvider(team(r), id(r), deleteVersion(r));
            return GatewayResponse.empty(204);
        }));
        router.get(models, secure("llm_model", AuditAction.READ, this::listModels));
        router.get(
                models + "/{id}",
                secure(
                        "llm_model",
                        AuditAction.READ,
                        r -> json(200, view(registry.model(team(r), id(r)).orElseThrow()))));
        String chatPolicy = models + "/{id}/chat-policy";
        router.get(chatPolicy, secure("llm_chat_policy", AuditAction.READ, "llm.manage", this::readChatPolicy));
        router.put(chatPolicy, secure("llm_chat_policy", AuditAction.UPDATE, this::replaceChatPolicy));
        router.post(chatPolicy + "/cache/purge", secure("llm_chat_policy", AuditAction.UPDATE, this::purgeChatCache));
        String fallbacks = models + "/{id}/fallbacks";
        router.get(fallbacks, secure("llm_model", AuditAction.READ, r -> {
            var current = registry.fallbacks(team(r), id(r));
            var result = JSON.createObjectNode().put("version", current.version());
            boolean weighted = current.strategy() != LlmRegistry.RoutingStrategy.FAILOVER
                    || current.primaryWeight() != 1
                    || current.targets().stream().anyMatch(target -> target.weight() != 1);
            if (weighted)
                result.put("strategy", current.strategy().wireName()).put("primary_weight", current.primaryWeight());
            boolean tiered = current.primaryPriorityTier() != 0
                    || current.targets().stream().anyMatch(target -> target.priorityTier() != 0);
            if (tiered) result.put("primary_priority", current.primaryPriorityTier());
            if (!current.routingTags().primary().isEmpty())
                current.routingTags().primary().forEach(result.putArray("primary_tags")::add);
            current.routingOptions().write(result);
            current.timeouts().primary().write(result, "primary_");
            current.responsesSurfaces().primary().write(result, "primary_responses_surface");
            if (!current.primaryNetworks().configured().isEmpty())
                current.primaryNetworks().configured().forEach(result.putArray("primary_allowed_cidrs")::add);
            current.effortMappings().primary().write(result, "primary_effort_mapping");
            current.instructionPolicies().primary().write(result, "primary_mid_conversation_system");
            if (!LlmRetryPolicy.DEFAULT.equals(current.retryPolicy()))
                result.set("retry_policy", current.retryPolicy().toJson());
            if (current.healthPolicy() != null) {
                result.set("health_policy", current.healthPolicy().toJson());
                var entry = registry.model(team(r), id(r)).orElseThrow();
                var targetHealth = result.putArray("target_health");
                var local = callers == null ? null : callers.localHealthForManagement();
                var health = local == null
                        ? registry.targetHealth(team(r), entry.name(), current.version())
                        : registry.targetHealth(team(r), entry.name(), current.version(), local);
                for (var target : health) {
                    var state = targetHealth
                            .addObject()
                            .put("provider_id", target.providerId())
                            .put("status", target.phase().name().toLowerCase(java.util.Locale.ROOT));
                    if (target.background() != null) {
                        state.put("last_check_at_ms", target.background().checkedAt());
                        if (target.background().statusCode() != null)
                            state.put("last_check_status", target.background().statusCode());
                    }
                }
            }
            var items = result.putArray("targets");
            for (var t : current.targets()) {
                var item =
                        items.addObject().put("provider_id", t.providerId()).put("provider_model", t.providerModel());
                if (weighted) item.put("weight", t.weight());
                if (tiered) item.put("priority", t.priorityTier());
                var tags = current.routingTags().targets().get(t.providerId());
                if (tags != null) tags.forEach(item.putArray("tags")::add);
                var retries = current.routingOptions().targetRetries().get(t.providerId());
                if (retries != null) item.put("retries", retries);
                current.timeouts().get(t.providerId()).write(item, "");
                current.responsesSurfaces().get(t.providerId()).write(item, "responses_surface");
                if (!t.networks().configured().isEmpty())
                    t.networks().configured().forEach(item.putArray("allowed_cidrs")::add);
                current.effortMappings().get(t.providerId()).write(item, "effort_mapping");
                current.instructionPolicies().get(t.providerId()).write(item, "mid_conversation_system");
            }
            return json(200, result);
        }));
        router.put(fallbacks, secure("llm_model", AuditAction.UPDATE, this::replaceFallbacks));
        router.post(models, secure("llm_model", AuditAction.CREATE, this::saveModel));
        router.put(models + "/{id}", secure("llm_model", AuditAction.UPDATE, this::saveModel));
        router.delete(models + "/{id}", secure("llm_model", AuditAction.DELETE, r -> {
            registry.deleteModel(team(r), id(r), deleteVersion(r));
            return GatewayResponse.empty(204);
        }));
    }

    private GatewayResponse readChatPolicy(GatewayRequest request) throws SQLException {
        requireChatModel(request);
        return json(200, chatPolicyView(registry.chatPolicy(team(request), id(request))));
    }

    private GatewayResponse purgeChatCache(GatewayRequest request) throws SQLException {
        var model = requireChatModel(request);
        if (model.capability() == LlmRegistry.Capability.RERANK)
            throw new BadInput("Response caching is unavailable for rerank aliases");
        long expected = version(body(request, "version"), false);
        var current = registry.chatPolicy(model.teamId(), model.id());
        if (expected != current.version()) throw new LlmRegistry.Conflict();
        // The policy version already scopes both cache layers and is monotonic across replicas.
        return json(200, chatPolicyView(registry.replaceChatPolicy(model, current)));
    }

    private GatewayResponse replaceChatPolicy(GatewayRequest request) throws SQLException {
        var model = requireChatModel(request);
        var input = body(
                request,
                "version",
                "guardrails",
                "cache_ttl_seconds",
                "cache_backend",
                "cache_scope",
                "external_guardrails",
                "semantic_cache",
                "semantic_routing",
                "ensemble",
                "headroom");
        var guardrails = input.get("guardrails");
        var ttl = input.path("cache_ttl_seconds");
        var backend = input.get("cache_backend");
        var scope = input.get("cache_scope");
        if (backend != null && !backend.isTextual())
            throw new BadInput("Expected auto, memory or shared for cache_backend");
        if (scope != null && !scope.isTextual()) throw new BadInput("Expected caller or team for cache_scope");
        if (guardrails == null || !ttl.isIntegralNumber() || !ttl.canConvertToInt())
            throw new BadInput("Expected guardrails and an integer cache TTL");
        String team = model.teamId();
        long expected = version(input, false);
        var current = registry.chatPolicy(team, model.id());
        if (expected != current.version()) throw new LlmRegistry.Conflict();
        var semanticInput = input.get("semantic_routing");
        var ensembleInput = input.get("ensemble");
        LlmRegistry.ChatPolicy policy;
        try {
            var external = externalChatPolicy(input.get("external_guardrails"), current);
            var semanticRouting = semanticInput == null
                    ? current.semanticRouting()
                    : semanticInput.isNull() ? null : LlmSemanticRouting.Settings.parse(semanticInput);
            var ensemble = ensembleInput == null
                    ? current.ensemble()
                    : ensembleInput.isNull() ? null : LlmChatEnsemble.Settings.parse(ensembleInput);
            policy = new LlmRegistry.ChatPolicy(
                    expected,
                    guardrails.isNull() ? null : LlmChatGuardrails.Policy.parse(guardrails),
                    ttl.intValue(),
                    external.config(),
                    external.credential(),
                    semanticChatPolicy(input.get("semantic_cache"), current, team, ttl.intValue()),
                    semanticRouting,
                    ensemble,
                    headroomPolicy(input.get("headroom"), current.headroom()),
                    backend == null
                            ? current.cacheBackend()
                            : LlmRegistry.CacheBackend.fromWireName(backend.textValue()),
                    scope == null ? current.cacheScope() : LlmRegistry.CacheScope.fromWireName(scope.textValue()));
        } catch (IllegalArgumentException invalid) {
            throw new BadInput("Invalid Chat policy");
        }
        if (policy.cacheScope() == LlmRegistry.CacheScope.TEAM
                && (model.capability() == LlmRegistry.Capability.RERANK || responsesPolicy(model.capability())))
            throw new BadInput("Only caller cache scope is supported for this model alias");
        if (responsesPolicy(model.capability())
                && (policy.guardrails() != null
                        || policy.externalGuardrails() != null
                        || policy.cacheTtlSeconds() != 0
                        || policy.semanticRouting() != null
                        || policy.ensemble() != null))
            throw new BadInput("Only Headroom is supported for this model alias");
        if (model.capability() == LlmRegistry.Capability.RERANK) {
            if (policy.cacheTtlSeconds() != 0
                    || policy.semanticCache() != null
                    || policy.semanticRouting() != null
                    || policy.ensemble() != null
                    || policy.headroom() != null
                    || policy.cacheBackend() == LlmRegistry.CacheBackend.SHARED
                    || policy.guardrails() != null
                            && policy.guardrails().rules().stream()
                                    .anyMatch(rule -> rule.direction() != LlmChatGuardrails.Direction.INPUT)
                    || policy.externalGuardrails() != null
                            && policy.externalGuardrails().direction() != LlmChatGuardrails.Direction.INPUT)
                throw new BadInput("Only input guardrails are supported for this rerank alias");
            return json(200, chatPolicyView(registry.replaceChatPolicy(model, policy)));
        }
        var routing = semanticInput == null ? null : policy.semanticRouting();
        var ensemble = ensembleInput == null ? null : policy.ensemble();
        if (routing == null && ensemble == null)
            return json(200, chatPolicyView(registry.replaceChatPolicy(team, model.id(), policy)));
        validateChatRouting(model, routing, ensemble);
        return json(200, chatPolicyView(registry.replaceChatPolicy(model, policy)));
    }

    private void validateChatRouting(
            LlmRegistry.Model model, LlmSemanticRouting.Settings routing, LlmChatEnsemble.Settings ensemble)
            throws SQLException {
        var selectedProviders = new HashSet<String>();
        if (routing != null) {
            selectedProviders.add(routing.defaultProviderId());
            if (routing.classifier() == null) {
                var embedding = requireEmbeddingModel(model.teamId(), routing.embeddingModelId());
                if (registry.provider(model.teamId(), embedding.providerId())
                        .filter(provider ->
                                embedding.providerId().equals(provider.id()) && ADAPTER.equals(provider.adapter()))
                        .isEmpty()) throw new BadInput("Select an OpenAI embedding model alias in this scope");
                for (var example : routing.examples()) selectedProviders.add(example.providerId());
            } else {
                var settings = routing.classifier();
                var classifier = registry.model(model.teamId(), settings.modelId())
                        .orElseThrow(() -> new BadInput("Select a classifier model alias in this scope"));
                if (classifier.capability() != LlmRegistry.Capability.SEMANTIC_CLASSIFIER
                        || !LlmNativeClassifier.supportsModel(settings.backend().adapter, classifier.providerModel())
                        || registry.provider(model.teamId(), classifier.providerId())
                                .filter(provider -> settings.backend().adapter.equals(provider.adapter()))
                                .isEmpty())
                    throw new BadInput("Select a compatible classifier model alias in this scope");
                for (var rule : settings.rules()) selectedProviders.add(rule.providerId());
            }
        }
        if (ensemble != null) {
            selectedProviders.addAll(ensemble.panelProviderIds());
            selectedProviders.add(ensemble.judgeProviderId());
        }
        var registered = registry.fallbacks(model.teamId(), model.id());
        if (registered.version() != model.version()) throw new LlmRegistry.Conflict();
        selectedProviders.remove(model.providerId());
        for (var target : registered.targets()) selectedProviders.remove(target.providerId());
        if (!selectedProviders.isEmpty()) throw new BadInput("Select providers registered to this Chat model alias");
    }

    private record ExternalChatPolicy(LlmExternalChatInspector.Config config, String credential) {
        @Override
        public String toString() {
            return "ExternalChatPolicy[enabled=" + (config != null) + "]";
        }
    }

    private ExternalChatPolicy externalChatPolicy(JsonNode input, LlmRegistry.ChatPolicy current) {
        if (input == null) return new ExternalChatPolicy(current.externalGuardrails(), current.inspectorCredential());
        if (input.isNull()) return new ExternalChatPolicy(null, null);
        if (!(input instanceof ObjectNode object)) throw new BadInput("Invalid external guardrail configuration");
        var configJson = object.deepCopy();
        var credential = configJson.remove("credential");
        var config = LlmExternalChatInspector.Config.parse(configJson);
        boolean changedInspector = current.externalGuardrails() == null
                || current.externalGuardrails().backend() != config.backend()
                || !current.externalGuardrails().credentialScope().equals(config.credentialScope());
        if (changedInspector) {
            if (current.inspectorCredential() != null && credential == null)
                throw new BadInput(
                        "A stored guardrail credential cannot be reused for a different endpoint or project");
            if (config.usesOperatorEndpoint()) {
                try {
                    targets.validate(config.endpoint());
                    if (config.service() instanceof LlmScreeningService.Presidio pipeline) {
                        targets.validate(pipeline.anonymizerEndpoint());
                    }
                } catch (RuntimeException invalid) {
                    throw new BadInput("Invalid or disallowed external guardrail endpoint");
                }
            }
        }
        if (credential != null && !credential.isNull() && !credential.isTextual())
            throw new BadInput("Invalid external guardrail credential");
        return new ExternalChatPolicy(
                config, credential == null ? current.inspectorCredential() : credential.textValue());
    }

    private LlmHeadroom.Policy headroomPolicy(JsonNode input, LlmHeadroom.Policy current) {
        if (input == null) return current;
        if (input.isNull()) return null;
        if (!(input instanceof ObjectNode object)) throw new BadInput("Invalid Headroom configuration");
        var configJson = object.deepCopy();
        var credential = configJson.remove("credential");
        var config = LlmHeadroom.Config.parse(configJson);
        boolean changedEndpoint =
                current == null || !current.config().endpoint().equals(config.endpoint());
        if (changedEndpoint) {
            if (current != null && current.credential() != null && credential == null)
                throw new BadInput(
                        "Changing the Headroom endpoint requires a replacement credential or explicit clear");
            try {
                targets.validate(config.endpoint());
            } catch (RuntimeException invalid) {
                throw new BadInput("Invalid or disallowed Headroom endpoint");
            }
        }
        if (credential != null && !credential.isNull() && !credential.isTextual())
            throw new BadInput("Invalid Headroom credential");
        String retained = current == null ? null : current.credential();
        return new LlmHeadroom.Policy(config, credential == null ? retained : credential.textValue());
    }

    private LlmSemanticChatCache.Settings semanticChatPolicy(
            JsonNode input, LlmRegistry.ChatPolicy current, String team, int ttl) throws SQLException {
        if (input == null) return ttl == 0 ? null : current.semanticCache();
        if (input.isNull()) return null;
        if (ttl == 0) throw new BadInput("Semantic caching requires a positive cache TTL");
        var settings = LlmSemanticChatCache.Settings.parse(input);
        if (settings.equals(current.semanticCache())) return settings;
        requireEmbeddingModel(team, settings.embeddingModelId());
        return settings;
    }

    private LlmRegistry.Model requireEmbeddingModel(String team, String modelId) throws SQLException {
        return registry.model(team, modelId)
                .filter(entry -> team.equals(entry.teamId())
                        && modelId.equals(entry.id())
                        && entry.capability() == LlmRegistry.Capability.EMBEDDINGS)
                .orElseThrow(() -> new BadInput("Select an embedding model alias in this scope"));
    }

    private LlmRegistry.Model requireChatModel(GatewayRequest request) throws SQLException {
        String team = team(request);
        String id = id(request);
        var model = registry.model(team, id)
                .filter(found -> team.equals(found.teamId()) && id.equals(found.id()))
                .orElseThrow();
        if (model.capability() != LlmRegistry.Capability.CHAT
                && model.capability() != LlmRegistry.Capability.CHAT_AUDIO_INPUT
                && model.capability() != LlmRegistry.Capability.CHAT_AUDIO_OUTPUT
                && model.capability() != LlmRegistry.Capability.GEMINI_GENERATE
                && model.capability() != LlmRegistry.Capability.RERANK
                && !responsesPolicy(model.capability()))
            throw new BadInput("This policy requires a Chat, rerank or Responses model alias");
        return model;
    }

    private static boolean responsesPolicy(LlmRegistry.Capability capability) {
        return capability == LlmRegistry.Capability.RESPONSES
                || capability == LlmRegistry.Capability.RESPONSES_BRIDGE
                || capability == LlmRegistry.Capability.RESPONSES_AUTO
                || capability == LlmRegistry.Capability.RESPONSES_STATE;
    }

    private static ObjectNode chatPolicyView(LlmRegistry.ChatPolicy policy) {
        var value = JSON.createObjectNode()
                .put("version", policy.version())
                .put("cache_ttl_seconds", policy.cacheTtlSeconds())
                .put("cache_backend", policy.cacheBackend().wireName())
                .put("cache_scope", policy.cacheScope().wireName());
        if (policy.headroom() != null)
            value.set(
                    "headroom",
                    policy.headroom()
                            .config()
                            .toJson()
                            .put("has_credential", policy.headroom().credential() != null));
        if (policy.guardrails() == null) value.putNull("guardrails");
        else value.set("guardrails", policy.guardrails().toJson());
        if (policy.externalGuardrails() != null)
            value.set(
                    "external_guardrails",
                    policy.externalGuardrails().toJson().put("has_credential", policy.inspectorCredential() != null));
        if (policy.semanticCache() != null)
            value.set("semantic_cache", policy.semanticCache().toJson());
        if (policy.semanticRouting() != null)
            value.set("semantic_routing", policy.semanticRouting().toJson());
        if (policy.ensemble() != null) value.set("ensemble", policy.ensemble().toJson());
        return value;
    }

    private GatewayResponse replaceFallbacks(GatewayRequest r) throws Exception {
        var b = body(
                r,
                "version",
                "targets",
                "strategy",
                "primary_weight",
                "primary_priority",
                "fallback_order",
                "hash_on",
                "primary_retries",
                "primary_tags",
                "primary_timeout_ms",
                "primary_stream_timeout_ms",
                "primary_responses_surface",
                "primary_allowed_cidrs",
                "primary_effort_mapping",
                "primary_mid_conversation_system",
                "retry_policy",
                "health_policy");
        long version = version(b, false);
        var input = b.path("targets");
        if (!input.isArray() || input.size() > LlmRegistry.MAX_FALLBACKS)
            throw new BadInput("Expected at most two ordered fallback targets");
        var model = registry.model(team(r), id(r)).orElseThrow();
        if (model.catalogModelId() != null || model.version() != version) throw new LlmRegistry.Conflict();
        if (LlmWildcardAlias.wildcard(model.name()) && !input.isEmpty())
            throw new BadInput("Wildcard model aliases require a direct provider target");
        var current = registry.fallbacks(team(r), id(r));
        if (current.version() != version) throw new LlmRegistry.Conflict();
        LlmRegistry.RoutingStrategy strategy;
        try {
            strategy = LlmRegistry.RoutingStrategy.fromWireName(
                    field(b, "strategy", 24, current.strategy().wireName()));
        } catch (IllegalArgumentException e) {
            throw new BadInput("Invalid LLM routing strategy");
        }
        int primaryWeight = routingWeight(b, "primary_weight", current.primaryWeight());
        int primaryPriority = routingPriority(b, "primary_priority", current.primaryPriorityTier());
        var primaryTags =
                routingTags(b.get("primary_tags"), current.routingTags().primary());
        LlmRetryPolicy retry;
        LlmHealthPolicy health;
        try {
            retry = LlmRetryPolicy.parse(b.get("retry_policy"), current.retryPolicy());
            health = LlmHealthPolicy.parse(b.get("health_policy"), current.healthPolicy());
        } catch (IllegalArgumentException e) {
            throw new BadInput(e.getMessage());
        }
        requirePrimaryOnlyRouting(
                model.capability(), input.isEmpty(), strategy, primaryWeight, primaryPriority, retry, health);
        if (health != null && health.background() != null) {
            var primary = registry.provider(team(r), model.providerId()).orElseThrow(LlmRegistry.Conflict::new);
            requireProbeTarget(
                    model.teamId(), model.name(), model.capability(), primary.adapter(), model.providerModel());
        }
        var primaryTimeouts = targetTimeouts(b, "primary_", current.timeouts().primary());
        var primaryNetworks = modelNetworks(b.get("primary_allowed_cidrs"), current.primaryNetworks());
        var targets = new java.util.ArrayList<LlmRegistry.Target>(input.size());
        var seen = new java.util.HashSet<String>();
        var tagSets = new java.util.LinkedHashMap<String, List<String>>();
        var primarySurface = responsesSurface(
                b.get("primary_responses_surface"), current.responsesSurfaces().primary());
        if (primarySurface != LlmResponsesSurface.AUTO) {
            var primary = registry.provider(team(r), model.providerId()).orElseThrow(LlmRegistry.Conflict::new);
            requireResponsesSurface(primarySurface, model.capability(), primary.adapter(), model.providerModel());
        }
        var primaryEffort = effortMapping(
                b.get("primary_effort_mapping"), current.effortMappings().primary());
        if (!primaryEffort.isEmpty()) {
            var primary = registry.provider(team(r), model.providerId()).orElseThrow(LlmRegistry.Conflict::new);
            requireEffortMapping(primaryEffort, model.capability(), primary.adapter());
        }
        var primaryInstruction = instructionPolicy(
                b.get("primary_mid_conversation_system"),
                current.instructionPolicies().primary());
        var instructionsByProvider = new java.util.LinkedHashMap<String, LlmInstructionPolicy>();
        var effortsByProvider = new java.util.LinkedHashMap<String, LlmEffortMapping>();
        var surfacesByProvider = new java.util.LinkedHashMap<String, LlmResponsesSurface>();
        var timeoutsByProvider = new java.util.LinkedHashMap<String, LlmTargetTimeouts>();
        for (var item : input) {
            if (!(item instanceof ObjectNode o)
                    || !Set.of(
                                    "provider_id",
                                    "provider_model",
                                    "weight",
                                    "priority",
                                    "tags",
                                    "timeout_ms",
                                    "stream_timeout_ms",
                                    "retries",
                                    "responses_surface",
                                    "allowed_cidrs",
                                    "effort_mapping",
                                    "mid_conversation_system")
                            .containsAll(o.propertyNames())) throw new BadInput("Invalid fallback target");
            String provider = field(o, "provider_id", 36, null);
            if (!seen.add(provider)) throw new BadInput("Duplicate provider");
            var candidate = registry.provider(team(r), provider).orElseThrow(LlmRegistry.Conflict::new);
            if (!candidate.teamId().equals(team(r))) throw new LlmRegistry.Conflict();
            String deployment = field(o, "provider_model", 255, null);
            requireCompatible(candidate, model.capability(), deployment);
            var existing = current.targets().stream()
                    .filter(target -> provider.equals(target.providerId()))
                    .findFirst();
            int previousWeight = existing.map(LlmRegistry.Target::weight).orElse(1);
            int previousPriority =
                    existing.map(LlmRegistry.Target::priorityTier).orElse(0);
            tagSets.put(
                    provider,
                    routingTags(o.get("tags"), current.routingTags().targets().getOrDefault(provider, List.of())));
            timeoutsByProvider.put(
                    provider, targetTimeouts(o, "", current.timeouts().get(provider)));
            var surface = responsesSurface(
                    o.get("responses_surface"), current.responsesSurfaces().get(provider));
            requireResponsesSurface(surface, model.capability(), candidate.adapter(), deployment);
            surfacesByProvider.put(provider, surface);
            var efforts = effortMapping(
                    o.get("effort_mapping"), current.effortMappings().get(provider));
            requireEffortMapping(efforts, model.capability(), candidate.adapter());
            effortsByProvider.put(provider, efforts);
            instructionsByProvider.put(
                    provider,
                    instructionPolicy(
                            o.get("mid_conversation_system"),
                            current.instructionPolicies().get(provider)));
            targets.add(new LlmRegistry.Target(
                    provider,
                    deployment,
                    routingWeight(o, "weight", previousWeight),
                    routingPriority(o, "priority", previousPriority),
                    modelNetworks(
                            o.get("allowed_cidrs"),
                            existing.map(LlmRegistry.Target::networks).orElse(LlmModelNetworks.NONE))));
        }
        LlmRoutingOptions options;
        try {
            options = LlmRoutingOptions.parse(b, current.routingOptions(), strategy);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
        requireRoutingOptions(model.capability(), options);
        var tagPolicy = new LlmRoutingTags(primaryTags, tagSets);
        requireTagRouting(model.capability(), tagPolicy);
        var timeoutPolicy = new LlmTargetTimeouts.Policy(primaryTimeouts, timeoutsByProvider);
        if (!timeoutPolicy.isDefault() && !model.capability().usesInferenceTimeouts())
            throw new BadInput("This model capability does not use inference target timeouts");
        registry.replaceFallbacks(
                team(r),
                id(r),
                new LlmRegistry.Fallbacks(
                        version,
                        targets,
                        strategy,
                        primaryWeight,
                        retry,
                        health,
                        primaryPriority,
                        tagPolicy,
                        timeoutPolicy,
                        new LlmResponsesSurface.Policy(primarySurface, surfacesByProvider),
                        primaryNetworks,
                        new LlmEffortMapping.Policy(primaryEffort, effortsByProvider),
                        new LlmInstructionPolicy.Policy(primaryInstruction, instructionsByProvider),
                        options));
        return json(200, JSON.createObjectNode().put("version", version + 1));
    }

    private static LlmInstructionPolicy instructionPolicy(JsonNode input, LlmInstructionPolicy previous) {
        try {
            return LlmInstructionPolicy.read(input, previous);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
    }

    private static LlmEffortMapping effortMapping(JsonNode input, LlmEffortMapping previous) {
        try {
            return LlmEffortMapping.read(input, previous);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
    }

    private static void requireEffortMapping(
            LlmEffortMapping mapping, LlmRegistry.Capability capability, String adapter) {
        if (mapping.isEmpty()) return;
        boolean supported =
                switch (capability) {
                    case CHAT ->
                        LlmRegistry.openAiChatWire(adapter)
                                || Set.of("anthropic", "bedrock", "vertex").contains(adapter);
                    case CHAT_AUDIO_INPUT,
                            CHAT_AUDIO_OUTPUT,
                            RESPONSES,
                            RESPONSES_STATE,
                            RESPONSES_AUTO,
                            RESPONSES_BRIDGE -> LlmRegistry.openAiChatWire(adapter);
                    default -> false;
                };
        if (!supported) throw new BadInput("Effort mapping is unsupported for this alias capability and provider");
        if (!LlmRegistry.openAiChatWire(adapter)
                && mapping.entries().values().stream()
                        .anyMatch(value -> value != null && !AnthropicRequestOptions.EFFORT.contains(value)))
            throw new BadInput("Mapped outputs must be valid Anthropic Messages efforts");
    }

    private static LlmResponsesSurface responsesSurface(JsonNode value, LlmResponsesSurface current) {
        try {
            return LlmResponsesSurface.read(value, current);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
    }

    private static void requireResponsesSurface(
            LlmResponsesSurface surface, LlmRegistry.Capability capability, String adapter, String providerModel) {
        if (!surface.supports(capability, adapter, providerModel))
            throw new BadInput("The Responses surface is unsupported for this alias capability and provider");
    }

    private static LlmModelNetworks modelNetworks(JsonNode value, LlmModelNetworks current) {
        try {
            return value == null ? current : LlmModelNetworks.read(value);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
    }

    private static LlmTargetTimeouts targetTimeouts(ObjectNode value, String prefix, LlmTargetTimeouts current) {
        try {
            return LlmTargetTimeouts.read(value, prefix, current);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
    }

    private static void requireProbeTarget(
            String team, String name, LlmRegistry.Capability capability, String adapter, String upstream) {
        if (LlmRegistry.PLATFORM.equals(team)
                || capability != LlmRegistry.Capability.CHAT
                || !"openai".equals(adapter)
                || LlmWildcardAlias.wildcard(name)
                || upstream.contains("*"))
            throw new BadInput("Background health requires a concrete team OpenAI Chat model");
    }

    private static void requirePrimaryOnlyRouting(
            LlmRegistry.Capability capability,
            boolean noFallbacks,
            LlmRegistry.RoutingStrategy strategy,
            int primaryWeight,
            int primaryPriority,
            LlmRetryPolicy retry,
            LlmHealthPolicy health) {
        if (!capability.usesInferenceTimeouts() && retry.backoff() != LlmRetryPolicy.Backoff.FIXED)
            throw new BadInput("Exponential retry backoff requires an inference target");
        if (!capability.usesInferenceTimeouts() && health != null && health.cooldownOptions() != null)
            throw new BadInput("Custom cooldown triggers require an inference target");
        if ((capability == LlmRegistry.Capability.SEMANTIC_CLASSIFIER
                        || capability == LlmRegistry.Capability.REALTIME
                        || capability == LlmRegistry.Capability.FUN_ASR
                        || capability == LlmRegistry.Capability.PASSTHROUGH)
                && (!noFallbacks
                        || strategy != LlmRegistry.RoutingStrategy.FAILOVER
                        || primaryWeight != 1
                        || primaryPriority != 0
                        || !LlmRetryPolicy.DEFAULT.equals(retry)
                        || health != null))
            throw new BadInput("This model capability uses a single provider without routing overrides");
    }

    private static void requireRoutingOptions(LlmRegistry.Capability capability, LlmRoutingOptions options) {
        if ((!capability.usesInferenceTimeouts() || capability == LlmRegistry.Capability.SEMANTIC_CLASSIFIER)
                && !LlmRoutingOptions.DEFAULT.equals(options))
            throw new BadInput("Unsupported fallback order, hash sources or target retries for this model");
    }

    private static void requireTagRouting(LlmRegistry.Capability capability, LlmRoutingTags policy) {
        if (policy.isEmpty()) return;
        switch (capability) {
            case FILES, BATCH, FINE_TUNING, VIDEO, REALTIME, FUN_ASR, PASSTHROUGH, SEMANTIC_CLASSIFIER ->
                throw new BadInput("This model capability does not support request routing tags");
            default -> {}
        }
    }

    private static List<String> routingTags(JsonNode input, List<String> fallback) {
        try {
            return LlmRoutingTags.parse(input, fallback);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
    }

    private static int routingPriority(ObjectNode body, String field, int fallback) {
        var value = body.get(field);
        if (value == null) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToInt())
            throw new BadInput(field + " must be a signed 32-bit integer");
        return value.intValue();
    }

    private static int routingWeight(ObjectNode body, String field, int fallback) {
        var value = body.get(field);
        if (value == null) return fallback;
        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() < 1
                || value.intValue() > LlmRegistry.MAX_ROUTING_WEIGHT)
            throw new BadInput(field + " must be an integer between 1 and 100");
        return value.intValue();
    }

    private GatewayHandler secure(String resource, AuditAction action, GatewayHandler handler) {
        return secure(resource, action, action == AuditAction.READ ? "llm.read" : "llm.manage", handler);
    }

    private GatewayHandler secure(String resource, AuditAction action, String permission, GatewayHandler handler) {
        boolean read = action == AuditAction.READ;
        return request -> {
            GatewayResponse response;
            try {
                Principal who = auth.authenticate(request);
                request = request.withPrincipal(who);
                if (!who.authenticated()) response = error(401, "Authentication required");
                else if (isPlatform(request) && !auth.hasUnscopedPermission(request, "llm.manage"))
                    response = error(403, "Global LLM management permission required");
                else if (!isPlatform(request)
                        && (!validTeam(team(request))
                                || who.workloadIdentity() != null
                                || !PermissionPolicy.can(who, permission, Visibility.TEAM, team(request), null)))
                    response = error(403, "Team permission required");
                else if ((action == AuditAction.CREATE || action == AuditAction.UPDATE) && !jsonContent(request))
                    response = error(415, "Expected application/json");
                else response = handler.handle(request);
            } catch (AuthenticationException e) {
                response = error(401, "Invalid credential");
            } catch (BadInput e) {
                response = error(400, e.getMessage());
            } catch (NoSuchElementException e) {
                response = error(404, "LLM registry resource not found");
            } catch (LlmRegistry.Conflict e) {
                response = error(409, e.getMessage());
            } catch (Exception e) {
                // JDBC and parser exception details can include bound request values.
                icu.funkye.clever.logging.CaughtExceptionLogger.error("LlmManagementApi.operation", e);
                response = error(503, "LLM registry operation unavailable");
            }
            if (response.status() == 401)
                response = response.withHeaders(
                        java.util.Map.of("content-type", "application/json", "www-authenticate", "Bearer"));
            if (!read || (audit != null && audit.managementReadsEnabled()))
                ManagementAuditSupport.record(audit, request, action, resource, permission, response);
            return response.withNoStore();
        };
    }

    private GatewayResponse listProviders(GatewayRequest request) throws Exception {
        var providers = registry.providers(team(request), after(request), PAGE_SIZE + 1);
        boolean canManage = isPlatform(request)
                ? request.principal().hasGlobalPermission("llm.manage")
                : PermissionPolicy.can(request.principal(), "llm.manage", Visibility.TEAM, team(request), null);
        var page = JSON.createObjectNode().put("can_manage", canManage);
        if (!isPlatform(request) && canManage)
            page.put("has_owned_providers", registry.hasOwnedProvider(team(request)));
        var rows = page.putArray("items");
        for (int i = 0; i < Math.min(PAGE_SIZE, providers.size()); i++) rows.add(view(providers.get(i), team(request)));
        if (providers.size() > PAGE_SIZE)
            page.put("next", providers.get(PAGE_SIZE - 1).id());
        return json(200, page);
    }

    private GatewayResponse listModels(GatewayRequest request) throws Exception {
        var models = registry.models(team(request), after(request), PAGE_SIZE + 1);
        var page = JSON.createObjectNode();
        var rows = page.putArray("items");
        for (int i = 0; i < Math.min(PAGE_SIZE, models.size()); i++) rows.add(view(models.get(i)));
        if (models.size() > PAGE_SIZE)
            page.put("next", models.get(PAGE_SIZE - 1).id());
        return json(200, page);
    }

    private static final int PAGE_SIZE = 100;

    private static String after(GatewayRequest request) {
        var values = request.queryParams().get("after");
        if (values == null) return "";
        if (values.size() != 1 || !values.getFirst().matches("[0-9a-f-]{36}")) throw new BadInput("Invalid cursor");
        return values.getFirst();
    }

    private GatewayResponse saveProvider(GatewayRequest r) throws Exception {
        boolean create = id(r) == null;
        ObjectNode b =
                body(r, "name", "base_url", "adapter", "enabled", "secret", "version", "tags", "request_parameters");
        LlmRegistry.Provider old =
                create ? null : registry.provider(team(r), id(r)).orElseThrow();
        long version = version(b, create);
        if (!create && (!old.teamId().equals(team(r)) || old.version() != version)) throw new LlmRegistry.Conflict();
        String name = field(b, "name", 128, create ? null : old.name());
        String base = field(b, "base_url", 2048, create ? null : old.baseUrl());
        String adapter = field(b, "adapter", 32, create ? ADAPTER : old.adapter());
        if (!LlmRegistry.supports(adapter, LlmRegistry.Capability.CHAT)
                && !LlmRegistry.supports(adapter, LlmRegistry.Capability.VIDEO)
                && !LlmRegistry.supports(adapter, LlmRegistry.Capability.FUN_ASR)
                && !LlmRegistry.supports(adapter, LlmRegistry.Capability.RERANK)
                && !LlmRegistry.supports(adapter, LlmRegistry.Capability.GEMINI_GENERATE)
                && !LlmRegistry.supports(adapter, LlmRegistry.Capability.DECISIONS)
                && !LlmRegistry.supports(adapter, LlmRegistry.Capability.SEMANTIC_CLASSIFIER))
            throw new BadInput("Unsupported adapter");
        if (!create && !old.adapter().equals(adapter)) throw new BadInput("Provider adapter is immutable");
        boolean replace = b.has("secret");
        String secret = replace && !b.get("secret").isNull() ? field(b, "secret", 8192, null) : null;
        if (secret != null) validateProviderSecret(adapter, base, secret);
        boolean changedUrl = create || !base.equals(old.baseUrl());
        if (changedUrl) validateBase(base, adapter);
        if (!create && changedUrl && old.hasSecret() && !replace)
            throw new BadInput("Changing base_url requires a replacement secret or an explicit clear");
        boolean hasSecret = replace ? secret != null : !create && old.hasSecret();
        Map<String, String> tags;
        LlmProviderParameters requestParameters;
        try {
            tags = b.has("tags") ? LlmResourceTags.read(b.get("tags")) : create ? Map.of() : old.tags();
            requestParameters = b.has("request_parameters")
                    ? LlmProviderParameters.read(b.get("request_parameters"))
                    : create ? LlmProviderParameters.NONE : old.requestParameters();
            requestParameters.requireAdapter(adapter);
        } catch (IllegalArgumentException e) {
            throw new BadInput(e.getMessage());
        }
        var p = new LlmRegistry.Provider(
                create ? newId() : old.id(),
                team(r),
                name,
                base,
                adapter,
                enabled(b, create || old.enabled()),
                hasSecret,
                version,
                tags,
                requestParameters);
        if (create) registry.createProvider(p, secret);
        else registry.updateProvider(p, replace, secret);
        return json(create ? 201 : 200, view(p, team(r)).put("version", create ? 0 : version + 1));
    }

    private static void validateProviderSecret(String adapter, String base, String secret) {
        try {
            switch (adapter) {
                case AzureOpenAi.ADAPTER, AzureCohere.ADAPTER -> AzureOpenAi.validateCredential(secret);
                case "bedrock" -> BedrockLlm.validateCredential(URI.create(base), secret);
                case "vertex" -> VertexLlm.validateCredential(URI.create(base), secret);
                case GoogleGemini.ADAPTER -> GoogleGemini.validateCredential(secret);
                case LlmNativeClassifier.TYPESAFE, SystemOne.OPEN_ROUTER -> LlmNativeClassifier.validateKey(secret);
                default -> {
                    if (!secret.chars().allMatch(c -> c >= 33 && c <= 126))
                        throw new IllegalArgumentException("Invalid provider key");
                }
            }
        } catch (IllegalArgumentException e) {
            throw new BadInput("Invalid provider credential");
        }
    }

    private void validateBase(String base, String adapter) {
        try {
            URI uri = new URI(base);
            switch (adapter) {
                case AzureOpenAi.ADAPTER -> AzureOpenAi.version(uri);
                case AzureCohere.ADAPTER -> AzureCohere.validateBase(uri);
                case "bedrock" -> BedrockLlm.validateBase(uri);
                case "vertex" -> VertexLlm.validateBase(uri);
                case GoogleGemini.ADAPTER -> GoogleGemini.validateBase(uri);
                case LlmNativeClassifier.TYPESAFE -> LlmNativeClassifier.validateBase(adapter, uri);
                case SystemOne.OPEN_ROUTER -> SystemOne.endpoint(adapter, uri);
                default -> {
                    if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null)
                        throw new BadInput("Invalid provider base URL");
                }
            }
            targets.validate(base);
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new BadInput("Invalid or disallowed provider base URL");
        }
    }

    private GatewayResponse saveModel(GatewayRequest r) throws Exception {
        boolean create = id(r) == null;
        ObjectNode b = body(
                r,
                "name",
                "provider_id",
                "provider_model",
                "enabled",
                "version",
                "capability",
                "anthropic_prompt_cache",
                "allowed_cidrs",
                "passthrough_match");
        LlmRegistry.Model old = create ? null : registry.model(team(r), id(r)).orElseThrow();
        long version = version(b, create);
        if (!create && (old.catalogModelId() != null || old.version() != version)) throw new LlmRegistry.Conflict();
        String name = field(b, "name", 128, create ? null : old.name());
        if (!LlmWildcardAlias.registered(name) || (!create && !name.equals(old.name())))
            throw new BadInput("Expected a stable lowercase model alias");
        String provider = field(b, "provider_id", 36, create ? null : old.providerId());
        String upstream = field(b, "provider_model", 255, create ? null : old.providerModel());
        LlmRegistry.Capability capability;
        try {
            capability = LlmRegistry.Capability.fromWireName(field(
                    b, "capability", 24, create ? "chat" : old.capability().wireName()));
        } catch (IllegalArgumentException e) {
            throw new BadInput("Unsupported model capability");
        }
        boolean wildcard = LlmWildcardAlias.wildcard(name);
        if (wildcard
                && (capability == LlmRegistry.Capability.PASSTHROUGH
                        || upstream.indexOf('*') != upstream.lastIndexOf('*')))
            throw new BadInput("Expected a direct provider model with at most one template wildcard");
        String probe = wildcard ? LlmWildcardAlias.upstream(upstream, "model") : upstream;
        if (probe == null) throw new BadInput("Invalid provider model template");
        var selected = requireCompatible(team(r), provider, capability, probe);
        var cache = b.has("anthropic_prompt_cache")
                ? promptCache(b.get("anthropic_prompt_cache"))
                : create ? null : old.anthropicPromptCache();
        if (cache != null && !AnthropicPromptCache.supportsModel(selected.adapter(), upstream))
            throw new BadInput("Anthropic prompt caching requires a native Claude primary model");
        var matchInput = b.get("passthrough_match");
        LlmPassthroughMatch match;
        try {
            match = matchInput == null
                    ? !create && capability == LlmRegistry.Capability.PASSTHROUGH ? old.passthroughMatch() : null
                    : matchInput.isNull() ? null : LlmPassthroughMatch.parse(matchInput);
        } catch (IllegalArgumentException invalid) {
            throw new BadInput(invalid.getMessage());
        }
        if (match != null && capability != LlmRegistry.Capability.PASSTHROUGH)
            throw new BadInput("A passthrough match requires a passthrough model capability");
        if (match != null && match.bufferedUsage() != null && !upstream.startsWith("POST "))
            throw new BadInput("Buffered passthrough usage requires a POST operation");
        if (!create
                && (old.capability() == LlmRegistry.Capability.RESPONSES_AUTO
                        || old.capability() != capability
                        || !old.providerId().equals(provider)
                        || !old.providerModel().equals(upstream))) {
            var routing = registry.fallbacks(team(r), old.id());
            if (routing.healthPolicy() != null && routing.healthPolicy().background() != null)
                requireProbeTarget(team(r), name, capability, selected.adapter(), upstream);
            if (old.capability() == capability && !old.providerId().equals(provider))
                requireEffortMapping(routing.effortMappings().primary(), capability, selected.adapter());
            if (old.capability() != capability) {
                if (!routing.effortMappings().equals(LlmEffortMapping.Policy.DEFAULT))
                    throw new BadInput("Clear the effort mappings before changing the model capability");
                if (!routing.responsesSurfaces().equals(LlmResponsesSurface.Policy.DEFAULT))
                    throw new BadInput("Clear the Responses surface overrides before changing the model capability");
                requireTagRouting(capability, routing.routingTags());
                requireRoutingOptions(capability, routing.routingOptions());
                requirePrimaryOnlyRouting(
                        capability,
                        routing.targets().isEmpty(),
                        routing.strategy(),
                        routing.primaryWeight(),
                        routing.primaryPriorityTier(),
                        routing.retryPolicy(),
                        routing.healthPolicy());
                for (var target : routing.targets())
                    requireCompatible(team(r), target.providerId(), capability, target.providerModel());
            } else if (old.capability() == LlmRegistry.Capability.RESPONSES_AUTO) {
                requireResponsesSurface(routing.responsesSurfaces().primary(), capability, selected.adapter(), probe);
            }
        }
        var networks = modelNetworks(b.get("allowed_cidrs"), create ? LlmModelNetworks.NONE : old.networks());
        var m = new LlmRegistry.Model(
                create ? newId() : old.id(),
                team(r),
                name,
                provider,
                upstream,
                enabled(b, create || old.enabled()),
                version,
                capability,
                null,
                cache,
                Map.of(),
                null,
                Map.of(),
                null,
                networks,
                match);
        if (create) registry.createModel(m);
        else registry.updateModel(m);
        return json(create ? 201 : 200, view(m).put("version", create ? 0 : version + 1));
    }

    private static AnthropicPromptCache promptCache(JsonNode node) {
        if (node.isNull()) return null;
        var ttl = node.path("ttl");
        var max = node.path("max_breakpoints");
        if (!node.isObject()
                || !Set.of("ttl", "max_breakpoints").containsAll(node.propertyNames())
                || (node.has("ttl") && !ttl.isTextual())
                || (node.has("max_breakpoints") && (!max.isIntegralNumber() || !max.canConvertToInt())))
            throw new BadInput("Invalid Anthropic prompt cache policy");
        try {
            return new AnthropicPromptCache(ttl.asText("5m"), max.asInt(2));
        } catch (IllegalArgumentException e) {
            throw new BadInput("Expected a 5m or 1h TTL and one or two Anthropic prompt cache breakpoints");
        }
    }

    private LlmRegistry.Provider requireCompatible(
            String team, String provider, LlmRegistry.Capability capability, String upstream)
            throws java.sql.SQLException {
        var selected = registry.provider(team, provider).orElseThrow();
        if (!selected.teamId().equals(team)) throw new LlmRegistry.Conflict();
        requireCompatible(selected, capability, upstream);
        return selected;
    }

    private static void requireCompatible(
            LlmRegistry.Provider provider, LlmRegistry.Capability capability, String upstream) {
        if (!LlmRegistry.supports(provider.adapter(), capability))
            throw new BadInput("Provider adapter does not support this model capability");
        if (!LlmRegistry.supportsModel(provider.adapter(), capability, upstream))
            throw new BadInput(
                    switch (capability) {
                        case PASSTHROUGH ->
                            "Expected an allowed HTTP method and an exact provider path, such as POST /rank.";
                        case REALTIME -> "Expected a Realtime provider model ID.";
                        default ->
                            AzureOpenAi.ADAPTER.equals(provider.adapter())
                                    ? "Invalid Azure deployment name"
                                    : "The upstream model is unsupported for this provider and capability";
                    });
    }

    private static ObjectNode view(LlmRegistry.Provider p, String scope) {
        boolean shared = !p.teamId().equals(scope);
        var view = JSON.createObjectNode()
                .put("id", p.id())
                .put("team_id", teamField(scope))
                .put("name", p.name())
                .put("base_url", shared ? "" : p.baseUrl())
                .put("adapter", p.adapter())
                .put("enabled", p.enabled())
                .put("has_secret", !shared && p.hasSecret())
                .put("version", p.version());
        if (!p.tags().isEmpty()) {
            var tags = view.putObject("tags");
            p.tags().forEach(tags::put);
        }
        if (!shared && !LlmProviderParameters.NONE.equals(p.requestParameters()))
            view.set("request_parameters", p.requestParameters().toJson());
        return shared ? view.put("shared", true) : view;
    }

    private static ObjectNode view(LlmRegistry.Model m) {
        var view = JSON.createObjectNode()
                .put("id", m.id())
                .put("team_id", teamField(m.teamId()))
                .put("name", m.name())
                .put("provider_id", m.providerId())
                .put("provider_model", m.providerModel())
                .put("capability", m.capability().wireName())
                .put("enabled", m.enabled())
                .put("version", m.version());
        var allowed = view.putArray("allowed_cidrs");
        m.networks().configured().forEach(allowed::add);
        if (!m.networks().inherited().isEmpty()) {
            var inherited = view.putArray("inherited_allowed_cidrs");
            m.networks().inherited().forEach(inherited::add);
        }
        var cache = m.anthropicPromptCache();
        if (cache != null)
            view.putObject("anthropic_prompt_cache")
                    .put("ttl", cache.ttl())
                    .put("max_breakpoints", cache.maxBreakpoints());
        if (m.passthroughMatch() != null)
            view.set("passthrough_match", m.passthroughMatch().toJson());
        return m.catalogModelId() == null ? view : view.put("catalog_model_id", m.catalogModelId());
    }

    private static boolean jsonContent(GatewayRequest r) {
        var headers = r.headerValues("content-type");
        return headers.size() == 1 && JsonContentType.matches(headers.getFirst());
    }

    private static ObjectNode body(GatewayRequest r, String... fields) {
        try (var reader =
                new InputStreamReader(new ByteArrayInputStream(r.body()), StandardCharsets.UTF_8.newDecoder())) {
            JsonNode input = INPUT.readValue(reader);
            if (!(input instanceof ObjectNode object) || !Set.of(fields).containsAll(object.propertyNames()))
                throw new BadInput("Expected an object with supported fields");
            return object;
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw new BadInput("Invalid JSON object");
        }
    }

    private static String field(ObjectNode b, String key, int max, String fallback) {
        JsonNode n = b.get(key);
        if (n == null && fallback != null) return fallback;
        if (n == null
                || !n.isTextual()
                || n.asText().isBlank()
                || n.asText().length() > max
                || n.asText().chars().anyMatch(Character::isISOControl)) throw new BadInput("Invalid " + key);
        return n.asText();
    }

    private static boolean enabled(ObjectNode b, boolean fallback) {
        if (!b.has("enabled")) return fallback;
        if (!b.get("enabled").isBoolean()) throw new BadInput("Expected boolean enabled");
        return b.get("enabled").booleanValue();
    }

    private static long version(ObjectNode b, boolean create) {
        if (create && !b.has("version")) return 0;
        var n = b.get("version");
        if (create || n == null || !n.isIntegralNumber() || !n.canConvertToLong() || n.longValue() < 0)
            throw new BadInput("Updates require an integer version");
        return n.longValue();
    }

    private static long deleteVersion(GatewayRequest r) {
        List<String> values = r.queryParams().get("version");
        if (values == null || values.size() != 1 || !values.getFirst().matches("[0-9]{1,19}"))
            throw new BadInput("Delete requires an integer version");
        try {
            return Long.parseLong(values.getFirst());
        } catch (NumberFormatException e) {
            throw new BadInput("Invalid version");
        }
    }

    private static String id(GatewayRequest r) {
        return r.pathParam("id");
    }

    private static String team(GatewayRequest r) {
        return isPlatform(r) ? LlmRegistry.PLATFORM : r.pathParam("team");
    }

    private static boolean isPlatform(GatewayRequest r) {
        return r.pathParam("team") == null;
    }

    private static String teamField(String team) {
        return LlmRegistry.PLATFORM.equals(team) ? null : team;
    }

    private static boolean validTeam(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,36}");
    }

    private static String grantTeam(GatewayRequest r) {
        String id = r.pathParam("grant_team");
        if (!validTeam(id)) throw new BadInput("Invalid team ID");
        return id;
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }

    private static GatewayResponse json(int status, JsonNode value) {
        return GatewayResponse.json(status, value.toString());
    }

    private static GatewayResponse error(int status, String message) {
        return json(status, JSON.createObjectNode().put("detail", message));
    }

    private static final class BadInput extends RuntimeException {
        BadInput(String message) {
            super(message);
        }
    }
}
