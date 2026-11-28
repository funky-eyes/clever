package icu.funkye.clever.observability;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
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
    void defaultMetricsRouteRequiresAuthenticationFromPrivatePeer() throws Exception {
        Router router = new Router();
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                null,
                null,
                null,
                new SessionTokenService(new JdbcSessionTokenStore(new org.h2.jdbcx.JdbcDataSource())));
        new MetricsApi(auth, new PlatformRuntimeMetrics(), new OAuthRuntimeMetrics(), false).register(router);
        assertThat(dispatch(router, request("10.2.0.5")).status()).isEqualTo(401);
    }

    @Test
    void metricsRouteAllowsInternalScrapesWithoutAdminAuthenticationAndLimitsToOnePerSecond() throws Exception {
        Router router = new Router();
        new MetricsApi(null, new PlatformRuntimeMetrics(), new OAuthRuntimeMetrics(), true).register(router);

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
        new MetricsApi(null, new PlatformRuntimeMetrics(), new OAuthRuntimeMetrics(), true).register(router);

        assertThat(dispatch(router, request("203.0.113.12")).status()).isEqualTo(403);
    }

    private static GatewayResponse dispatch(Router router, GatewayRequest request) throws Exception {
        return router.lookup("GET", "/metrics").handler().handle(request);
    }

    private static GatewayRequest request(String peerIp) {
        return new GatewayRequest("GET", "/metrics", "", Map.of(), new byte[0], new InetSocketAddress(peerIp, 12345));
    }
}
