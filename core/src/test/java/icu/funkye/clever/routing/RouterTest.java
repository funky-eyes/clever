package icu.funkye.clever.routing;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RouterTest {
    @Test
    void exactRouteWinsForMatchingMethod() {
        Router router = new Router();
        router.post("/mcp", request -> GatewayResponse.text(200, "ok"));
        assertThat(router.lookup("POST", "/mcp")).isNotNull();
        assertThat(router.lookup("GET", "/mcp")).isNull();
    }

    @Test
    void wildcardCapturesRemainingPathIncludingUriSlashes() {
        Router router = new Router();
        router.get("/roots/{*root_uri}", request -> GatewayResponse.empty(200));
        RouteMatch match = router.lookup("GET", "/roots/file:///safe/a");
        assertThat(match).isNotNull();
        assertThat(match.pathParams()).containsEntry("root_uri", "file:///safe/a");
    }

    @Test
    void metricsDoNotExposeRouteTemplatesOrConcretePaths() throws Exception {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        Router router = new Router(metrics);
        router.get("/gateways/{id}", request -> GatewayResponse.empty(200));
        RouteMatch match = router.lookup("GET", "/gateways/secret-gateway-id");

        match.handler()
                .handle(new GatewayRequest(
                        "GET", "/gateways/secret-gateway-id", "", Map.of(), new byte[0], null, match.pathParams()));

        String exposition = metrics.prometheus();
        assertThat(exposition).contains("clever_http_requests_total{method=\"GET\",status_class=\"2xx\"} 1");
        assertThat(exposition).doesNotContain("/gateways/{id}", "secret-gateway-id");
    }

    @Test
    void prefixRequiresPathSegmentBoundary() {
        Router router = new Router();
        router.getPrefix("/console/", request -> GatewayResponse.empty(200));
        assertThat(router.lookup("GET", "/console/app.js")).isNotNull();
        assertThat(router.lookup("GET", "/console")).isNotNull();
        assertThat(router.lookup("GET", "/consoleevil/app.js")).isNull();
    }
}
