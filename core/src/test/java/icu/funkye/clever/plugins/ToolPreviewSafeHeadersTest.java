package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.routing.GatewayRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolPreviewSafeHeadersTest {
    @Test
    void forwardsOnlyShortSingleValuedMetadataNotCredentials() {
        GatewayRequest request = request(Map.of(
                "Authorization", List.of("Bearer secret"),
                "Cookie", List.of("session=secret"),
                "X-Api-Key", List.of("secret"),
                "X-Upstream-Authorization", List.of("secret"),
                "X-Custom-Tenant", List.of("tenant-a"),
                "X-Request-Id", List.of("request-123"),
                "X-Trace-Secret", List.of("hidden"),
                "traceparent", List.of("00-0123456789abcdef0123456789abcdef-0123456789abcdef-01")));
        Map<String, String> safe = ToolPreviewSafeHeaders.fromRequest(request);
        assertThat(safe).hasSize(3)
                .containsEntry("x-custom-tenant", "tenant-a")
                .containsEntry("x-request-id", "request-123")
                .containsEntry("traceparent",
                        "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01");
        assertThat(safe).doesNotContainKeys("authorization", "cookie", "x-api-key", "x-trace-secret");
    }

    @Test
    void refusesCaseInsensitiveDuplicatesAndDangerousValues() {
        GatewayRequest request = request(Map.of(
                "X-Request-Id", List.of("one"),
                "x-request-id", List.of("two"),
                "X-Correlation-Id", List.of("Bearer secret"),
                "X-Custom-Tenant", List.of("tenant-a\r\ninjected: true"),
                "traceparent", List.of("00-00000000000000000000000000000000-0123456789abcdef-01")));
        assertThat(ToolPreviewSafeHeaders.fromRequest(request)).isEmpty();
    }

    @Test
    void internalCallsAlsoEnforceAllowlistAndLengthCaps() {
        Map<String, String> safe = ToolPreviewSafeHeaders.sanitize(Map.of(
                "authorization", "Bearer secret",
                "x-request-id", "safe-123",
                "x-custom-tenant", "x".repeat(200),
                "traceparent", "invalid",
                "x-context-forge-gateway-id", "private"));
        assertThat(safe).containsOnlyKeys("x-request-id")
                .containsEntry("x-request-id", "safe-123");
        assertThat(ToolPreviewSafeHeaders.sanitize(null)).isEmpty();
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/tools/preview/name", null, headers, new byte[0], null);
    }
}
