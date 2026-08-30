#!/usr/bin/env python3
from pathlib import Path

root = Path.cwd()

service = root / 'core/src/main/java/icu/funkye/clever/catalog/CatalogService.java'
s = service.read_text()
anchor = '''    private static CatalogSnapshot parse(JsonNode root) throws IOException {\n'''
insert = '''    public java.util.Optional<ObjectNode> findServer(String id) throws IOException {\n        if (id == null || id.isBlank()) return java.util.Optional.empty();\n        for (ObjectNode server : snapshot().servers()) {\n            JsonNode value = server.get("id");\n            if (value != null && value.isTextual() && id.equals(value.asText())) {\n                return java.util.Optional.of(server.deepCopy());\n            }\n        }\n        return java.util.Optional.empty();\n    }\n\n'''
if anchor not in s: raise SystemExit('CatalogService anchor missing')
service.write_text(s.replace(anchor, insert + anchor, 1))

api = root / 'core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java'
a = api.read_text()
a = a.replace('import icu.funkye.clever.auth.AuthService;\n', 'import icu.funkye.clever.auth.AuthService;\nimport icu.funkye.clever.auth.AuthenticationException;\nimport icu.funkye.clever.auth.Principal;\n')
a = a.replace('import icu.funkye.clever.registry.GatewayRecord;\n', 'import icu.funkye.clever.registry.GatewayRecord;\nimport icu.funkye.clever.registry.GatewayRegistryService;\nimport icu.funkye.clever.registry.Visibility;\n')
a = a.replace('import java.util.Set;\n', 'import java.util.Set;\nimport java.util.UUID;\n')
a = a.replace('''    private final CatalogService catalog;\n    private final boolean enabled;\n\n    public CatalogApi(AuthService auth, RegistryStore registry, CleverConfig config) {\n        this.auth = auth;\n        this.registry = registry;\n        this.catalog = new CatalogService(config.catalogFile());\n        this.enabled = config.catalogEnabled();\n    }\n''', '''    private final CatalogService catalog;\n    private final GatewayRegistryService gatewayRegistry;\n    private final boolean enabled;\n\n    public CatalogApi(AuthService auth, RegistryStore registry, CleverConfig config) {\n        this(auth, registry, null, config);\n    }\n\n    public CatalogApi(AuthService auth, RegistryStore registry, GatewayRegistryService gatewayRegistry, CleverConfig config) {\n        this.auth = auth;\n        this.registry = registry;\n        this.gatewayRegistry = gatewayRegistry;\n        this.catalog = new CatalogService(config.catalogFile());\n        this.enabled = config.catalogEnabled();\n    }\n''')
a = a.replace('''    public void register(Router router) {\n        router.get("/v1/catalog", ApiSecurity.permission(auth, "servers.read", this::list));\n    }\n''', '''    public void register(Router router) {\n        router.get("/v1/catalog", ApiSecurity.permission(auth, "servers.read", this::list));\n        if (gatewayRegistry != null) router.post("/v1/catalog/{id}/register", this::registerCatalogServer);\n    }\n\n    private GatewayResponse registerCatalogServer(GatewayRequest request) throws Exception {\n        Principal principal;\n        try { principal = auth.authenticate(request); }\n        catch (AuthenticationException e) { return ApiSecurity.error(401, e.getMessage()); }\n        if (!principal.authenticated()) return ApiSecurity.error(401, "Authentication required");\n        // No adminBypass shortcut: the caller must carry both explicit catalog registration capabilities.\n        if (!principal.hasPermission("servers.create")) return ApiSecurity.error(403, "Missing permission: servers.create");\n        if (!principal.hasPermission("gateways.create")) return ApiSecurity.error(403, "Missing permission: gateways.create");\n        if (!enabled) return ApiSecurity.error(404, "Catalog feature is disabled");\n\n        ObjectNode entry = catalog.findServer(request.pathParam("id")).orElse(null);\n        if (entry == null) return ApiSecurity.error(404, "Server not found in catalog");\n        ObjectNode body = request.body().length == 0 ? JSON.createObjectNode() : objectBody(request);\n        rejectUnknownRegistrationFields(body);\n\n        String url = text(entry, "url");\n        for (GatewayRecord existing : registry.listGateways()) {\n            if (url.equals(existing.url()) && catalogRegistrationVisible(principal, existing)) {\n                return ApiSecurity.error(409, "Server already registered");\n            }\n        }\n\n        Visibility visibility = Visibility.parse(body.has("visibility") ? requiredText(body, "visibility") : "private");\n        String teamId = nullableText(body, "team_id");\n        validateRegistrationScope(principal, visibility, teamId);\n        String name = body.has("name") ? requiredText(body, "name") : requiredText(entry, "name");\n        String apiKey = nullableText(body, "api_key");\n        String catalogAuth = text(entry, "auth_type");\n        Map<String,String> addHeaders = registrationHeaders(catalogAuth, apiKey);\n        String authType = normalizeCatalogAuth(catalogAuth, apiKey);\n        boolean oauthNeedsSetup = apiKey == null && isOauthCatalogAuth(catalogAuth);\n        long now = System.currentTimeMillis();\n        GatewayRecord candidate = new GatewayRecord(UUID.randomUUID().toString(), name, url,\n                catalogTransport(entry), authType, null, !oauthNeedsSetup, visibility, teamId, principal.subject(),\n                addHeaders, List.of(), now, now, 0, 0, 0, 0);\n        try {\n            GatewayRecord created = gatewayRegistry.createAndRefresh(candidate);\n            ObjectNode response = JSON.createObjectNode();\n            response.put("catalog_id", request.pathParam("id"));\n            response.put("gateway_id", created.id());\n            response.put("name", created.name());\n            response.put("status", created.enabled() ? "registered" : "requires_oauth_config");\n            response.put("visibility", created.visibility().wireValue());\n            if (created.teamId() != null) response.put("team_id", created.teamId());\n            return GatewayResponse.json(200, response.toString());\n        } catch (IllegalArgumentException e) {\n            return ApiSecurity.error(400, e.getMessage());\n        } catch (Exception e) {\n            return ApiSecurity.error(502, "Catalog registration failed");\n        }\n    }\n''')
helpers_anchor = '''    private static Set<String> queryTags(GatewayRequest request) {\n'''
helpers = '''    private static void validateRegistrationScope(Principal principal, Visibility visibility, String teamId) {\n        if (principal.subject() == null || principal.subject().isBlank()) throw new IllegalArgumentException("Authenticated identity required for catalog registration");\n        Set<String> teams = principal.teams();\n        if (teams != null && teams.isEmpty() && visibility != Visibility.PUBLIC) {\n            throw new IllegalArgumentException("Public-only tokens can only create public catalog registrations");\n        }\n        if (visibility == Visibility.TEAM) {\n            if (teamId == null) throw new IllegalArgumentException("team_id is required when visibility is 'team'");\n            if (teams == null || !teams.contains(teamId)) throw new IllegalArgumentException("Requested team is not in the caller's token scope");\n        } else if (teamId != null) {\n            throw new IllegalArgumentException("team_id is only allowed when visibility is 'team'");\n        }\n    }\n\n    private static Map<String,String> registrationHeaders(String catalogAuth, String apiKey) {\n        if (apiKey == null) return Map.of();\n        String normalized = catalogAuth == null ? "open" : catalogAuth.trim().toLowerCase(Locale.ROOT);\n        if (normalized.equals("open")) throw new IllegalArgumentException("api_key is not valid for an open catalog server");\n        if (normalized.equals("api key") || normalized.equals("api") || normalized.startsWith("oauth")) {\n            return Map.of("Authorization", "Bearer " + apiKey);\n        }\n        return Map.of("X-API-Key", apiKey);\n    }\n\n    private static String normalizeCatalogAuth(String catalogAuth, String apiKey) {\n        if (apiKey != null) return "open"; // secret is carried in encrypted add_headers; avoid a second credential source.\n        return isOauthCatalogAuth(catalogAuth) ? "oauth" : "open";\n    }\n\n    private static boolean isOauthCatalogAuth(String value) {\n        return value != null && value.trim().toLowerCase(Locale.ROOT).startsWith("oauth");\n    }\n\n    private static String catalogTransport(ObjectNode entry) {\n        String transport = text(entry, "transport");\n        return transport == null || transport.isBlank() ? "streamable-http" : transport;\n    }\n\n    private static void rejectUnknownRegistrationFields(ObjectNode body) {\n        Set<String> allowed = Set.of("name", "api_key", "visibility", "team_id");\n        body.fieldNames().forEachRemaining(name -> {\n            if (!allowed.contains(name)) throw new IllegalArgumentException("Unsupported catalog registration field: " + name);\n        });\n    }\n\n    private static ObjectNode objectBody(GatewayRequest request) throws Exception {\n        JsonNode parsed = JSON.readTree(request.body());\n        if (!(parsed instanceof ObjectNode object)) throw new IllegalArgumentException("Request body must be a JSON object");\n        return object;\n    }\n\n    private static String requiredText(ObjectNode node, String field) {\n        JsonNode value = node.get(field);\n        if (value == null || !value.isTextual() || value.asText().isBlank()) throw new IllegalArgumentException(field + " is required");\n        return value.asText().trim();\n    }\n\n    private static String nullableText(ObjectNode node, String field) {\n        JsonNode value = node.get(field);\n        if (value == null || value.isNull()) return null;\n        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");\n        String text = value.asText().trim();\n        return text.isEmpty() ? null : text;\n    }\n\n'''
if helpers_anchor not in a: raise SystemExit('CatalogApi helper anchor missing')
a = a.replace(helpers_anchor, helpers + helpers_anchor, 1)
api.write_text(a)

