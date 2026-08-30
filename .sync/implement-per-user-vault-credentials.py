from pathlib import Path

ROOT = Path('.')

def read(path): return (ROOT / path).read_text()
def write(path, content):
    p = ROOT / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)
def replace(path, old, new):
    text = read(path)
    if old not in text:
        raise SystemExit(f'missing anchor in {path}: {old[:140]!r}')
    write(path, text.replace(old, new, 1))

write('core/src/main/java/icu/funkye/clever/upstream/PerUserCredentialProvider.java', '''package icu.funkye.clever.upstream;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import java.util.Map;

/** Late-materializes request-scoped upstream credentials without exposing them to plugins or registry records. */
@FunctionalInterface
public interface PerUserCredentialProvider {
    Map<String, String> resolve(GatewayRecord gateway, Principal principal) throws Exception;

    static PerUserCredentialProvider disabled() { return (gateway, principal) -> Map.of(); }
}
''')

write('core/src/main/java/icu/funkye/clever/upstream/VaultCredentialSettings.java', '''package icu.funkye.clever.upstream;

import java.net.URI;
import java.time.Duration;

/** Operator-owned HashiCorp Vault KV v2 settings for per-user non-OAuth credentials. */
public record VaultCredentialSettings(
        boolean enabled, URI address, String token, String namespace, String mount, String prefix,
        Duration connectTimeout, Duration requestTimeout, int maxResponseBytes) {

    public VaultCredentialSettings {
        mount = cleanSegment(mount, "mount");
        prefix = cleanPath(prefix, "prefix");
        namespace = namespace == null ? "" : namespace.trim();
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative())
            throw new IllegalArgumentException("Vault connect timeout must be positive");
        if (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative())
            throw new IllegalArgumentException("Vault request timeout must be positive");
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("Vault max response bytes must be positive");
        if (enabled) {
            if (address == null || !("https".equalsIgnoreCase(address.getScheme()) || "http".equalsIgnoreCase(address.getScheme())))
                throw new IllegalArgumentException("CLEVER_VAULT_ADDR must use http or https");
            if (address.getHost() == null || address.getUserInfo() != null || address.getQuery() != null || address.getFragment() != null)
                throw new IllegalArgumentException("CLEVER_VAULT_ADDR must be an origin URL without user-info, query, or fragment");
            if (token == null || token.isBlank()) throw new IllegalArgumentException("CLEVER_VAULT_TOKEN is required when Vault credentials are enabled");
        }
    }

    public static VaultCredentialSettings fromSystem() {
        boolean enabled = bool("CLEVER_VAULT_CREDENTIALS_ENABLED", false);
        String raw = value("CLEVER_VAULT_ADDR", "http://127.0.0.1:8200");
        URI address = enabled ? URI.create(raw.trim()) : URI.create("http://127.0.0.1:8200");
        return new VaultCredentialSettings(enabled, address, System.getenv("CLEVER_VAULT_TOKEN"),
                value("CLEVER_VAULT_NAMESPACE", ""), value("CLEVER_VAULT_KV_MOUNT", "secret"),
                value("CLEVER_VAULT_KV_PATH_PREFIX", "contextforge/oauth"),
                Duration.ofMillis(integer("CLEVER_VAULT_CONNECT_TIMEOUT_MS", 3000)),
                Duration.ofMillis(integer("CLEVER_VAULT_REQUEST_TIMEOUT_MS", 5000)),
                integer("CLEVER_VAULT_MAX_RESPONSE_BYTES", 1024 * 1024));
    }

    private static String value(String key, String fallback) {
        String v = System.getenv(key); return v == null || v.isBlank() ? fallback : v.trim();
    }
    private static int integer(String key, int fallback) {
        String v = System.getenv(key); return v == null || v.isBlank() ? fallback : Integer.parseInt(v.trim());
    }
    private static boolean bool(String key, boolean fallback) {
        String v = System.getenv(key); return v == null || v.isBlank() ? fallback : Boolean.parseBoolean(v.trim());
    }
    private static String cleanSegment(String value, String label) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty() || v.contains("/") || v.contains("\\\\") || v.contains(".."))
            throw new IllegalArgumentException("Vault " + label + " must be one path segment");
        return v;
    }
    private static String cleanPath(String value, String label) {
        String v = value == null ? "" : value.trim();
        while (v.startsWith("/")) v = v.substring(1);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        if (v.isEmpty() || v.contains("..") || v.contains("\\\\"))
            throw new IllegalArgumentException("Vault " + label + " must be a safe relative path");
        for (String part : v.split("/")) if (part.isBlank()) throw new IllegalArgumentException("Vault " + label + " contains an empty path segment");
        return v;
    }
}
''')

