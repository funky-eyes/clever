package icu.funkye.clever.routing;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class HttpSecurityGuardOriginSchemeTest {

    private final HttpSecurityGuard guard = new HttpSecurityGuard(Set.of(), Set.of());

    @Test
    void implicitSameOriginRequiresTheRequestSchemeToMatch() {
        GatewayRequest httpsOrigin = request("same.example", "https://same.example");
        assertThat(guard.validate(httpsOrigin, "https")).isNull();
        assertForbidden(guard.validate(httpsOrigin, "http"));

        GatewayRequest httpOrigin = request("same.example", "http://same.example");
        assertThat(guard.validate(httpOrigin, "http")).isNull();
        assertForbidden(guard.validate(httpOrigin, "https"));
    }

    @Test
    void implicitSameOriginUsesTheDefaultPortOfTheEffectiveScheme() {
        assertThat(guard.validate(request("same.example", "https://same.example:443"), "https"))
                .isNull();
        assertThat(guard.validate(request("same.example:443", "https://same.example"), "https"))
                .isNull();
        assertThat(guard.validate(request("same.example:8443", "https://same.example:8443"), "https"))
                .isNull();

        assertForbidden(guard.validate(request("same.example", "https://same.example:8443"), "https"));
        assertForbidden(guard.validate(request("same.example:8443", "https://same.example"), "https"));
    }

    @Test
    void unknownRequestSchemeCannotGrantImplicitSameOriginAccess() {
        GatewayRequest request = request("same.example", "https://same.example");
        assertForbidden(guard.validate(request));
        assertForbidden(guard.validate(request, null));
        assertForbidden(guard.validate(request, "ftp"));
    }

    @Test
    void explicitOriginPolicyStillSupportsTlsTerminatingProxyDeployments() {
        GatewayRequest request = request("same.example", "https://same.example");
        HttpSecurityGuard explicit = new HttpSecurityGuard(Set.of("https://same.example"), Set.of());
        HttpSecurityGuard wildcard = new HttpSecurityGuard(Set.of("*"), Set.of());

        // The backend transport may be cleartext after trusted TLS termination. Explicit policy remains authoritative;
        // only the implicit same-origin shortcut is bound to the effective request scheme.
        assertThat(explicit.validate(request, "http")).isNull();
        assertThat(wildcard.validate(request, "http")).isNull();
    }

    private static GatewayRequest request(String host, String origin) {
        return new GatewayRequest(
                "POST", "/mcp", null, Map.of("Host", List.of(host), "Origin", List.of(origin)), new byte[0], null);
    }

    private static void assertForbidden(GatewayResponse response) {
        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(403);
    }
}
