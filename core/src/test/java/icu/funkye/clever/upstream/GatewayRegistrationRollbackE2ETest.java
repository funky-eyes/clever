package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayRegistrationRollbackE2ETest {
    @Test
    void discoveryFailureRollsBackNewGatewayAndItsCredential() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                String request =
                        new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                String id = new tools.jackson.databind.ObjectMapper()
                        .readTree(request)
                        .path("id")
                        .asText();
                // Deliberately incompatible discovery: no supportedVersions.
                byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                                + "\",\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"capabilities\":{}}}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:catalog-rollback;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        hc.setUsername("sa");
        hc.setPassword("");
        hc.setMaximumPoolSize(2);
        try (HikariDataSource ds = new HikariDataSource(hc)) {
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL).migrate();
            JdbcRegistryStore store = new JdbcRegistryStore(
                    ds, SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            HttpClient http = HttpClient.newHttpClient();
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient upstream = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled());
            GatewayRegistryService registry = new GatewayRegistryService(store, upstream);
            GatewayRecord candidate = new GatewayRecord(
                    "rollback-g",
                    "rollback-g",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                    "streamable-http",
                    GatewayCredentialResolver.STATIC_BEARER,
                    null,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "alice",
                    Map.of("Authorization", "Bearer must-disappear"),
                    List.of(),
                    1,
                    1,
                    0,
                    0,
                    0,
                    0);

            assertThatThrownBy(() -> registry.createAndRefresh(candidate))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("supportedVersions");
            assertThat(store.getGateway(candidate.id())).isEmpty();
            try (var c = ds.getConnection();
                    var ps = c.prepareStatement("SELECT COUNT(*) FROM clever_gateway WHERE id=?")) {
                ps.setString(1, candidate.id());
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getInt(1)).isZero();
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