write('core/src/main/java/icu/funkye/clever/upstream/VaultPerUserCredentialProvider.java', '''package icu.funkye.clever.upstream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Reads Context-Forge-compatible per-user auth headers from HashiCorp Vault KV v2. */
public final class VaultPerUserCredentialProvider implements PerUserCredentialProvider {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final VaultCredentialSettings settings;
    private final HttpClient client;

    public VaultPerUserCredentialProvider(VaultCredentialSettings settings) {
        this(settings, HttpClient.newBuilder().connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    VaultPerUserCredentialProvider(VaultCredentialSettings settings, HttpClient client) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings");
        this.client = java.util.Objects.requireNonNull(client, "client");
    }

    public static PerUserCredentialProvider fromSystem() {
        VaultCredentialSettings settings = VaultCredentialSettings.fromSystem();
        return settings.enabled() ? new VaultPerUserCredentialProvider(settings) : PerUserCredentialProvider.disabled();
    }

    @Override public Map<String, String> resolve(GatewayRecord gateway, Principal principal) throws Exception {
        if (!settings.enabled() || gateway == null || principal == null || !principal.authenticated()
                || principal.subject() == null || principal.subject().isBlank()) return Map.of();
        String team = teamFor(gateway, principal);
        URI uri = vaultUri(gateway.url(), team, principal.subject());
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(settings.requestTimeout())
                .header("X-Vault-Token", settings.token()).GET();
        if (!settings.namespace().isBlank()) request.header("X-Vault-Namespace", settings.namespace());
        HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        String body;
        try (InputStream in = response.body()) { body = readBounded(in, settings.maxResponseBytes()); }
        if (response.statusCode() == 404) return Map.of();
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IllegalStateException("Vault credential lookup failed with HTTP " + response.statusCode());
        JsonNode headers = JSON.readTree(body).path("data").path("data").path("headers");
        if (!headers.isObject() || headers.isEmpty()) return Map.of();
        LinkedHashMap<String,String> out = new LinkedHashMap<>();
        headers.fields().forEachRemaining(e -> {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue().isTextual() && !e.getValue().asText().isBlank())
                out.put(e.getKey(), e.getValue().asText());
        });
        return Map.copyOf(out);
    }

    URI vaultUri(String gatewayUrl, String team, String subject) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(gatewayUrl.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        String teamSegment = encode(team == null ? "shared" : team);
        String userSegment = encode(subject);
        String base = settings.address().toString();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return URI.create(base + "/v1/" + settings.mount() + "/data/" + settings.prefix() + "/"
                + teamSegment + "/" + hash + "/" + userSegment);
    }

    static String teamFor(GatewayRecord gateway, Principal principal) {
        if (gateway.teamId() != null && principal.teams() != null && principal.teams().contains(gateway.teamId()))
            return gateway.teamId();
        if (principal.teams() != null && principal.teams().size() == 1) return principal.teams().iterator().next();
        return null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
    private static String readBounded(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buffer = new byte[8192]; int total = 0;
        for (int n; (n = in.read(buffer)) >= 0;) {
            total += n; if (total > maxBytes) throw new IllegalStateException("Vault response exceeds configured maximum");
            out.write(buffer, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
''')

