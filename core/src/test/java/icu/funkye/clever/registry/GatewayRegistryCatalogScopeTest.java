package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayRegistryCatalogScopeTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void callerScopedCatalogMustBeExplicitlyShareable() {
        GatewayRecord callerScoped = gateway("oauth", JSON.createObjectNode().put("grant_type", "authorization_code"));
        ObjectNode privatePage = page("private");
        ObjectNode publicPage = page("public");

        assertThatThrownBy(() ->
                        GatewayRegistryService.requireShareableCatalogResult(callerScoped, "tools/list", privatePage))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("cacheScope=public");

        assertThatCode(() ->
                        GatewayRegistryService.requireShareableCatalogResult(callerScoped, "tools/list", publicPage))
                .doesNotThrowAnyException();
    }

    @Test
    void callerScopedDiscoveryMustBePublicBeforeItCanDriveSharedSnapshotShape() {
        GatewayRecord callerScoped = gateway("oauth", JSON.createObjectNode().put("grant_type", "authorization_code"));

        assertThatThrownBy(() -> GatewayRegistryService.requireShareableCatalogResult(
                        callerScoped, "server/discover", page("private")))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("server/discover")
                .hasMessageContaining("cacheScope=public");

        assertThatCode(() -> GatewayRegistryService.requireShareableCatalogResult(
                        callerScoped, "server/discover", page("public")))
                .doesNotThrowAnyException();
    }

    @Test
    void staticGatewayMayPersistItsSingleAuthorizationContext() {
        GatewayRecord open = gateway("open", null);

        assertThatCode(() -> GatewayRegistryService.requireShareableCatalogResult(open, "tools/list", page("private")))
                .doesNotThrowAnyException();
    }

    private static ObjectNode page(String scope) {
        return JSON.createObjectNode()
                .put("resultType", "complete")
                .put("ttlMs", 0)
                .put("cacheScope", scope);
    }

    private static GatewayRecord gateway(String authType, ObjectNode oauth) {
        return new GatewayRecord(
                "g1",
                "gateway",
                "https://example.test/mcp",
                "STREAMABLEHTTP",
                authType,
                oauth,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
    }
}
