package icu.funkye.clever.catalog;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** ContextForge v1.0.7 GET /v1/catalog with caller-scoped registration state. */
public final class CatalogApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final RegistryStore registry;
    private final CatalogService catalog;
    private final GatewayRegistryService gatewayRegistry;
    private final IdentityStore identities;
    private final boolean enabled;

    public CatalogApi(AuthService auth, RegistryStore registry, CleverConfig config) {
        this(auth, registry, null, null, config);
    }

    public CatalogApi(
            AuthService auth, RegistryStore registry, GatewayRegistryService gatewayRegistry, CleverConfig config) {
        this(auth, registry, gatewayRegistry, null, config);
    }

    public CatalogApi(
            AuthService auth,
            RegistryStore registry,
            GatewayRegistryService gatewayRegistry,
            IdentityStore identities,
            CleverConfig config) {
        this.auth = auth;
        this.registry = registry;
        this.gatewayRegistry = gatewayRegistry;
        this.identities = identities;
        this.catalog = new CatalogService(config.catalogFile());
        this.enabled = config.catalogEnabled();
    }

    public void register(Router router) {
        router.get("/v1/catalog", ApiSecurity.permission(auth, "servers.read", this::list));
        if (gatewayRegistry != null) router.post("/v1/catalog/{id}/register", this::registerCatalogServer);
    }

    private GatewayResponse registerCatalogServer(GatewayRequest request) throws Exception {
        Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java:75", e);
            return ApiSecurity.error(401, e.getMessage());
        }
        if (!principal.authenticated()) return ApiSecurity.error(401, "Authentication required");
        // No adminBypass shortcut: the caller must carry both explicit catalog registration capabilities.
        if (!principal.hasPermission("servers.create"))
            return ApiSecurity.error(403, "Missing permission: servers.create");
        if (!principal.hasPermission("gateways.create"))
            return ApiSecurity.error(403, "Missing permission: gateways.create");
        if (!enabled) return ApiSecurity.error(404, "Catalog feature is disabled");

        ObjectNode entry = catalog.findServer(request.pathParam("id")).orElse(null);
        if (entry == null) return ApiSecurity.error(404, "Server not found in catalog");
        try {
            ObjectNode body = request.body().length == 0 ? JSON.createObjectNode() : objectBody(request);
            rejectUnknownRegistrationFields(body);

            String url = text(entry, "url");
            for (GatewayRecord existing : registry.listGateways()) {
                if (url.equals(existing.url()) && catalogRegistrationVisible(principal, existing)) {
                    return ApiSecurity.error(409, "Server already registered");
                }
            }

            Visibility visibility =
                    Visibility.parse(body.has("visibility") ? requiredText(body, "visibility") : "private");
            String teamId = nullableText(body, "team_id");
            validateRegistrationScope(principal, visibility, teamId);
            validateCurrentMembership(principal, visibility, teamId);
            String name = body.has("name") ? requiredText(body, "name") : requiredText(entry, "name");
            String apiKey = nullableText(body, "api_key");
            String catalogAuth = text(entry, "auth_type");
            Map<String, String> addHeaders = registrationHeaders(catalogAuth, apiKey);
            String authType = normalizeCatalogAuth(catalogAuth, apiKey);
            boolean oauthNeedsSetup = apiKey == null && isOauthCatalogAuth(catalogAuth);
            long now = System.currentTimeMillis();
            GatewayRecord candidate = new GatewayRecord(
                    UUID.randomUUID().toString(),
                    name,
                    url,
                    catalogTransport(entry),
                    authType,
                    null,
                    !oauthNeedsSetup,
                    visibility,
                    teamId,
                    principal.subject(),
                    addHeaders,
                    List.of(),
                    now,
                    now,
                    0,
                    0,
                    0,
                    0);
            GatewayRecord created = gatewayRegistry.createAndRefresh(candidate);
            ObjectNode response = JSON.createObjectNode();
            response.put("catalog_id", request.pathParam("id"));
            response.put("gateway_id", created.id());
            response.put("name", created.name());
            response.put("status", created.enabled() ? "registered" : "requires_oauth_config");
            response.put("visibility", created.visibility().wireValue());
            if (created.teamId() != null) response.put("team_id", created.teamId());
            return GatewayResponse.json(200, response.toString());
        } catch (RegistrationForbiddenException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java:141", e);
            return ApiSecurity.error(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java:145", e);
            return ApiSecurity.error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java:149", e);
            return ApiSecurity.error(502, "Catalog registration failed");
        }
    }

    private GatewayResponse list(GatewayRequest request) throws Exception {
        if (!enabled) return ApiSecurity.error(404, "Catalog feature is disabled");
        String category = blank(request.queryParam("category"));
        String authType = blank(request.queryParam("auth_type"));
        String provider = blank(request.queryParam("provider"));
        String search = blank(request.queryParam("search"));
        boolean registeredOnly = bool(request, "show_registered_only", false);
        boolean availableOnly = bool(request, "show_available_only", true);
        int limit = boundedInt(request, "limit", 100, 1, 1000);
        int offset = boundedInt(request, "offset", 0, 0, 1_000_000);
        Set<String> requestedTags = queryTags(request);

        // SECURITY: registration state is derived only from Gateways visible to this caller.
        Map<String, List<GatewayRecord>> visibleByUrl = registry.listGateways().stream()
                .filter(g -> catalogRegistrationVisible(request.principal(), g))
                .collect(Collectors.groupingBy(GatewayRecord::url));

        List<ObjectNode> all = new ArrayList<>();
        for (ObjectNode original : catalog.snapshot().servers()) {
            ObjectNode server = original.deepCopy();
            List<GatewayRecord> matches = visibleByUrl.getOrDefault(text(server, "url"), List.of());
            boolean registered = !matches.isEmpty();
            boolean requiresOauth = matches.stream().anyMatch(GatewayRecord::requiresOauthConfiguration);
            boolean available = registered || bool(server.get("is_available"), true);
            server.put("is_registered", registered);
            server.put("requires_oauth_config", requiresOauth);
            server.put("is_available", available);
            all.add(server);
        }

        List<ObjectNode> filtered = all.stream()
                .filter(s -> category == null || category.equals(text(s, "category")))
                .filter(s -> authType == null || authType.equals(text(s, "auth_type")))
                .filter(s -> provider == null || provider.equals(text(s, "provider")))
                .filter(s -> search == null
                        || containsIgnoreCase(text(s, "name"), search)
                        || containsIgnoreCase(text(s, "description"), search))
                .filter(s -> requestedTags.isEmpty() || tags(s).stream().anyMatch(requestedTags::contains))
                .filter(s -> !registeredOnly || s.path("is_registered").asBoolean())
                .filter(s -> !availableOnly || s.path("is_available").asBoolean())
                .toList();

        int total = filtered.size();
        int from = Math.min(offset, total);
        int to = Math.min(total, from + limit);
        ObjectNode response = JSON.createObjectNode();
        ArrayNode servers = response.putArray("servers");
        filtered.subList(from, to).forEach(servers::add);
        response.put("total", total);
        strings(
                response.putArray("categories"),
                all.stream()
                        .map(s -> text(s, "category"))
                        .filter(v -> v != null && !v.isBlank())
                        .collect(Collectors.toSet()));
        strings(
                response.putArray("auth_types"),
                all.stream()
                        .map(s -> text(s, "auth_type"))
                        .filter(v -> v != null && !v.isBlank())
                        .collect(Collectors.toSet()));
        strings(
                response.putArray("providers"),
                all.stream()
                        .map(s -> text(s, "provider"))
                        .filter(v -> v != null && !v.isBlank())
                        .collect(Collectors.toSet()));
        Set<String> allTags = new LinkedHashSet<>();
        all.forEach(s -> allTags.addAll(tags(s)));
        strings(response.putArray("all_tags"), allTags);
        return GatewayResponse.json(200, response.toString());
    }

    /** v1.0.7 catalog intentionally does not reveal another owner's private registration, even to bypass admins. */
    static boolean catalogRegistrationVisible(icu.funkye.clever.auth.Principal principal, GatewayRecord gateway) {
        if (gateway.visibility() == icu.funkye.clever.registry.Visibility.PUBLIC) return true;
        if (gateway.visibility() == icu.funkye.clever.registry.Visibility.PRIVATE) {
            return gateway.ownerId() != null && gateway.ownerId().equals(principal.subject());
        }
        return principal.adminBypass()
                || (principal.teams() != null
                        && gateway.teamId() != null
                        && principal.teams().contains(gateway.teamId()));
    }

    private static void validateRegistrationScope(Principal principal, Visibility visibility, String teamId) {
        if (principal.subject() == null || principal.subject().isBlank())
            throw new IllegalArgumentException("Authenticated identity required for catalog registration");
        Set<String> teams = principal.teams();
        if (teams != null && teams.isEmpty() && visibility != Visibility.PUBLIC) {
            throw new RegistrationForbiddenException("Public-only tokens can only create public catalog registrations");
        }
        if (visibility == Visibility.TEAM) {
            if (teamId == null) throw new IllegalArgumentException("team_id is required when visibility is 'team'");
            if (teams == null || !teams.contains(teamId))
                throw new RegistrationForbiddenException("Requested team is not in the caller's token scope");
        } else if (teamId != null) {
            throw new IllegalArgumentException("team_id is only allowed when visibility is 'team'");
        }
    }

    private void validateCurrentMembership(Principal principal, Visibility visibility, String teamId) throws Exception {
        if (visibility != Visibility.TEAM) return;
        if (identities == null)
            throw new IllegalStateException("IdentityStore is required for team catalog registration");
        boolean active = activeMembershipForTest(principal, teamId, identities.listTeamMembers(teamId));
        if (!active)
            throw new RegistrationForbiddenException("Caller is no longer an active member of the requested team");
    }

    private static Map<String, String> registrationHeaders(String catalogAuth, String apiKey) {
        if (apiKey == null) return Map.of();
        String normalized = catalogAuth == null ? "open" : catalogAuth.trim().toLowerCase(Locale.ROOT);
        if (normalized.equals("open"))
            throw new IllegalArgumentException("api_key is not valid for an open catalog server");
        if (normalized.equals("api key") || normalized.equals("api") || normalized.startsWith("oauth")) {
            return Map.of("Authorization", "Bearer " + apiKey);
        }
        return Map.of("X-API-Key", apiKey);
    }

    private static String normalizeCatalogAuth(String catalogAuth, String apiKey) {
        if (apiKey != null) {
            String normalized =
                    catalogAuth == null ? "open" : catalogAuth.trim().toLowerCase(Locale.ROOT);
            if (normalized.equals("api key") || normalized.equals("api") || normalized.startsWith("oauth")) {
                return icu.funkye.clever.upstream.GatewayCredentialResolver.STATIC_BEARER;
            }
            return icu.funkye.clever.upstream.GatewayCredentialResolver.STATIC_API_KEY;
        }
        return isOauthCatalogAuth(catalogAuth) ? "oauth" : "open";
    }

    private static boolean isOauthCatalogAuth(String value) {
        return value != null && value.trim().toLowerCase(Locale.ROOT).startsWith("oauth");
    }

    private static String catalogTransport(ObjectNode entry) {
        String transport = text(entry, "transport");
        return transport == null || transport.isBlank() ? "streamable-http" : transport;
    }

    private static void rejectUnknownRegistrationFields(ObjectNode body) {
        Set<String> allowed = Set.of("name", "api_key", "visibility", "team_id");
        body.propertyNames().iterator().forEachRemaining(name -> {
            if (!allowed.contains(name))
                throw new IllegalArgumentException("Unsupported catalog registration field: " + name);
        });
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode parsed = JSON.readTree(request.body());
        if (!(parsed instanceof ObjectNode object))
            throw new IllegalArgumentException("Request body must be a JSON object");
        return object;
    }

    private static String requiredText(ObjectNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank())
            throw new IllegalArgumentException(field + " is required");
        return value.asText().trim();
    }

    private static String nullableText(ObjectNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    static void validateRegistrationScopeForTest(Principal p, Visibility v, String team) {
        validateRegistrationScope(p, v, team);
    }

    static boolean activeMembershipForTest(
            Principal p, String team, java.util.List<icu.funkye.clever.auth.TeamMemberRecord> members) {
        return members.stream().anyMatch(member -> p.subject().equals(member.userId()));
    }

    static Map<String, String> registrationHeadersForTest(String auth, String key) {
        return registrationHeaders(auth, key);
    }

    private static final class RegistrationForbiddenException extends IllegalArgumentException {
        RegistrationForbiddenException(String message) {
            super(message);
        }
    }

    private static Set<String> queryTags(GatewayRequest request) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        for (String raw : request.queryParams().getOrDefault("tags", List.of())) {
            for (String value : raw.split(",")) if (!value.isBlank()) tags.add(value.trim());
        }
        return Set.copyOf(tags);
    }

    private static Set<String> tags(ObjectNode node) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        JsonNode tags = node.get("tags");
        if (tags != null && tags.isArray()) for (JsonNode tag : tags) if (tag.isTextual()) result.add(tag.asText());
        return Set.copyOf(result);
    }

    private static void strings(ArrayNode out, Set<String> values) {
        values.stream().sorted(Comparator.naturalOrder()).forEach(out::add);
    }

    private static String text(ObjectNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static boolean containsIgnoreCase(String value, String search) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT));
    }

    private static boolean bool(JsonNode value, boolean fallback) {
        return value == null || value.isNull() ? fallback : value.asBoolean(fallback);
    }

    private static boolean bool(GatewayRequest request, String name, boolean fallback) {
        String v = request.queryParam(name);
        if (v == null || v.isBlank()) return fallback;
        if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false"))
            throw new IllegalArgumentException(name + " must be true or false");
        return Boolean.parseBoolean(v);
    }

    private static int boundedInt(GatewayRequest r, String name, int fallback, int min, int max) {
        String v = r.queryParam(name);
        if (v == null || v.isBlank()) return fallback;
        try {
            int n = Integer.parseInt(v);
            if (n < min || n > max)
                throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
            return n;
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java:399", e);
            throw new IllegalArgumentException(name + " must be an integer");
        }
    }
}
