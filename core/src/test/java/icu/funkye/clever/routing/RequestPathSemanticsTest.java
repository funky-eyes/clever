package icu.funkye.clever.routing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RequestPathSemanticsTest {

    @Test
    void normalizationMatchesRouterSingleTrailingSlashSemantics() {
        assertThat(RequestPathSemantics.normalizeForRouting(null)).isEqualTo("/");
        assertThat(RequestPathSemantics.normalizeForRouting("")).isEqualTo("/");
        assertThat(RequestPathSemantics.normalizeForRouting("   ")).isEqualTo("/");
        assertThat(RequestPathSemantics.normalizeForRouting("/")).isEqualTo("/");
        assertThat(RequestPathSemantics.normalizeForRouting("/mcp")).isEqualTo("/mcp");
        assertThat(RequestPathSemantics.normalizeForRouting("/mcp/")).isEqualTo("/mcp");
        assertThat(RequestPathSemantics.normalizeForRouting("/servers/server-1/mcp/"))
                .isEqualTo("/servers/server-1/mcp");
    }

    @Test
    void exactRouterRoutesAcceptSingleTrailingSlashForMcpEndpoints() {
        Router router = new Router();
        router.post("/mcp", request -> GatewayResponse.text(200, "ok"));
        router.post("/servers/{id}/mcp", request -> GatewayResponse.text(200, "ok"));

        assertThat(router.lookup("POST", "/mcp/")).isNotNull();
        RouteMatch server = router.lookup("POST", "/servers/server-1/mcp/");
        assertThat(server).isNotNull();
        assertThat(server.pathParams()).containsEntry("id", "server-1");
    }

    @Test
    void normalizationDoesNotBroadenRoutingByCanonicalizingOtherPathForms() {
        assertThat(RequestPathSemantics.normalizeForRouting("/mcp//")).isEqualTo("/mcp/");
        assertThat(RequestPathSemantics.normalizeForRouting("/servers//server-1/mcp"))
                .isEqualTo("/servers//server-1/mcp");
        assertThat(RequestPathSemantics.normalizeForRouting("/mcp/../mcp"))
                .isEqualTo("/mcp/../mcp");
        assertThat(RequestPathSemantics.normalizeForRouting("/mcp%2F"))
                .isEqualTo("/mcp%2F");
    }
}
