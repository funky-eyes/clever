package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OidcEndpointPolicyTest {
    @Test
    void sameIssuerHostIsTrustedByDefault() {
        assertThat(OidcEndpointPolicy.trustedDiscoveredJwksHost(
                        URI.create("https://idp.example.com/tenant"),
                        URI.create("https://idp.example.com/keys"),
                        Set.of()))
                .isTrue();
    }

    @Test
    void discoveredCrossHostIsDeniedByDefault() {
        assertThat(OidcEndpointPolicy.trustedDiscoveredJwksHost(
                        URI.create("https://idp.example.com/tenant"),
                        URI.create("https://keys.example.net/jwks"),
                        Set.of()))
                .isFalse();
    }

    @Test
    void exactAllowlistedCrossHostIsTrusted() {
        Set<String> hosts = OidcEndpointPolicy.normalizeAllowedHosts(Set.of("KEYS.Example.Net."));
        assertThat(OidcEndpointPolicy.trustedDiscoveredJwksHost(
                        URI.create("https://idp.example.com/tenant"),
                        URI.create("https://keys.example.net/jwks"),
                        hosts))
                .isTrue();
    }

    @Test
    void allowlistRejectsUrlsAndPaths() {
        assertThatThrownBy(() -> OidcEndpointPolicy.normalizeAllowedHosts(Set.of("https://keys.example.net")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OidcEndpointPolicy.normalizeAllowedHosts(Set.of("keys.example.net/path")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
