package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthProtectedResourceResolverTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HttpServer server;

    @Test
    void rejectedFencePreventsMetadataAndChallengeRequests() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            json(exchange, 500, "{}");
        });
        server.start();
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        ObjectNode config =
                JSON.createObjectNode().put("grant_type", "authorization_code").put("client_id", "client");
        var rejection = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        assertThatThrownBy(() -> resolver().resolveForAuthorization(gateway(resource, config), config, () -> {
                    throw rejection;
                }))
                .isSameAs(rejection);
        var headers = HttpHeaders.of(
                Map.of("WWW-Authenticate", List.of("Bearer resource_metadata=\"http://localhost:" + port + "/meta\"")),
                (k, v) -> true);
        assertThatThrownBy(() -> resolver().resolveChallenge(gateway(resource, config), headers, () -> {
                    throw rejection;
                }))
                .isSameAs(rejection);
        assertThat(requests).hasValue(0);
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void pathSpecificWellKnownPrecedesRootAndBindsResourceAndIssuer() throws Exception {
        AtomicInteger rootRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/tenant/mcp";
        String issuer = "http://localhost:" + port + "/as";
        server.createContext(
                "/.well-known/oauth-protected-resource/tenant/mcp",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}"));
        server.createContext("/.well-known/oauth-protected-resource", exchange -> {
            rootRequests.incrementAndGet();
            json(exchange, 500, "{}");
        });
        server.start();

        GatewayOAuthProtectedResourceResolver resolver = resolver();
        ObjectNode config = JSON.createObjectNode();
        config.put("grant_type", "authorization_code");
        config.put("client_id", "client");
        config.put("redirect_uri", "http://localhost:" + port + "/callback");

        ObjectNode effective = (ObjectNode) resolver.resolveForAuthorization(gateway(resource, config), config);
        assertThat(effective.path("issuer").asText()).isEqualTo(issuer);
        assertThat(effective.path("resource").asText()).isEqualTo(resource);
        assertThat(effective.path("_clever_prm_resource").asText()).isEqualTo(resource);
        assertThat(rootRequests.get()).isZero();
    }

    @Test
    void fallsBackToRootWellKnownWhenPathSpecificEndpointIsUnavailable() throws Exception {
        AtomicInteger pathRequests = new AtomicInteger();
        AtomicInteger rootRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        String issuer = "http://localhost:" + port;
        server.createContext("/.well-known/oauth-protected-resource/mcp", exchange -> {
            pathRequests.incrementAndGet();
            json(exchange, 404, "{}");
        });
        server.createContext("/.well-known/oauth-protected-resource", exchange -> {
            rootRequests.incrementAndGet();
            json(exchange, 200, "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}");
        });
        server.start();

        ObjectNode config = JSON.createObjectNode();
        config.put("grant_type", "authorization_code");
        config.put("client_id", "client");
        ObjectNode effective = (ObjectNode) resolver().resolveForAuthorization(gateway(resource, config), config);

        assertThat(effective.path("issuer").asText()).isEqualTo(issuer);
        assertThat(pathRequests.get()).isEqualTo(1);
        assertThat(rootRequests.get()).isEqualTo(1);
    }

    @Test
    void rejectsResourceIdentityMismatchAndAmbiguousAuthorizationServers() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        server.createContext(
                "/.well-known/oauth-protected-resource/mcp",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"http://localhost:" + port
                                + "/other\",\"authorization_servers\":[\"https://a.example\"]}"));
        server.createContext(
                "/.well-known/oauth-protected-resource",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource
                                + "\",\"authorization_servers\":[\"https://a.example\",\"https://b.example\"]}"));
        server.start();

        ObjectNode config = JSON.createObjectNode();
        config.put("grant_type", "authorization_code");
        config.put("client_id", "client");
        assertThatThrownBy(() -> resolver().resolveForAuthorization(gateway(resource, config), config))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("multiple authorization servers");
    }

    @Test
    void parsesQuotedResourceMetadataChallengeAndForcesExactResourceValidation() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        String issuer = "http://localhost:" + port + "/issuer";
        String metadata = "http://localhost:" + port + "/metadata";
        server.createContext(
                "/metadata",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}"));
        server.start();

        HttpHeaders headers = HttpHeaders.of(
                Map.of(
                        "WWW-Authenticate",
                        List.of("Bearer error=\"invalid_token\", resource_metadata=\"" + metadata + "\"")),
                (a, b) -> true);
        GatewayOAuthProtectedResourceResolver.ResolvedChallenge challenge = resolver()
                .resolveChallenge(gateway(resource, JSON.createObjectNode()), headers)
                .orElseThrow();
        assertThat(challenge.issuer()).isEqualTo(issuer);
        assertThat(challenge.metadata().resource()).isEqualTo(resource);
        assertThat(challenge.metadata().challengeSelected()).isTrue();
    }

    @Test
    void preservesExplicitIssuerAndLegacyExplicitEndpointsWithoutNetworkDiscovery() throws Exception {
        ObjectNode explicitIssuer = JSON.createObjectNode();
        explicitIssuer.put("grant_type", "authorization_code");
        explicitIssuer.put("issuer", "https://issuer.example");
        assertThat(resolver()
                        .resolveForAuthorization(gateway("http://localhost:1/mcp", explicitIssuer), explicitIssuer)
                        .path("issuer")
                        .asText())
                .isEqualTo("https://issuer.example");

        ObjectNode legacy = JSON.createObjectNode();
        legacy.put("grant_type", "authorization_code");
        legacy.put("authorization_url", "https://issuer.example/authorize");
        legacy.put("token_url", "https://issuer.example/token");
        assertThat(resolver()
                        .resolveForAuthorization(gateway("http://localhost:1/mcp", legacy), legacy)
                        .has("issuer"))
                .isFalse();
    }

    @Test
    void constructsRfc9728PathInsertionBeforeResourcePath() throws Exception {
        List<URI> values = GatewayOAuthProtectedResourceResolver.wellKnownUris(
                URI.create("https://mcp.example.com/tenant/mcp?region=ap"));
        assertThat(values)
                .containsExactly(
                        URI.create("https://mcp.example.com/.well-known/oauth-protected-resource/tenant/mcp?region=ap"),
                        URI.create("https://mcp.example.com/.well-known/oauth-protected-resource"));
    }

    @Test
    void wellKnownConstructionPreservesExistingPercentEncoding() throws Exception {
        List<URI> values = GatewayOAuthProtectedResourceResolver.wellKnownUris(
                URI.create("https://mcp.example.com/tenant%2Fmcp?next=a%2Fb"));
        assertThat(values)
                .containsExactly(
                        URI.create(
                                "https://mcp.example.com/.well-known/oauth-protected-resource/tenant%2Fmcp?next=a%2Fb"),
                        URI.create("https://mcp.example.com/.well-known/oauth-protected-resource"));
        assertThat(GatewayOAuthClientResolver.canonicalIssuer("HTTPS://Issuer.Example:443/tenant%2Fas"))
                .isEqualTo("https://issuer.example/tenant%2Fas");
    }

    private static GatewayOAuthProtectedResourceResolver resolver() {
        return new GatewayOAuthProtectedResourceResolver(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                Duration.ofSeconds(2),
                1024 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                true,
                Duration.ofSeconds(60));
    }

    private static GatewayRecord gateway(String url, ObjectNode oauth) {
        return new GatewayRecord(
                "g1",
                "gateway",
                url,
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Map.of(),
                List.of(),
                1L,
                1L,
                1L,
                0,
                0,
                0);
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