# Evolve the typed resolver to accept request-scoped credentials without making generic headers authoritative.
replace('core/src/main/java/icu/funkye/clever/upstream/GatewayCredentialResolver.java',
'''    public static void apply(HttpRequest.Builder builder, GatewayRecord gateway) {
        String type = normalize(gateway.authType());
        if (STATIC_BEARER.equals(type)) {
            validate(gateway);
            builder.setHeader("authorization", exactCredential(gateway.addHeaders(), "Authorization"));
        } else if (STATIC_API_KEY.equals(type)) {
            validate(gateway);
            builder.setHeader("X-API-Key", exactCredential(gateway.addHeaders(), "X-API-Key"));
        }
    }
''',
'''    public static void apply(HttpRequest.Builder builder, GatewayRecord gateway) {
        apply(builder, gateway, Map.of());
    }

    /** Per-user typed credentials take precedence; missing/empty values fall back to encrypted static gateway auth. */
    public static void apply(HttpRequest.Builder builder, GatewayRecord gateway, Map<String,String> perUserHeaders) {
        String type = normalize(gateway.authType());
        Map<String,String> scoped = perUserHeaders == null ? Map.of() : perUserHeaders;
        if (STATIC_BEARER.equals(type)) {
            String value = optionalCredential(scoped, "Authorization");
            if (value == null) { validate(gateway); value = exactCredential(gateway.addHeaders(), "Authorization"); }
            if (!value.regionMatches(true, 0, "Bearer ", 0, 7) || value.substring(7).trim().isEmpty())
                throw new IllegalArgumentException("per-user static-bearer credential must be a non-empty Bearer Authorization value");
            rejectOtherCredentialHeaders(scoped, "authorization");
            builder.setHeader("authorization", value);
        } else if (STATIC_API_KEY.equals(type)) {
            String value = optionalCredential(scoped, "X-API-Key");
            if (value == null) { validate(gateway); value = exactCredential(gateway.addHeaders(), "X-API-Key"); }
            if (value.isBlank()) throw new IllegalArgumentException("per-user static-api-key credential must be non-empty");
            rejectOtherCredentialHeaders(scoped, "x-api-key");
            builder.setHeader("X-API-Key", value);
        }
    }
''')
replace('core/src/main/java/icu/funkye/clever/upstream/GatewayCredentialResolver.java',
'''    private static String exactCredential(Map<String,String> headers, String required) {''',
'''    private static String optionalCredential(Map<String,String> headers, String required) {
        String found = null;
        for (Map.Entry<String,String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(required)) {
                if (found != null) throw new IllegalArgumentException("Duplicate credential header: " + required);
                found = e.getValue();
            }
        }
        return found == null || found.isBlank() ? null : found.trim();
    }

    private static String exactCredential(Map<String,String> headers, String required) {''')

# Wire resolution into MCP egress. Lookup errors deliberately fall back to static gateway credentials, matching Context Forge #5651.
replace('core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java',
'''    private final GatewayOAuthTokenProvider oauthTokenProvider;
    private final PlatformRuntimeMetrics metrics;''',
'''    private final GatewayOAuthTokenProvider oauthTokenProvider;
    private final PerUserCredentialProvider perUserCredentialProvider;
    private final PlatformRuntimeMetrics metrics;''')
replace('core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java',
'''        this.oauthTokenProvider = java.util.Objects.requireNonNull(oauthTokenProvider, "oauthTokenProvider");
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");''',
'''        this.oauthTokenProvider = java.util.Objects.requireNonNull(oauthTokenProvider, "oauthTokenProvider");
        this.perUserCredentialProvider = VaultPerUserCredentialProvider.fromSystem();
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");''')
# Package-private test constructor chain ends in full constructor; add provider overload while preserving old callers.
old = '''    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this.client = client;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.targetPolicy = targetPolicy;
        this.oauthTokenProvider = oauthTokenProvider;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
    }
'''
new = '''    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this(client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider, metrics, tracer,
                PerUserCredentialProvider.disabled());
    }

    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics, TelemetryTracer tracer,
                      PerUserCredentialProvider perUserCredentialProvider) {
        this.client = client;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.targetPolicy = targetPolicy;
        this.oauthTokenProvider = oauthTokenProvider;
        this.perUserCredentialProvider = java.util.Objects.requireNonNull(perUserCredentialProvider, "perUserCredentialProvider");
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
    }
'''
replace('core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java', old, new)
replace('core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java',
'''        GatewayCredentialResolver.apply(builder, gateway);
        for (Map.Entry<String, String> entry : gateway.addHeaders().entrySet()) {''',
'''        Map<String,String> perUserCredentials = Map.of();
        if (!oauth && inbound != null && inbound.principal() != null && inbound.principal().authenticated()) {
            try {
                perUserCredentials = perUserCredentialProvider.resolve(gateway, inbound.principal());
            } catch (Exception ignored) {
                // Context Forge #5651 semantics: Vault lookup failure must not make an otherwise valid static
                // gateway credential unavailable. Never log request-scoped credential material.
                perUserCredentials = Map.of();
            }
        }
        GatewayCredentialResolver.apply(builder, gateway, perUserCredentials);
        for (Map.Entry<String, String> entry : gateway.addHeaders().entrySet()) {''')

