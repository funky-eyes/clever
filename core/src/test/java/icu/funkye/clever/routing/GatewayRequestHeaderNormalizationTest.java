package icu.funkye.clever.routing;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayRequestHeaderNormalizationTest {

    @Test
    void caseVariantsAreMergedWithoutDroppingOrReorderingValues() {
        Map<String, List<String>> wire = new LinkedHashMap<>();
        wire.put("Mcp-Param-Tenant", List.of("first", "second"));
        wire.put("mcp-param-tenant", List.of("third"));
        wire.put("X-Trace", List.of("trace"));
        GatewayRequest request = new GatewayRequest("POST", "/mcp", null, wire, new byte[0], null);

        assertThat(request.headerValues("MCP-PARAM-TENANT")).containsExactly("first", "second", "third");
        assertThat(request.headers()).containsOnlyKeys("mcp-param-tenant", "x-trace");
        assertThat(request.header("x-trace")).isEqualTo("trace");
        assertThatThrownBy(() -> request.headers().put("new", List.of("unsafe")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.headerValues("mcp-param-tenant").add("unsafe"))
                .isInstanceOf(UnsupportedOperationException.class);

        GatewayRequest copy = request.withHeaders(request.headers());
        assertThat(copy.headerValues("mcp-param-tenant")).containsExactly("first", "second", "third");
    }

    @Test
    void multipleCaseCollisionsKeepAllValuesDetachedFromTheCaller() {
        var input = new java.util.ArrayList<>(List.of("a"));
        Map<String, List<String>> wire = new LinkedHashMap<>();
        wire.put("Host", input);
        wire.put("host", List.of("b"));
        wire.put("HOST", List.of("c", "d"));
        var request = new GatewayRequest("POST", "/mcp", null, wire, new byte[0], null);
        input.clear();
        wire.clear();
        assertThat(request.headerValues("host")).containsExactly("a", "b", "c", "d");
        assertThat(request.transportHosts()).containsExactly("a", "b", "c", "d");
        assertThatThrownBy(() -> request.headerValues("host").clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void headerTransformsRetainTheTransportHostAndOriginalPath() {
        var request = new GatewayRequest(
                "POST",
                "/mount/resource",
                null,
                Map.of("Host", List.of("client.example")),
                new byte[0],
                null,
                Map.of(),
                null,
                RequestAbortSignal.NONE,
                "/mount/%72esource");
        var transformed = request.withHeaders(Map.of("host", List.of("other.example")));
        assertThat(transformed.header("host")).isEqualTo("other.example");
        assertThat(transformed.transportHosts()).containsExactly("client.example");
        assertThat(transformed.rawPath()).isEqualTo("/mount/%72esource");
    }

    @Test
    void mixedCaseSingletonSecurityHeadersAreRejectedInsteadOfLastWins() {
        HttpSecurityGuard guard = new HttpSecurityGuard(Set.of(), Set.of());
        for (String original : List.of("Host", "Authorization", "Origin", "Clever-Workload-Authorization")) {
            String normalized = original.toLowerCase(Locale.ROOT);
            Map<String, List<String>> input = new LinkedHashMap<>();
            input.put(original, List.of("first"));
            input.put(normalized, List.of("second"));
            GatewayRequest request = new GatewayRequest("GET", "/health", null, input, new byte[0], null);

            assertThat(request.headerValues(normalized)).as(original).hasSize(2);
            GatewayResponse rejected = guard.validate(request);
            assertThat(rejected).as(original).isNotNull();
            assertThat(rejected.status()).as(original).isEqualTo(400);
        }
    }
}
