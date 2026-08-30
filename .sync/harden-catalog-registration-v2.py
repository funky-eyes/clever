#!/usr/bin/env python3
from pathlib import Path

root = Path.cwd()

# 1) Add a narrow static-credential egress resolver. Generic addHeaders remains unable to set protected auth headers.
resolver = root / 'core/src/main/java/icu/funkye/clever/upstream/GatewayCredentialResolver.java'
resolver.write_text(r'''package icu.funkye.clever.upstream;

import icu.funkye.clever.registry.GatewayRecord;
import java.net.http.HttpRequest;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves explicitly typed, encrypted-at-rest Gateway credentials into outbound headers.
 * Generic addHeaders never gets authority to set protected authentication headers.
 */
public final class GatewayCredentialResolver {
    public static final String STATIC_BEARER = "static-bearer";
    public static final String STATIC_API_KEY = "static-api-key";

    private GatewayCredentialResolver() {}

    public static void validate(GatewayRecord gateway) {
        if (gateway == null) throw new IllegalArgumentException("Gateway is required");
        String type = normalize(gateway.authType());
        if (STATIC_BEARER.equals(type)) {
            String value = exactCredential(gateway.addHeaders(), "Authorization");
            if (!value.regionMatches(true, 0, "Bearer ", 0, 7) || value.substring(7).trim().isEmpty()) {
                throw new IllegalArgumentException("static-bearer Gateway requires a non-empty Bearer Authorization credential");
            }
            rejectOtherCredentialHeaders(gateway.addHeaders(), "authorization");
        } else if (STATIC_API_KEY.equals(type)) {
            String value = exactCredential(gateway.addHeaders(), "X-API-Key");
            if (value.isBlank()) throw new IllegalArgumentException("static-api-key Gateway requires a non-empty X-API-Key credential");
            rejectOtherCredentialHeaders(gateway.addHeaders(), "x-api-key");
        }
    }

    public static void apply(HttpRequest.Builder builder, GatewayRecord gateway) {
        String type = normalize(gateway.authType());
        if (STATIC_BEARER.equals(type)) {
            validate(gateway);
            builder.setHeader("authorization", exactCredential(gateway.addHeaders(), "Authorization"));
        } else if (STATIC_API_KEY.equals(type)) {
            validate(gateway);
            builder.setHeader("X-API-Key", exactCredential(gateway.addHeaders(), "X-API-Key"));
        }
    }

    public static boolean isStaticCredential(String authType) {
        String type = normalize(authType);
        return STATIC_BEARER.equals(type) || STATIC_API_KEY.equals(type);
    }

    private static String exactCredential(Map<String,String> headers, String required) {
        String found = null;
        for (Map.Entry<String,String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(required)) {
                if (found != null) throw new IllegalArgumentException("Duplicate credential header: " + required);
                found = e.getValue();
            }
        }
        if (found == null || found.isBlank()) throw new IllegalArgumentException("Missing Gateway credential header: " + required);
        return found.trim();
    }

    private static void rejectOtherCredentialHeaders(Map<String,String> headers, String allowedLower) {
        for (String key : headers.keySet()) {
            String lower = key.toLowerCase(Locale.ROOT);
            if (("authorization".equals(lower) || "x-api-key".equals(lower)) && !allowedLower.equals(lower)) {
                throw new IllegalArgumentException("Gateway credential type does not permit header: " + key);
            }
        }
    }

    private static String normalize(String value) {
        return value == null ? "open" : value.trim().toLowerCase(Locale.ROOT);
    }
}
''')

client = root / 'core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java'
c = client.read_text()
old = '''    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (gateway == null) throw new IllegalArgumentException("Gateway is required");
        targetPolicy.validate(gateway.url());
        oauthTokenProvider.validateConfiguration(gateway);
    }
'''
new = '''    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (gateway == null) throw new IllegalArgumentException("Gateway is required");
        targetPolicy.validate(gateway.url());
        GatewayCredentialResolver.validate(gateway);
        oauthTokenProvider.validateConfiguration(gateway);
    }
'''
if old not in c: raise SystemExit('McpUpstreamClient validateConfiguration anchor missing')
c = c.replace(old, new, 1)
anchor = '''        boolean oauth = "oauth".equals(gateway.authType());
        for (Map.Entry<String, String> entry : gateway.addHeaders().entrySet()) {
'''
replacement = '''        boolean oauth = "oauth".equals(gateway.authType());
        // Authentication credentials are injected only through the typed credential resolver. Generic
        // addHeaders remains subject to PROTECTED_HEADERS and therefore cannot spoof Authorization.
        GatewayCredentialResolver.apply(builder, gateway);
        for (Map.Entry<String, String> entry : gateway.addHeaders().entrySet()) {
'''
if anchor not in c: raise SystemExit('McpUpstreamClient credential injection anchor missing')
client.write_text(c.replace(anchor, replacement, 1))