# Unit/path + loopback E2E coverage.
write('core/src/test/java/icu/funkye/clever/upstream/VaultPerUserCredentialProviderTest.java', '''package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VaultPerUserCredentialProviderTest {
    private static VaultCredentialSettings settings() {
        return new VaultCredentialSettings(true, URI.create("https://vault.example:8200"), "vault-token", "ns",
                "secret", "contextforge/oauth", Duration.ofSeconds(1), Duration.ofSeconds(1), 65536);
    }
    @Test void pathMatchesContextForgeKvV2ContractAndEncodesIdentity() throws Exception {
        VaultPerUserCredentialProvider p = new VaultPerUserCredentialProvider(settings());
        GatewayRecord g = gateway("https://mcp.example.com/path", "team-a");
        Principal caller = principal("alice@example.com", Set.of("team-a"));
        assertThat(p.vaultUri(g.url(), VaultPerUserCredentialProvider.teamFor(g, caller), caller.subject()).toString())
                .isEqualTo("https://vault.example:8200/v1/secret/data/contextforge/oauth/team-a/ea599f24410ef778/alice%40example.com");
    }
    @Test void teamSelectionNeverDependsOnSetIterationOrder() {
        GatewayRecord publicGateway = gateway("https://mcp.example.com", null);
        assertThat(VaultPerUserCredentialProvider.teamFor(publicGateway, principal("u", Set.of("a")))).isEqualTo("a");
        assertThat(VaultPerUserCredentialProvider.teamFor(publicGateway, principal("u", Set.of("a","b")))).isNull();
        GatewayRecord teamGateway = gateway("https://mcp.example.com", "b");
        assertThat(VaultPerUserCredentialProvider.teamFor(teamGateway, principal("u", Set.of("a","b")))).isEqualTo("b");
    }
    private static Principal principal(String subject, Set<String> teams) {
        return new Principal(subject, CredentialType.API_TOKEN, Set.of("tools.invoke"), teams, false);
    }
    private static GatewayRecord gateway(String url, String team) {
        return new GatewayRecord("g","g",url,"streamable-http",GatewayCredentialResolver.STATIC_BEARER,null,true,
                team == null ? Visibility.PUBLIC : Visibility.TEAM,team,"owner",Map.of("Authorization","Bearer static"),List.of(),1,1,0,0,0,0);
    }
}
''')

# Extend existing E2E with a provider-backed invocation, fallback, and strict typed filtering.
path='core/src/test/java/icu/funkye/clever/upstream/GatewayCredentialResolverE2ETest.java'
text=read(path)
text=text.replace('import icu.funkye.clever.observability.PlatformRuntimeMetrics;\n', 'import icu.funkye.clever.auth.CredentialType;\nimport icu.funkye.clever.auth.Principal;\nimport icu.funkye.clever.observability.PlatformRuntimeMetrics;\n')
marker='''    private static McpUpstreamClient client() {'''
method='''    @Test
    void perUserCredentialOverridesStaticAndLookupFailureFallsBackWithoutCallerAuthLeak() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = server(authorization, new AtomicReference<>());
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(http, Duration.ofSeconds(5), 64 * 1024, 0, policy);
            PerUserCredentialProvider perUser = (gateway, principal) -> Map.of("Authorization", "Bearer per-user");
            McpUpstreamClient client = new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024, policy, oauth,
                    PlatformRuntimeMetrics.disabled(), icu.funkye.clever.observability.TelemetryTracer.disabled(), perUser);
            GatewayRecord gateway = gateway(server, GatewayCredentialResolver.STATIC_BEARER,
                    Map.of("Authorization", "Bearer static"));
            Principal principal = new Principal("alice@example.com", CredentialType.API_TOKEN, Set.of("tools.invoke"), Set.of("team-a"), false);
            icu.funkye.clever.routing.GatewayRequest inbound = new icu.funkye.clever.routing.GatewayRequest("POST","/mcp",null,
                    Map.of("Authorization",List.of("Bearer caller-secret")),new byte[0],new InetSocketAddress("127.0.0.1",1000)).withPrincipal(principal);
            client.invoke(gateway, "tools/list", null, new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode(), inbound);
            assertThat(authorization.get()).isEqualTo("Bearer per-user");

            PerUserCredentialProvider broken = (g,p) -> { throw new IllegalStateException("vault unavailable secret=must-not-surface"); };
            McpUpstreamClient fallback = new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024, policy, oauth,
                    PlatformRuntimeMetrics.disabled(), icu.funkye.clever.observability.TelemetryTracer.disabled(), broken);
            fallback.invoke(gateway, "tools/list", null, new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode(), inbound);
            assertThat(authorization.get()).isEqualTo("Bearer static");
        } finally { server.stop(0); }
    }

    @Test
    void perUserCredentialCannotSmuggleMismatchedProtectedCredential() throws Exception {
        java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://example.com"));
        GatewayRecord gateway = new GatewayRecord("g","g","https://example.com","streamable-http",
                GatewayCredentialResolver.STATIC_BEARER,null,true,Visibility.PUBLIC,null,"owner",
                Map.of("Authorization","Bearer static"),List.of(),1,1,0,0,0,0);
        assertThatThrownBy(() -> GatewayCredentialResolver.apply(builder, gateway,
                Map.of("Authorization","Bearer user","X-API-Key","smuggled")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("does not permit header");
    }

'''
if marker not in text: raise SystemExit('E2E insertion anchor missing')
write(path,text.replace(marker,method+marker,1))

