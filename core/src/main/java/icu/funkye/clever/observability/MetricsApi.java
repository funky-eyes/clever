package icu.funkye.clever.observability;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Internal Prometheus endpoint for bounded Clever runtime metrics. */
public final class MetricsApi {
    private final PlatformRuntimeMetrics platform;
    private final OAuthRuntimeMetrics oauth;
    private final MetricsAccessPolicy accessPolicy;

    public MetricsApi(OAuthRuntimeMetrics oauth) {
        this(PlatformRuntimeMetrics.disabled(), oauth);
    }

    public MetricsApi(PlatformRuntimeMetrics platform, OAuthRuntimeMetrics oauth) {
        this.platform = Objects.requireNonNull(platform, "platform");
        this.oauth = Objects.requireNonNull(oauth, "oauth");
        this.accessPolicy = new MetricsAccessPolicy();
    }

    public void register(Router router) {
        router.get("/metrics", this::handleMetrics);
    }

    private GatewayResponse handleMetrics(GatewayRequest request) {
        return switch (accessPolicy.check(request)) {
            case FORBIDDEN -> GatewayResponse.empty(403);
            case RATE_LIMITED -> GatewayResponse.empty(429).withHeaders(java.util.Map.of("retry-after", "1"));
            case ALLOWED ->
                GatewayResponse.of(
                        200,
                        "text/plain; version=0.0.4; charset=utf-8",
                        exposition().getBytes(StandardCharsets.UTF_8));
        };
    }

    String exposition() {
        StringBuilder out = new StringBuilder(24 * 1024);
        out.append(platform.prometheus());
        out.append(oauth.prometheus());
        return out.toString();
    }
}
