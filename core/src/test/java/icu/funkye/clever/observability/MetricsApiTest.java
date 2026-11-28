package icu.funkye.clever.observability;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsApiTest {
    @Test
    void metricsRouteAllowsInternalScrapesWithoutAdminAuthenticationAndLimitsToOnePerSecond() throws Exception {
        Router router = new Router();
        new MetricsApi(new PlatformRuntimeMetrics(), new OAuthRuntimeMetrics()).register(router);

        GatewayResponse first = dispatch(router, request("10.2.0.5"));
        GatewayResponse second = dispatch(router, request("10.2.0.5"));

        assertThat(first.status()).isEqualTo(200);
        assertThat(new String(first.body(), StandardCharsets.UTF_8))
                .contains("clever_jvm_nonheap_used_bytes", "clever_jvm_buffer_pool_used_bytes")
                .contains("clever_jvm_gc_collections_total");
        assertThat(second.status()).isEqualTo(429);
        assertThat(second.headers()).containsEntry("retry-after", "1");
    }

    @Test
    void metricsRouteRejectsExternalClientAddress() throws Exception {
        Router router = new Router();
        new MetricsApi(new PlatformRuntimeMetrics(), new OAuthRuntimeMetrics()).register(router);

        assertThat(dispatch(router, request("203.0.113.12")).status()).isEqualTo(403);
    }

    private static GatewayResponse dispatch(Router router, GatewayRequest request) throws Exception {
        return router.lookup("GET", "/metrics").handler().handle(request);
    }

    private static GatewayRequest request(String peerIp) {
        return new GatewayRequest("GET", "/metrics", "", Map.of(), new byte[0], new InetSocketAddress(peerIp, 12345));
    }
}