app = root / 'core/src/main/java/icu/funkye/clever/CleverApplication.java'
t = app.read_text()
old = '        new CatalogApi(auth, store, config).register(router);\n'
new = '        new CatalogApi(auth, store, gatewayRegistry, config).register(router);\n'
if old not in t: raise SystemExit('CleverApplication CatalogApi anchor missing')
app.write_text(t.replace(old,new,1))

# Focused contract tests deliberately exercise pure policy/codec helpers through package-private facade hooks
# by adding a package test helper API instead of standing up AuthService/Router for every negative case.
# These methods remain package-private and are not product API.
a = api.read_text()
marker = '''    private static Set<String> queryTags(GatewayRequest request) {\n'''
test_hooks = '''    static void validateRegistrationScopeForTest(Principal p, Visibility v, String team) { validateRegistrationScope(p, v, team); }\n    static Map<String,String> registrationHeadersForTest(String auth, String key) { return registrationHeaders(auth, key); }\n\n'''
api.write_text(a.replace(marker, test_hooks + marker, 1))

test = root / 'core/src/test/java/icu/funkye/clever/catalog/CatalogRegistrationPolicyTest.java'
test.parent.mkdir(parents=True, exist_ok=True)
test.write_text(r'''package icu.funkye.clever.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CatalogRegistrationPolicyTest {
    @Test
    void publicOnlyTokenMustExplicitlyChoosePublic() {
        Principal token = new Principal("alice", CredentialType.API_TOKEN,
                Set.of("servers.create", "gateways.create"), Set.of(), false);
        CatalogApi.validateRegistrationScopeForTest(token, Visibility.PUBLIC, null);
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.PRIVATE, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Public-only");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, "team-a"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Public-only");
    }

    @Test
    void teamRegistrationMustStayInsideCallerScope() {
        Principal token = new Principal("alice", CredentialType.API_TOKEN,
                Set.of("servers.create", "gateways.create"), Set.of("team-a"), false);
        CatalogApi.validateRegistrationScopeForTest(token, Visibility.PRIVATE, null);
        CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, "team-a");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, "team-b"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("token scope");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.TEAM, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("team_id is required");
        assertThatThrownBy(() -> CatalogApi.validateRegistrationScopeForTest(token, Visibility.PRIVATE, "team-a"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only allowed");
    }

    @Test
    void apiKeyMappingNeverReturnsTheRawSecretAsMetadata() {
        assertThat(CatalogApi.registrationHeadersForTest("API Key", "sekret"))
                .containsExactly(Map.entry("Authorization", "Bearer sekret"));
        assertThat(CatalogApi.registrationHeadersForTest("OAuth2.1", "sekret"))
                .containsExactly(Map.entry("Authorization", "Bearer sekret"));
        assertThat(CatalogApi.registrationHeadersForTest("custom", "sekret"))
                .containsExactly(Map.entry("X-API-Key", "sekret"));
        assertThatThrownBy(() -> CatalogApi.registrationHeadersForTest("Open", "sekret"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
''')
print('implemented safe non-admin catalog registration')
