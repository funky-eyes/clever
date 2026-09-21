package icu.funkye.clever.localcatalog;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

class LocalCatalogMcpDescriptorValidationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsMalformedResourceUriBeforePersistence() {
        LocalResourceRecord invalid = new LocalResourceRecord(
                "r1", "not a uri", "resource", null, "text/plain", "body", null,
                JSON.createArrayNode(), true, Visibility.PUBLIC, null, null, 1L, 1L, 0L);

        assertThatThrownBy(() -> LocalCatalogManagementApi.validateMcpResourceRecord(invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Resource")
                .hasMessageContaining("URI");
    }

    @Test
    void acceptsAbsoluteCustomResourceUri() {
        LocalResourceRecord valid = new LocalResourceRecord(
                "r1", "demo://catalog/item", "resource", null, "text/plain", "body", null,
                JSON.createArrayNode(), true, Visibility.PUBLIC, null, null, 1L, 1L, 0L);

        assertThatCode(() -> LocalCatalogManagementApi.validateMcpResourceRecord(valid))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsMalformedPromptArgumentBeforePersistence() {
        var arguments = JSON.createArrayNode();
        arguments.addObject().put("name", "query").put("required", "yes");
        LocalPromptRecord invalid = new LocalPromptRecord(
                "p1", "prompt", null, null, "Hello {query}", arguments,
                JSON.createArrayNode(), true, Visibility.PUBLIC, null, null, 1L, 1L, 0L);

        assertThatThrownBy(() -> LocalCatalogManagementApi.validateMcpPromptRecord(invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Prompt")
                .hasMessageContaining("required");
    }

    @Test
    void acceptsReleasedPromptArgumentShape() {
        var arguments = JSON.createArrayNode();
        arguments.addObject().put("name", "query").put("title", "Query").put("required", true);
        LocalPromptRecord valid = new LocalPromptRecord(
                "p1", "prompt", null, "description", "Hello {query}", arguments,
                JSON.createArrayNode(), true, Visibility.PUBLIC, null, null, 1L, 1L, 0L);

        assertThatCode(() -> LocalCatalogManagementApi.validateMcpPromptRecord(valid))
                .doesNotThrowAnyException();
    }
}