# 2) Inject IdentityStore into CatalogApi and require current DB membership in addition to token scope.
api = root / 'core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java'
a = api.read_text()
a = a.replace('import icu.funkye.clever.auth.Principal;\n', 'import icu.funkye.clever.auth.Principal;\nimport icu.funkye.clever.auth.IdentityStore;\n')
a = a.replace('''    private final CatalogService catalog;
    private final GatewayRegistryService gatewayRegistry;
    private final boolean enabled;

    public CatalogApi(AuthService auth, RegistryStore registry, CleverConfig config) {
        this(auth, registry, null, config);
    }

    public CatalogApi(AuthService auth, RegistryStore registry, GatewayRegistryService gatewayRegistry, CleverConfig config) {
        this.auth = auth;
        this.registry = registry;
        this.gatewayRegistry = gatewayRegistry;
        this.catalog = new CatalogService(config.catalogFile());
        this.enabled = config.catalogEnabled();
    }
''', '''    private final CatalogService catalog;
    private final GatewayRegistryService gatewayRegistry;
    private final IdentityStore identities;
    private final boolean enabled;

    public CatalogApi(AuthService auth, RegistryStore registry, CleverConfig config) {
        this(auth, registry, null, null, config);
    }

    public CatalogApi(AuthService auth, RegistryStore registry, GatewayRegistryService gatewayRegistry, CleverConfig config) {
        this(auth, registry, gatewayRegistry, null, config);
    }

    public CatalogApi(AuthService auth, RegistryStore registry, GatewayRegistryService gatewayRegistry,
                      IdentityStore identities, CleverConfig config) {
        this.auth = auth;
        this.registry = registry;
        this.gatewayRegistry = gatewayRegistry;
        this.identities = identities;
        this.catalog = new CatalogService(config.catalogFile());
        this.enabled = config.catalogEnabled();
    }
''')
a = a.replace('''        validateRegistrationScope(principal, visibility, teamId);
''', '''        validateRegistrationScope(principal, visibility, teamId);
        validateCurrentMembership(principal, visibility, teamId);
''', 1)
a = a.replace('''    private static Map<String,String> registrationHeaders(String catalogAuth, String apiKey) {
''', '''    private void validateCurrentMembership(Principal principal, Visibility visibility, String teamId) throws Exception {
        if (visibility != Visibility.TEAM) return;
        if (identities == null) throw new IllegalStateException("IdentityStore is required for team catalog registration");
        boolean active = identities.listTeamMembers(teamId).stream().anyMatch(member -> principal.subject().equals(member.userId()));
        if (!active) throw new IllegalArgumentException("Caller is no longer an active member of the requested team");
    }

    private static Map<String,String> registrationHeaders(String catalogAuth, String apiKey) {
''', 1)
a = a.replace('''    private static String normalizeCatalogAuth(String catalogAuth, String apiKey) {
        if (apiKey != null) return "open"; // secret is carried in encrypted add_headers; avoid a second credential source.
        return isOauthCatalogAuth(catalogAuth) ? "oauth" : "open";
    }
''', '''    private static String normalizeCatalogAuth(String catalogAuth, String apiKey) {
        if (apiKey != null) {
            String normalized = catalogAuth == null ? "open" : catalogAuth.trim().toLowerCase(Locale.ROOT);
            if (normalized.equals("api key") || normalized.equals("api") || normalized.startsWith("oauth")) {
                return icu.funkye.clever.upstream.GatewayCredentialResolver.STATIC_BEARER;
            }
            return icu.funkye.clever.upstream.GatewayCredentialResolver.STATIC_API_KEY;
        }
        return isOauthCatalogAuth(catalogAuth) ? "oauth" : "open";
    }
''', 1)
api.write_text(a)

app = root / 'core/src/main/java/icu/funkye/clever/CleverApplication.java'
t = app.read_text()
old = '        new CatalogApi(auth, store, gatewayRegistry, config).register(router);\n'
new = '        new CatalogApi(auth, store, gatewayRegistry, identities, config).register(router);\n'
if old not in t: raise SystemExit('CleverApplication v1 catalog wiring anchor missing')
app.write_text(t.replace(old, new, 1))

