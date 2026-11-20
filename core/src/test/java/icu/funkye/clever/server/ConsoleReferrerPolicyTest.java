package icu.funkye.clever.server;

import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class ConsoleReferrerPolicyTest {
    @Test
    void resetRouteFallbackSetsReferrerPolicyBeforeBuiltSubresources() {
        // Test-only token; this exercises the same static fallback as the reset link.
        var response = GatewayResponse.classpathAsset(
                "/console/reset-password/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "/static/");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.headers()).containsEntry("content-type", "text/html; charset=utf-8");
        String html = new String(response.body(), StandardCharsets.UTF_8);
        var referrer = Pattern.compile(
                        "<meta\\s+name=[\"']referrer[\"']\\s+content=[\"']no-referrer[\"']\\s*/?>",
                        Pattern.CASE_INSENSITIVE)
                .matcher(html);
        assertThat(referrer.find()).isTrue();
        int policyPosition = referrer.start();
        assertThat(policyPosition).isGreaterThan(html.indexOf("<head>"));
        assertThat(policyPosition).isLessThan(html.indexOf("</head>"));
        var resources = Pattern.compile("<(?:script|link)\\b[^>]*(?:src|href)\\s*=", Pattern.CASE_INSENSITIVE)
                .matcher(html);
        assertThat(resources.find())
                .as("the built console loads external resources")
                .isTrue();
        assertThat(policyPosition).isLessThan(resources.start());
    }
}
