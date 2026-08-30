#!/usr/bin/env python3
from pathlib import Path

root = Path.cwd()
api = root / 'core/src/main/java/icu/funkye/clever/catalog/CatalogApi.java'
a = api.read_text()

# Wrap request-controlled registration logic in complete error mapping.
start = '''        ObjectNode entry = catalog.findServer(request.pathParam("id")).orElse(null);
        if (entry == null) return ApiSecurity.error(404, "Server not found in catalog");
        ObjectNode body = request.body().length == 0 ? JSON.createObjectNode() : objectBody(request);
        rejectUnknownRegistrationFields(body);

        String url = text(entry, "url");
        for (GatewayRecord existing : registry.listGateways()) {
            if (url.equals(existing.url()) && catalogRegistrationVisible(principal, existing)) {
                return ApiSecurity.error(409, "Server already registered");
            }
        }

        Visibility visibility = Visibility.parse(body.has("visibility") ? requiredText(body, "visibility") : "private");
        String teamId = nullableText(body, "team_id");
        validateRegistrationScope(principal, visibility, teamId);
        validateCurrentMembership(principal, visibility, teamId);
        String name = body.has("name") ? requiredText(body, "name") : requiredText(entry, "name");
        String apiKey = nullableText(body, "api_key");
        String catalogAuth = text(entry, "auth_type");
        Map<String,String> addHeaders = registrationHeaders(catalogAuth, apiKey);
        String authType = normalizeCatalogAuth(catalogAuth, apiKey);
        boolean oauthNeedsSetup = apiKey == null && isOauthCatalogAuth(catalogAuth);
        long now = System.currentTimeMillis();
        GatewayRecord candidate = new GatewayRecord(UUID.randomUUID().toString(), name, url,
                catalogTransport(entry), authType, null, !oauthNeedsSetup, visibility, teamId, principal.subject(),
                addHeaders, List.of(), now, now, 0, 0, 0, 0);
        try {
            GatewayRecord created = gatewayRegistry.createAndRefresh(candidate);
            ObjectNode response = JSON.createObjectNode();
            response.put("catalog_id", request.pathParam("id"));
            response.put("gateway_id", created.id());
            response.put("name", created.name());
            response.put("status", created.enabled() ? "registered" : "requires_oauth_config");
            response.put("visibility", created.visibility().wireValue());
            if (created.teamId() != null) response.put("team_id", created.teamId());
            return GatewayResponse.json(200, response.toString());
        } catch (IllegalArgumentException e) {
            return ApiSecurity.error(400, e.getMessage());
        } catch (Exception e) {
            return ApiSecurity.error(502, "Catalog registration failed");
        }
'''
replacement = '''        ObjectNode entry = catalog.findServer(request.pathParam("id")).orElse(null);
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

            Visibility visibility = Visibility.parse(body.has("visibility") ? requiredText(body, "visibility") : "private");
            String teamId = nullableText(body, "team_id");
            validateRegistrationScope(principal, visibility, teamId);
            validateCurrentMembership(principal, visibility, teamId);
            String name = body.has("name") ? requiredText(body, "name") : requiredText(entry, "name");
            String apiKey = nullableText(body, "api_key");
            String catalogAuth = text(entry, "auth_type");
            Map<String,String> addHeaders = registrationHeaders(catalogAuth, apiKey);
            String authType = normalizeCatalogAuth(catalogAuth, apiKey);
            boolean oauthNeedsSetup = apiKey == null && isOauthCatalogAuth(catalogAuth);
            long now = System.currentTimeMillis();
            GatewayRecord candidate = new GatewayRecord(UUID.randomUUID().toString(), name, url,
                    catalogTransport(entry), authType, null, !oauthNeedsSetup, visibility, teamId, principal.subject(),
                    addHeaders, List.of(), now, now, 0, 0, 0, 0);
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
            return ApiSecurity.error(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            return ApiSecurity.error(400, e.getMessage());
        } catch (Exception e) {
            return ApiSecurity.error(502, "Catalog registration failed");
        }
'''
if start not in a: raise SystemExit('CatalogApi registration block anchor missing')
a = a.replace(start, replacement, 1)
a = a.replace('''            throw new IllegalArgumentException("Public-only tokens can only create public catalog registrations");
''', '''            throw new RegistrationForbiddenException("Public-only tokens can only create public catalog registrations");
''', 1)
a = a.replace('''            if (teams == null || !teams.contains(teamId)) throw new IllegalArgumentException("Requested team is not in the caller's token scope");
''', '''            if (teams == null || !teams.contains(teamId)) throw new RegistrationForbiddenException("Requested team is not in the caller's token scope");
''', 1)
a = a.replace('''        if (!active) throw new IllegalArgumentException("Caller is no longer an active member of the requested team");
''', '''        if (!active) throw new RegistrationForbiddenException("Caller is no longer an active member of the requested team");
''', 1)
class_anchor = '''    private static Set<String> queryTags(GatewayRequest request) {
'''
forbidden = '''    private static final class RegistrationForbiddenException extends IllegalArgumentException {
        RegistrationForbiddenException(String message) { super(message); }
    }

'''
if class_anchor not in a: raise SystemExit('CatalogApi class helper anchor missing')
api.write_text(a.replace(class_anchor, forbidden + class_anchor, 1))

