package icu.funkye.clever.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HttpSecurityGuardAppBridgeTest {

    private final HttpSecurityGuard guard = new HttpSecurityGuard(Set.of(), Set.of());

    @Test
    void duplicateSessionHeaderIsRejectedOnCreateAndRpcEndpoints() {
        for (String path : List.of(
                "/appbridge/sessions",
                "/appbridge/sessions/bridge-1/rpc")) {
            GatewayResponse response = guard.validate(request(path, List.of("host-a", "host-b"), List.of()));

            assertThat(response).as(path).isNotNull();
            assertThat(response.status()).as(path).isEqualTo(400);
            assertThat(new String(response.body(), StandardCharsets.UTF_8))
                    .as(path).contains("Mcp-Session-Id");
        }
    }

    @Test
    void singleOrMissingSessionHeaderKeepsExistingAppBridgeRoutingSemantics() {
        assertThat(guard.validate(request("/appbridge/sessions", List.of("host-a"), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/bridge-1/rpc", List.of("host-a"), List.of()))).isNull();

        assertThat(guard.validate(request("/appbridge/sessions", List.of(), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/bridge-1/rpc", List.of(), List.of()))).isNull();
    }

    @Test
    void duplicateSessionHeaderDoesNotChangeNonAppBridgeRoutes() {
        assertThat(guard.validate(request("/mcp", List.of("host-a", "host-b"), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/bridge-1/other", List.of("host-a", "host-b"), List.of()))).isNull();
        assertThat(guard.validate(request("/appbridge/sessions/a/b/rpc", List.of("host-a", "host-b"), List.of()))).isNull();
    }

    @Test
    void duplicateHostValuesAreRejectedBeforeRoutingOnEveryPath() {
        for (String path : List.of("/mcp", "/appbridge/sessions", "/appbridge/sessions/bridge-1/rpc")) {
            GatewayResponse response = guard.validate(request(path, List.of(), List.of("one.example", "two.example")));

            assertThat(response).as(path).isNotNull();
            assertThat(response.status()).as(path).isEqualTo(400);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).as(path).contains("Host");
        }
    }

    @Test
    void malformedHostCannotBypassExactOrWildcardHostPolicy() {
        for (Set<String> allowed : List.of(Set.of("one.example"), Set.of("*"))) {
            HttpSecurityGuard hostPolicy = new HttpSecurityGuard(Set.of(), allowed);
            for (String host : List.of(
                    "one.example?tenant=a",
                    "one.example#fragment",
                    "one.example:",
                    "one.example:65536",
                    "[2001:db8::1]:",
                    "[2001:db8::1]:65536")) {
                GatewayResponse response = hostPolicy.validate(rawRequest("/appbridge/sessions",
                        Map.of("Host", List.of(host))));

                assertThat(response).as(allowed + " host=" + host).isNotNull();
                assertThat(response.status()).as(allowed + " host=" + host).isEqualTo(421);
            }
        }
    }

    @Test
    void duplicateAuthenticationHeadersAreRejectedBeforeAuthentication() {
        assertDuplicateRejected("Authorization", List.of("Bearer first", "Bearer second"));
        assertDuplicateRejected("Clever-Workload-Authorization", List.of("Bearer workload-a", "Bearer workload-b"));
    }

    @Test
    void duplicateOriginIsRejectedEvenWhenOriginPolicyAllowsEverything() {
        HttpSecurityGuard permissiveOrigin = new HttpSecurityGuard(Set.of("*"), Set.of());
        GatewayResponse response = permissiveOrigin.validate(rawRequest("/mcp",
                Map.of("Origin", List.of("https://one.example", "https://two.example"))));

        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(400);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).contains("Origin");
    }

    @Test
    void opaqueOriginCannotBeAuthorizedByWildcardOrExplicitAllowlistEntry() {
        for (Set<String> allowed : List.of(Set.of("*"), Set.of("null"), Set.of("*", "null"))) {
            HttpSecurityGuard originPolicy = new HttpSecurityGuard(allowed, Set.of());
            for (String origin : List.of("null", " null", "null ", "\tnull\t")) {
                GatewayResponse response = originPolicy.validate(rawRequest("/appbridge/sessions",
                        Map.of("Origin", List.of(origin))));

                assertThat(response).as(allowed + " origin=" + origin).isNotNull();
                assertThat(response.status()).as(allowed + " origin=" + origin).isEqualTo(403);
                assertThat(new String(response.body(), StandardCharsets.UTF_8))
                        .as(allowed + " origin=" + origin).contains("origin not allowed");
            }
        }
    }

    @Test
    void wildcardStillRejectsMalformedOrSemanticMultiOriginValues() {
        HttpSecurityGuard permissiveOrigin = new HttpSecurityGuard(Set.of("*"), Set.of());
        for (String origin : List.of(
                "https://one.example https://two.example",
                "https://one.example/path",
                "https://one.example?tenant=a",
                "https://one.example#fragment",
                "https://user@one.example",
                "https://one.example:",
                "https://[2001:db8::1]:")) {
            GatewayResponse response = permissiveOrigin.validate(rawRequest("/appbridge/sessions",
                    Map.of("Origin", List.of(origin))));

            assertThat(response).as(origin).isNotNull();
            assertThat(response.status()).as(origin).isEqualTo(400);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).as(origin).contains("invalid Origin");
        }
    }

    @Test
    void explicitAllowlistCanStillAuthorizeAValidCustomTupleScheme() {
        String origin = "vscode-webview://view-host";
        HttpSecurityGuard customOrigin = new HttpSecurityGuard(Set.of(origin), Set.of());

        assertThat(customOrigin.validate(rawRequest("/appbridge/sessions",
                Map.of("Origin", List.of(origin))))).isNull();
    }

    @Test
    void singletonSecurityHeadersPreserveExistingRoutingSemantics() {
        assertThat(guard.validate(request("/mcp", List.of(), List.of("one.example")))).isNull();
        assertThat(guard.validate(rawRequest("/mcp",
                Map.of("Authorization", List.of("Bearer one"))))).isNull();
        assertThat(guard.validate(rawRequest("/mcp",
                Map.of("Clever-Workload-Authorization", List.of("Bearer workload"))))).isNull();
        HttpSecurityGuard permissiveOrigin = new HttpSecurityGuard(Set.of("*"), Set.of());
        assertThat(permissiveOrigin.validate(rawRequest("/mcp",
                Map.of("Origin", List.of("https://one.example"))))).isNull();
    }

    private void assertDuplicateRejected(String header, List<String> values) {
        GatewayResponse response = guard.validate(rawRequest("/mcp", Map.of(header, values)));
        assertThat(response).as(header).isNotNull();
        assertThat(response.status()).as(header).isEqualTo(400);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).as(header).contains(header);
    }

    private static GatewayRequest request(String path, List<String> sessionIds, List<String> hosts) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (!sessionIds.isEmpty()) headers.put("Mcp-Session-Id", sessionIds);
        if (!hosts.isEmpty()) headers.put("Host", hosts);
        return rawRequest(path, headers);
    }

    private static GatewayRequest rawRequest(String path, Map<String, List<String>> headers) {
        return new GatewayRequest("POST", path, null, headers, new byte[0], null);
    }
}
