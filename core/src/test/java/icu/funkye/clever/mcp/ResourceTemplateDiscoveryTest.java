package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ResourceTemplateDiscoveryTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void emptyCatalogReturnsStableResourceTemplateListShape() throws Exception {
        McpGatewayHandler handler = new McpGatewayHandler(McpGatewayService.empty(JSON));

        GatewayResponse response = handler.handle(request(principal(Set.of("resources.read"))));

        assertThat(response.status()).isEqualTo(200);
        JsonNode result = JSON.readTree(response.body()).path("result");
        assertThat(result.path("resourceTemplates").isArray()).isTrue();
        assertThat(result.path("resourceTemplates")).isEmpty();
        assertThat(result.path("ttlMs").asInt()).isZero();
        assertThat(result.path("cacheScope").asText()).isEqualTo("private");
    }

    @Test
    void authenticatedCallerWithoutResourceReadIsDenied() throws Exception {
        McpGatewayHandler handler = new McpGatewayHandler(McpGatewayService.empty(JSON));

        GatewayResponse response = handler.handle(request(principal(Set.of())));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32003);
        assertThat(error.path("message").asText()).contains("resources.read");
    }

    private static Principal principal(Set<String> permissions) {
        return new Principal("user-1", CredentialType.API_TOKEN, permissions, Set.of(), false);
    }

    private static GatewayRequest request(Principal principal) throws Exception {
        String method = "resources/templates/list";
        String version = McpGatewayHandler.PROTOCOL_VERSION;
        String body = JSON.writeValueAsString(Map.of(
                "jsonrpc",
                "2.0",
                "id",
                1,
                "method",
                method,
                "params",
                Map.of(
                        "_meta",
                        Map.of(
                                "io.modelcontextprotocol/protocolVersion",
                                version,
                                "io.modelcontextprotocol/clientCapabilities",
                                Map.of()))));
        return new GatewayRequest(
                        "POST",
                        "/mcp",
                        "",
                        Map.of(
                                "content-type", List.of("application/json; charset=utf-8"),
                                "accept", List.of("application/json, text/event-stream"),
                                "mcp-protocol-version", List.of(version),
                                "mcp-method", List.of(method)),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
    }
}
