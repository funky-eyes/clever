package icu.funkye.clever.registry;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayRegistryPaginationBudgetTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void accountsPagesItemsAndSerializedBytes() {
        var page = JSON.createObjectNode().putArray("tools").addObject().put("name", "one");
        long pageBytes = page.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;

        GatewayRegistryService.CatalogBudget first = GatewayRegistryService.addCatalogPage(
                "tools/list", new GatewayRegistryService.CatalogBudget(0, 0, 0), page, 1, 2, 3, pageBytes * 2);

        assertThat(first.pages()).isEqualTo(1);
        assertThat(first.items()).isEqualTo(1);
        assertThat(first.bytes()).isEqualTo(pageBytes);

        GatewayRegistryService.CatalogBudget second =
                GatewayRegistryService.addCatalogPage("tools/list", first, page, 1, 2, 3, pageBytes * 2);
        assertThat(second.pages()).isEqualTo(2);
        assertThat(second.items()).isEqualTo(2);
        assertThat(second.bytes()).isEqualTo(pageBytes * 2);
    }

    @Test
    void rejectsPageItemAndAggregateByteOverflow() {
        var page = JSON.createObjectNode().putArray("tools").addObject().put("name", "one");
        long pageBytes = page.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        var empty = new GatewayRegistryService.CatalogBudget(0, 0, 0);

        assertThatThrownBy(() -> GatewayRegistryService.addCatalogPage(
                        "tools/list",
                        new GatewayRegistryService.CatalogBudget(1, 0, 0),
                        page,
                        1,
                        1,
                        10,
                        pageBytes * 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("page limit");

        assertThatThrownBy(() ->
                        GatewayRegistryService.addCatalogPage("tools/list", empty, page, 11, 2, 10, pageBytes * 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("item limit");

        assertThatThrownBy(
                        () -> GatewayRegistryService.addCatalogPage("tools/list", empty, page, 1, 2, 10, pageBytes - 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("aggregate byte limit");
    }
}
