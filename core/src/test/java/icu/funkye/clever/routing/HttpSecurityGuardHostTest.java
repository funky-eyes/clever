package icu.funkye.clever.routing;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class HttpSecurityGuardHostTest {

    private final HttpSecurityGuard guard = new HttpSecurityGuard(Set.of(), Set.of());

    @Test
    void validHostAuthoritiesRemainAcceptedWithoutAnAllowlist() {
        for (String host : List.of("example.test", "example.test:8080", "[::1]", "[::1]:8443", "  example.test  ")) {
            assertThat(guard.validate(request(host), "https")).as(host).isNull();
        }
    }

    @Test
    void malformedHostIsRejectedEvenWhenAllowedHostsIsEmpty() {
        for (String host : List.of(
                "",
                "example.test:",
                "user@example.test",
                "example.test/path",
                "example.test?x=1",
                "example.test#fragment",
                "example.test,evil.test",
                "[::1")) {
            GatewayResponse response = guard.validate(request(host), "https");
            assertThat(response).as(host).isNotNull();
            assertThat(response.status()).as(host).isEqualTo(400);
        }
    }

    @Test
    void realNetworkValidationRequiresHostButTransportFreeValidationDoesNotInventThatRequirement() {
        GatewayRequest request = new GatewayRequest("GET", "/health", null, Map.of(), new byte[0], null);

        GatewayResponse network = guard.validate(request, "http");
        assertThat(network).isNotNull();
        assertThat(network.status()).isEqualTo(400);
        assertThat(network.headers()).containsEntry("content-type", "application/problem+json; charset=utf-8");
        assertThat(new String(network.body(), StandardCharsets.UTF_8))
                .contains("\"type\":\"about:blank\"")
                .contains("\"code\":\"host_required\"")
                .contains("\"detail\":\"Host header required\"");

        assertThat(guard.validate(request)).isNull();
    }

    @Test
    void malformedHostCannotHideBehindWildcardHostPolicy() {
        HttpSecurityGuard wildcard = new HttpSecurityGuard(Set.of(), Set.of("*"));

        GatewayResponse response = wildcard.validate(request("example.test/path"), "https");

        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(400);
    }

    private static GatewayRequest request(String host) {
        return new GatewayRequest("GET", "/health", null, Map.of("Host", List.of(host)), new byte[0], null);
    }
}
