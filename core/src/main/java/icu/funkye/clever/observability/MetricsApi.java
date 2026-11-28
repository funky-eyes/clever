package icu.funkye.clever.observability;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Prometheus endpoint with optional network-scoped scraping. */
public final class MetricsApi {
    private final AuthService auth;
    private final PlatformRuntimeMetrics platform;
    private final OAuthRuntimeMetrics oauth;
    private final MetricsAccessPolicy accessPolicy;

    public MetricsApi(AuthService auth, PlatformRuntimeMetrics platform, OAuthRuntimeMetrics oauth) {
        this(
                auth,
                platform,
                oauth,
                "true".equalsIgnoreCase(RuntimeSettings.getenv("CLEVER_METRICS_INTERNAL_SCRAPES_ENABLED")));
    }

    MetricsApi(AuthService auth, PlatformRuntimeMetrics platform, OAuthRuntimeMetrics oauth, boolean internalScrapes) {
        this.auth = internalScrapes ? auth : Objects.requireNonNull(auth, "auth");
        this.platform = Objects.requireNonNull(platform, "platform");
        this.oauth = Objects.requireNonNull(oauth, "oauth");
        this.accessPolicy = internalScrapes ? new MetricsAccessPolicy() : null;
    }

    public void register(Router router) {
        router.get(
                "/metrics",
                accessPolicy == null
                        ? ApiSecurity.permission(auth, "admin.overview", request -> metricsResponse())
                        : this::handleMetrics);
    }

    private GatewayResponse handleMetrics(GatewayRequest request) {
        return switch (accessPolicy.check(request)) {
            case FORBIDDEN -> GatewayResponse.empty(403);
            case RATE_LIMITED -> GatewayResponse.empty(429).withHeaders(java.util.Map.of("retry-after", "1"));
            case ALLOWED -> metricsResponse();
        };
    }

    private GatewayResponse metricsResponse() {
        return GatewayResponse.of(
                200, "text/plain; version=0.0.4; charset=utf-8", exposition().getBytes(StandardCharsets.UTF_8));
    }

    String exposition() {
        StringBuilder out = new StringBuilder(24 * 1024);
        out.append(platform.prometheus());
        out.append(oauth.prometheus());
        return out.toString();
    }
}
