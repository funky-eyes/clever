package icu.funkye.clever.upstream;

import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;

import java.net.http.HttpClient;
import java.time.Duration;

/** Test-only access to package-private upstream constructors without widening the production API. */
public final class UpstreamTestAccess {
    private UpstreamTestAccess() {}

    public static GatewayOAuthTokenProvider oauthTokenProvider(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy) {
        return new GatewayOAuthTokenProvider(client, requestTimeout, maxResponseBytes, maxRetries, targetPolicy);
    }

    public static McpUpstreamClient mcpClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider) {
        return new McpUpstreamClient(client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider);
    }

    public static McpUpstreamClient mcpClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer) {
        return new McpUpstreamClient(
                client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider, metrics, tracer);
    }

    public static McpUpstreamClient mcpClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            GatewayGovernanceService governance) {
        return new McpUpstreamClient(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                tracer,
                PerUserCredentialProvider.disabled(),
                IdentityPropagationSettings.disabled(),
                IdentityPropagationSigner.disabled(),
                governance);
    }
}
