package icu.funkye.clever.observability;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** RBAC-protected Prometheus endpoint for bounded Clever runtime metrics. */
public final class MetricsApi {
    private final AuthService auth;
    private final PlatformRuntimeMetrics platform;
    private final OAuthRuntimeMetrics oauth;

    public MetricsApi(AuthService auth, OAuthRuntimeMetrics oauth) {
        this(auth, PlatformRuntimeMetrics.disabled(), oauth);
    }

    public MetricsApi(AuthService auth, PlatformRuntimeMetrics platform, OAuthRuntimeMetrics oauth) {
        this.auth = auth;
        this.platform = Objects.requireNonNull(platform, "platform");
        this.oauth = Objects.requireNonNull(oauth, "oauth");
    }

    public void register(Router router) {
        // Reuse the existing overview permission rather than silently broadening the RBAC catalog in this pass.
        router.get(
                "/metrics",
                ApiSecurity.permission(
                        auth,
                        "admin.overview",
                        request -> GatewayResponse.of(
                                200,
                                "text/plain; version=0.0.4; charset=utf-8",
                                exposition().getBytes(StandardCharsets.UTF_8))));
    }

    String exposition() {
        StringBuilder out = new StringBuilder(24 * 1024);
        out.append(platform.prometheus());
        out.append(oauth.prometheus());
        return out.toString();
    }
}