# 3) Add direct credential egress tests with a real loopback MCP endpoint.
test = root / 'core/src/test/java/icu/funkye/clever/upstream/GatewayCredentialResolverE2ETest.java'
test.write_text(r'''package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class GatewayCredentialResolverE2ETest {
    @Test
    void typedBearerCredentialReachesUpstreamWhileGenericAuthorizationRemainsBlocked() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = server(authorization, new AtomicReference<>());
        try {
            McpUpstreamClient client = client();
            GatewayRecord typed = gateway(server, GatewayCredentialResolver.STATIC_BEARER,
                    Map.of("Authorization", "Bearer encrypted-secret"));
            client.invoke(typed, "tools/list");
            assertThat(authorization.get()).isEqualTo("Bearer encrypted-secret");

            authorization.set(null);
            GatewayRecord generic = gateway(server, "open", Map.of("Authorization", "Bearer must-not-leak"));
            client.invoke(generic, "tools/list");
            assertThat(authorization.get()).isNull();
        } finally { server.stop(0); }
    }

    @Test
    void typedApiKeyReachesUpstreamAndMismatchedCredentialFailsBeforeNetwork() throws Exception {
        AtomicReference<String> apiKey = new AtomicReference<>();
        HttpServer server = server(new AtomicReference<>(), apiKey);
        try {
            McpUpstreamClient client = client();
            GatewayRecord typed = gateway(server, GatewayCredentialResolver.STATIC_API_KEY,
                    Map.of("X-API-Key", "encrypted-secret"));
            client.invoke(typed, "tools/list");
            assertThat(apiKey.get()).isEqualTo("encrypted-secret");

            GatewayRecord invalid = gateway(server, GatewayCredentialResolver.STATIC_BEARER,
                    Map.of("X-API-Key", "wrong-channel"));
            assertThatThrownBy(() -> client.validateConfiguration(invalid))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Authorization");
        } finally { server.stop(0); }
    }

    private static McpUpstreamClient client() {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(http, Duration.ofSeconds(5), 64 * 1024, 0, policy);
        return new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024, policy, oauth, PlatformRuntimeMetrics.disabled());
    }

    private static GatewayRecord gateway(HttpServer server, String authType, Map<String,String> headers) {
        return new GatewayRecord("g", "g", "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable-http", authType, null, true, Visibility.PUBLIC, null, "owner", headers, List.of(),
                1, 1, 0, 0, 0, 0);
    }

    private static HttpServer server(AtomicReference<String> auth, AtomicReference<String> apiKey) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                apiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
                String request = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(request).path("id").asText();
                byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{\"resultType\":\"complete\",\"tools\":[]}}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally { exchange.close(); }
        });
        server.start();
        return server;
    }
}
''')

# 4) Extend catalog policy tests for current-membership behavior through a small package-visible helper.
api = root / 'core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java'
a = api.read_text()
marker = '    static void validateRegistrationScopeForTest(Principal p, Visibility v, String team) { validateRegistrationScope(p, v, team); }\n'
if marker not in a: raise SystemExit('CatalogApi test helper anchor missing')
a = a.replace(marker, marker + '''    static boolean activeMembershipForTest(Principal p, String team, java.util.List<icu.funkye.clever.auth.TeamMemberRecord> members) {
        return members.stream().anyMatch(member -> p.subject().equals(member.userId()));
    }
''', 1)
# Reuse the helper in production implementation to make the exact predicate testable.
a = a.replace('boolean active = identities.listTeamMembers(teamId).stream().anyMatch(member -> principal.subject().equals(member.userId()));',
              'boolean active = activeMembershipForTest(principal, teamId, identities.listTeamMembers(teamId));', 1)
api.write_text(a)

pt = root / 'core/src/test/java/icu/funkye/clever/catalog/CatalogRegistrationPolicyTest.java'
p = pt.read_text()
insert_before = '\n}\n'
extra = r'''
    @Test
    void staleTeamClaimDoesNotCountAsCurrentMembership() {
        Principal token = new Principal("alice", CredentialType.API_TOKEN,
                Set.of("servers.create", "gateways.create"), Set.of("team-a"), false);
        assertThat(CatalogApi.activeMembershipForTest(token, "team-a", java.util.List.of(
                new icu.funkye.clever.auth.TeamMemberRecord("team-a", "alice", "alice", null, "viewer", 1)))).isTrue();
        assertThat(CatalogApi.activeMembershipForTest(token, "team-a", java.util.List.of(
                new icu.funkye.clever.auth.TeamMemberRecord("team-a", "bob", "bob", null, "viewer", 1)))).isFalse();
    }
'''
if not p.endswith(insert_before): raise SystemExit('CatalogRegistrationPolicyTest closing anchor missing')
pt.write_text(p[:-3] + extra + '\n}\n')

print('hardened catalog registration with typed credentials and active membership')
