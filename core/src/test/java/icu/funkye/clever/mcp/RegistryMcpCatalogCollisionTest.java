package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RegistryMcpCatalogCollisionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void duplicateToolNamesAreHiddenInsteadOfAdvertisingUncallableEntries() {
        ArrayNode candidates = JSON.createArrayNode();
        candidates.addObject().put("name", "search").put("provider", "one");
        candidates.addObject().put("name", "search").put("provider", "two");
        candidates.addObject().put("name", "weather").put("provider", "one");

        ArrayNode visible = RegistryMcpGatewayService.withoutAmbiguous(candidates, "name");

        assertThat(visible).hasSize(1);
        assertThat(visible.get(0).path("name").asText()).isEqualTo("weather");
    }

    @Test
    void duplicateResourceUrisAreHiddenWhileUniqueUrisRemain() {
        ArrayNode candidates = JSON.createArrayNode();
        candidates.addObject().put("uri", "demo://same").put("name", "one");
        candidates.addObject().put("uri", "demo://same").put("name", "two");
        candidates.addObject().put("uri", "demo://unique").put("name", "unique");

        ArrayNode visible = RegistryMcpGatewayService.withoutAmbiguous(candidates, "uri");

        assertThat(visible).hasSize(1);
        assertThat(visible.get(0).path("uri").asText()).isEqualTo("demo://unique");
    }
}