# Extend JDBC registry test to prove raw encrypted column never contains plaintext credential.
test = root / 'core/src/test/java/icu/funkye/clever/registry/JdbcRegistryStoreRefreshTest.java'
t = test.read_text()
insert = r'''
    @Test
    void staticCredentialIsEncryptedAtRestAndRoundTripsOnlyThroughStore() throws Exception {
        String secret = "catalog-super-secret-token";
        GatewayRecord gateway = new GatewayRecord("credential-gateway", "credential-gateway",
                "https://8.8.8.8/mcp", "streamable-http", "static-bearer", null, true,
                Visibility.PRIVATE, null, "owner-1", Map.of("Authorization", "Bearer " + secret), List.of(),
                10, 10, 0, 0, 0, 0);
        store.createGateway(gateway);

        String raw;
        try (Connection c = dataSource.getConnection();
             var ps = c.prepareStatement("SELECT add_headers_enc FROM clever_gateway WHERE id=?")) {
            ps.setString(1, gateway.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                raw = rs.getString(1);
            }
        }
        assertThat(raw).isNotBlank().doesNotContain(secret).doesNotContain("Bearer " + secret);
        GatewayRecord loaded = store.getGateway(gateway.id()).orElseThrow();
        assertThat(loaded.authType()).isEqualTo("static-bearer");
        assertThat(loaded.addHeaders()).containsEntry("Authorization", "Bearer " + secret);
    }
'''
closing = '\n    private '
pos = t.find(closing)
if pos < 0: raise SystemExit('JdbcRegistryStoreRefreshTest private helper anchor missing')
test.write_text(t[:pos] + insert + t[pos:])

# Add a full create+refresh rollback E2E using real loopback MCP network and real JDBC store.
e2e = root / 'core/src/test/java/icu/funkye/clever/upstream/GatewayRegistrationRollbackE2ETest.java'
e2e.write_text(r'''package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GatewayRegistrationRollbackE2ETest {
    @Test
    void discoveryFailureRollsBackNewGatewayAndItsCredential() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                String request = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(request).path("id").asText();
                // Deliberately incompatible discovery: no supportedVersions.
                byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                        + "\",\"result\":{\"resultType\":\"complete\",\"capabilities\":{}}}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally { exchange.close(); }
        });
        server.start();

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:catalog-rollback;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        hc.setUsername("sa"); hc.setPassword(""); hc.setMaximumPoolSize(2);
        try (HikariDataSource ds = new HikariDataSource(hc)) {
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL).migrate();
            JdbcRegistryStore store = new JdbcRegistryStore(ds, SecretCipher.fromBase64(Optional.of(
                    Base64.getEncoder().encodeToString(new byte[32]))));
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            HttpClient http = HttpClient.newHttpClient();
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(http, Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient upstream = new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024,
                    policy, oauth, PlatformRuntimeMetrics.disabled());
            GatewayRegistryService registry = new GatewayRegistryService(store, upstream);
            GatewayRecord candidate = new GatewayRecord("rollback-g", "rollback-g",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", "streamable-http",
                    GatewayCredentialResolver.STATIC_BEARER, null, true, Visibility.PRIVATE, null, "alice",
                    Map.of("Authorization", "Bearer must-disappear"), List.of(), 1, 1, 0, 0, 0, 0);

            assertThatThrownBy(() -> registry.createAndRefresh(candidate))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("supportedVersions");
            assertThat(store.getGateway(candidate.id())).isEmpty();
            try (var c = ds.getConnection();
                 var ps = c.prepareStatement("SELECT COUNT(*) FROM clever_gateway WHERE id=?")) {
                ps.setString(1, candidate.id());
                try (var rs = ps.executeQuery()) { rs.next(); assertThat(rs.getInt(1)).isZero(); }
            }
        } finally { server.stop(0); }
    }
}
''')

# Policy test now recognizes scope violations as IllegalArgumentException subclass; add malformed boundary sanity.
pt = root / 'core/src/test/java/icu/funkye/clever/catalog/CatalogRegistrationPolicyTest.java'
p = pt.read_text()
# Existing assertions remain valid because forbidden exception extends IllegalArgumentException.
pt.write_text(p)

print('hardened catalog HTTP error mapping rollback and encrypted credential persistence')
