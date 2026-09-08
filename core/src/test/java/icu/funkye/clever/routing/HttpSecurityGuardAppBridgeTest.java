package icu.funkye.clever.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HttpSecurityGuardAppBridgeTest {

    private final HttpSecurityGuard guard = new HttpSecurityGuard(Set.of(), Set.of());

    @Test
    void duplicateSessionHeaderIsRejectedOnCreateAndRpcEndpoints() {
        for (String path : List.of(
                "/appbridge/sessions",
                "/appbridge/sessions/bridge-1/rpc")) {
            GatewayResponse response = guard.validate(request(path, List.of("host-a", "host-b"), List.of()));

            assertThat(response).as(path).isNotNull();
            assertThat(response.status()).as(path).isEqualTo(400);
            assertThat(new String(response.body(), StandardCharsets.UTF_8))
                    .as(path).contains("Mcp-Session-Id");
        }
    }

    @Test
    void singleOrMissingSessionHeaderKeepsExistingAppBridgeRoutingSemantics() {
        assertThat(guard.validate(request("/appbridge/sessions", List.of("host-a"), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/bridge-1/rpc", List.of("host-a"), List.of()))).isNull();

        assertThat(guard.validate(request("/appbridge/sessions", List.of(), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/bridge-1/rpc", List.of(), List.of()))).isNull();
    }

    @Test
    void duplicateSessionHeaderDoesNotChangeNonAppBridgeRoutes() {
        assertThat(guard.validate(request("/mcp", List.of("host-a", "host-b"), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/bridge-1/other", List.of("host-a", "host-b"), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/a/b/rpc", List.of("host-a", "host-b"), List.of()))).isNull();
    }

    @Test
    void duplicateHostValuesAreRejectedBeforeRoutingOnEveryPath() {
        for (String path : List.of("/mcp", "/appbridge/sessions", "/appbridge/sessions/bridge-1/rpc")) {
            GatewayResponse response = guard.validate(request(path, List.of(), List.of("one.example", "two.example")));

            assertThat(response).as(path).isNotNull();
            assertThat(response.status()).as(path).isEqualTo(400);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).as(path).contains("Host");
        }
    }

    @Test
    void singleHostValuePreservesExistingRoutingSemantics() {
        assertThat(guard.validate(request("/mcp", List.of(), List.of("one.example")))).isNull();
    }

    private static GatewayRequest request(String path, List<String> sessionIds, List<String> hosts) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (!sessionIds.isEmpty()) headers.put("Mcp-Session-Id", sessionIds);
        if (!hosts.isEmpty()) headers.put("Host", hosts);
        return new GatewayRequest("POST", path, null, headers, new byte[0], null);
    }
}
