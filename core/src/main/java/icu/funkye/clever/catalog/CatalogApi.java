package icu.funkye.clever.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** ContextForge v1.0.7 GET /v1/catalog with caller-scoped registration state. */
public final class CatalogApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AuthService auth;
    private final RegistryStore registry;
    private final CatalogService catalog;
    private final boolean enabled;

    public CatalogApi(AuthService auth, RegistryStore registry, CleverConfig config) {
        this.auth = auth;
        this.registry = registry;
        this.catalog = new CatalogService(config.catalogFile());
        this.enabled = config.catalogEnabled();
    }

    public void register(Router router) {
        router.get("/v1/catalog", ApiSecurity.permission(auth, "servers.read", this::list));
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
                .filter(s -> search == null || containsIgnoreCase(text(s, "name"), search) || containsIgnoreCase(text(s, "description"), search))
                .filter(s -> requestedTags.isEmpty() || tags(s).stream().anyMatch(requestedTags::contains))
                .filter(s -> !registeredOnly || s.path("is_registered").asBoolean())
                .filter(s -> !availableOnly || s.path("is_available").asBoolean())
                .toList();

        int total = filtered.size();
        int from = Math.min(offset, total);
        int to = Math.min(total, from + limit);
        ObjectNode response = JSON.createObjectNode();
        ArrayNode servers = response.putArray("servers"); filtered.subList(from, to).forEach(servers::add);
        response.put("total", total);
        strings(response.putArray("categories"), all.stream().map(s -> text(s, "category")).filter(v -> v != null && !v.isBlank()).collect(Collectors.toSet()));
        strings(response.putArray("auth_types"), all.stream().map(s -> text(s, "auth_type")).filter(v -> v != null && !v.isBlank()).collect(Collectors.toSet()));
        strings(response.putArray("providers"), all.stream().map(s -> text(s, "provider")).filter(v -> v != null && !v.isBlank()).collect(Collectors.toSet()));
        Set<String> allTags = new LinkedHashSet<>(); all.forEach(s -> allTags.addAll(tags(s)));
        strings(response.putArray("all_tags"), allTags);
        return GatewayResponse.json(200, response.toString());
    }

    /** v1.0.7 catalog intentionally does not reveal another owner's private registration, even to bypass admins. */
    static boolean catalogRegistrationVisible(icu.funkye.clever.auth.Principal principal, GatewayRecord gateway) {
        if (gateway.visibility() == icu.funkye.clever.registry.Visibility.PUBLIC) return true;
        if (gateway.visibility() == icu.funkye.clever.registry.Visibility.PRIVATE) {
            return gateway.ownerId() != null && gateway.ownerId().equals(principal.subject());
        }
        return principal.adminBypass() || (principal.teams() != null && gateway.teamId() != null
                && principal.teams().contains(gateway.teamId()));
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
    private static String text(ObjectNode node, String field) { JsonNode v=node.get(field); return v==null||v.isNull()?null:v.asText(); }
    private static String blank(String v) { return v==null||v.isBlank()?null:v.trim(); }
    private static boolean containsIgnoreCase(String value,String search){return value!=null&&value.toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT));}
    private static boolean bool(JsonNode value,boolean fallback){return value==null||value.isNull()?fallback:value.asBoolean(fallback);}
    private static boolean bool(GatewayRequest request,String name,boolean fallback){String v=request.queryParam(name);if(v==null||v.isBlank())return fallback;if(!v.equalsIgnoreCase("true")&&!v.equalsIgnoreCase("false"))throw new IllegalArgumentException(name+" must be true or false");return Boolean.parseBoolean(v);}
    private static int boundedInt(GatewayRequest r,String name,int fallback,int min,int max){String v=r.queryParam(name);if(v==null||v.isBlank())return fallback;try{int n=Integer.parseInt(v);if(n<min||n>max)throw new IllegalArgumentException(name+" must be between "+min+" and "+max);return n;}catch(NumberFormatException e){throw new IllegalArgumentException(name+" must be an integer");}}
}
