package icu.funkye.clever.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

class RegistryMcpResourceCacheScopeTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void callerTransformedPublicResourceIsDowngradedToPrivate() {
        ObjectNode publicResult = JSON.createObjectNode();
        publicResult.put("resultType", "complete");
        publicResult.put("cacheScope", "public");
        publicResult.put("ttlMs", 60_000);
        publicResult.putArray("contents").addObject().put("uri", "demo://one").put("text", "caller-specific");

        var safe = RegistryMcpGatewayService.privateCacheIfTransformed(publicResult, true);

        assertThat(safe.path("cacheScope").asText()).isEqualTo("private");
        assertThat(publicResult.path("cacheScope").asText()).isEqualTo("public");
    }

    @Test
    void untouchedPublicResourceMayRemainPublic() {
        ObjectNode publicResult = JSON.createObjectNode()
                .put("resultType", "complete")
                .put("cacheScope", "public")
                .put("ttlMs", 60_000);

        var same = RegistryMcpGatewayService.privateCacheIfTransformed(publicResult, false);

        assertThat(same).isSameAs(publicResult);
        assertThat(same.path("cacheScope").asText()).isEqualTo("public");
    }

    @Test
    void inputRequiredResultIsNotGivenCacheSemantics() {
        ObjectNode pending =
                JSON.createObjectNode().put("resultType", "input_required").put("cacheScope", "public");

        var same = RegistryMcpGatewayService.privateCacheIfTransformed(pending, true);

        assertThat(same).isSameAs(pending);
    }
}