write('core/src/test/java/icu/funkye/clever/upstream/VaultCredentialHttpE2ETest.java', '''package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class VaultCredentialHttpE2ETest {
    @Test void vaultRequestUsesOperatorTokenAndReturnsOnlyCredentialPayload() throws Exception {
        AtomicReference<String> rawPath=new AtomicReference<>(), token=new AtomicReference<>(), namespace=new AtomicReference<>(), auth=new AtomicReference<>();
        HttpServer vault=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        vault.createContext("/",x->{try{rawPath.set(x.getRequestURI().getRawPath());token.set(x.getRequestHeaders().getFirst("X-Vault-Token"));namespace.set(x.getRequestHeaders().getFirst("X-Vault-Namespace"));
            byte[] b="{\\\"data\\\":{\\\"data\\\":{\\\"headers\\\":{\\\"Authorization\\\":\\\"Bearer vault-user\\\"}}}}".getBytes();x.getResponseHeaders().set("content-type","application/json");x.sendResponseHeaders(200,b.length);x.getResponseBody().write(b);}finally{x.close();}});vault.start();
        HttpServer upstream=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        upstream.createContext("/mcp",x->{try{auth.set(x.getRequestHeaders().getFirst("Authorization"));String req=new String(x.getRequestBody().readAllBytes());String id=new com.fasterxml.jackson.databind.ObjectMapper().readTree(req).path("id").asText();byte[] b=("{\\\"jsonrpc\\\":\\\"2.0\\\",\\\"id\\\":\\\""+id+"\\\",\\\"result\\\":{\\\"resultType\\\":\\\"complete\\\",\\\"tools\\\":[]}}").getBytes();x.getResponseHeaders().set("content-type","application/json");x.sendResponseHeaders(200,b.length);x.getResponseBody().write(b);}finally{x.close();}});upstream.start();
        try {
            VaultCredentialSettings s=new VaultCredentialSettings(true,URI.create("http://127.0.0.1:"+vault.getAddress().getPort()),"operator-vault-token","tenant-a","secret","contextforge/oauth",Duration.ofSeconds(2),Duration.ofSeconds(2),65536);
            PerUserCredentialProvider provider=new VaultPerUserCredentialProvider(s,HttpClient.newHttpClient());
            UpstreamTargetPolicy policy=new UpstreamTargetPolicy(Set.of("127.0.0.1"),false);
            GatewayOAuthTokenProvider oauth=new GatewayOAuthTokenProvider(HttpClient.newHttpClient(),Duration.ofSeconds(2),65536,0,policy);
            McpUpstreamClient client=new McpUpstreamClient(HttpClient.newHttpClient(),Duration.ofSeconds(2),65536,policy,oauth,
                    icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),icu.funkye.clever.observability.TelemetryTracer.disabled(),provider);
            GatewayRecord g=new GatewayRecord("g","g","http://127.0.0.1:"+upstream.getAddress().getPort()+"/mcp","streamable-http",GatewayCredentialResolver.STATIC_BEARER,null,true,Visibility.PUBLIC,null,"owner",Map.of("Authorization","Bearer static"),List.of(),1,1,0,0,0,0);
            Principal p=new Principal("alice@example.com",CredentialType.API_TOKEN,Set.of("tools.invoke"),Set.of(),false);
            var inbound=new icu.funkye.clever.routing.GatewayRequest("POST","/mcp",null,Map.of("Authorization",List.of("Bearer caller")),new byte[0],new InetSocketAddress("127.0.0.1",1111)).withPrincipal(p);
            client.invoke(g,"tools/list",null,new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode(),inbound);
            assertThat(auth.get()).isEqualTo("Bearer vault-user");
            assertThat(token.get()).isEqualTo("operator-vault-token"); assertThat(namespace.get()).isEqualTo("tenant-a");
            assertThat(rawPath.get()).contains("/v1/secret/data/contextforge/oauth/shared/").endsWith("/alice%40example.com");
        } finally { vault.stop(0); upstream.stop(0); }
    }
}
''')

print('implemented request-scoped Vault KV v2 credential resolution with strict typed egress and static fallback')
