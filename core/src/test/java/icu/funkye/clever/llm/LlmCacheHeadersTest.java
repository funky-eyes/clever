package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmCacheHeadersTest {
    private final GatewayResponse response = GatewayResponse.json(200, "{}");
    private final LlmCacheControl readOnly = new LlmCacheControl(true, false);

    @Test
    void ambiguousQuotedDirectivesBypassBothCacheLayers() {
        for (var field : List.of("ext=\"x, no-store", "ext=\"x, no-cache", "ext=\"x\\", "ext=\"x\\\"", "ext=\"")) {
            assertThat(LlmCacheControl.parse(List.of("max-age=1", field, "other=ok")))
                    .as(field)
                    .isEqualTo(new LlmCacheControl(false, false));
        }
        assertThat(LlmCacheControl.parse(List.of("ext=\"a\\\", no-store, no-cache\"")))
                .isEqualTo(new LlmCacheControl(true, true));
        assertThat(LlmCacheControl.parse(List.of("ext=\"a,b\", no-store"))).isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of("ext=\"a\\\\\"", "no-cache")))
                .isEqualTo(new LlmCacheControl(false, true));
    }

    @Test
    void preservesLegacyStatusesByDefault() {
        for (String setting : new String[] {null, "  ", " FALSE "}) {
            var headers = LlmCacheHeaders.configured(setting);
            assertThat(headers.fresh(response, readOnly, false)).isSameAs(response);
            assertThat(headers.fresh(response, new LlmCacheControl(true, true), true)
                            .headers())
                    .containsEntry("x-clever-cache", "miss");
            assertThat(headers.fresh(response, new LlmCacheControl(false, false), false)
                            .headers())
                    .containsEntry("x-clever-cache", "bypass");
            assertThat(headers.hit(response, null).headers()).containsEntry("x-clever-cache", "hit");
            assertThat(headers.hit(response, 1.0).headers())
                    .containsEntry("x-clever-cache", "semantic-hit")
                    .doesNotContainKeys("x-clever-cache-layer", "x-clever-cache-similarity");
        }
    }

    @Test
    void acceptsOnlyExplicitOptInAndRejectsMistypedValuesWithoutEchoingThem() {
        assertThatThrownBy(() -> LlmCacheHeaders.configured("mistyped-value"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("CLEVER_LLM_CACHE_DEBUG_HEADERS must be true or false");
        var headers = LlmCacheHeaders.configured(" True ");
        var hit = headers.hit(response, 1.0);
        assertThat(hit.headers())
                .containsAllEntriesOf(response.headers())
                .containsEntry("x-clever-cache-layer", "semantic")
                .containsEntry("x-clever-cache-similarity", "1.0000");
        assertThat(headers.fresh(response, readOnly, false).headers())
                .containsEntry("x-clever-cache", "miss")
                .doesNotContainKeys("x-clever-cache-layer", "x-clever-cache-similarity");
        assertThat(response.headers()).doesNotContainKey("x-clever-cache");
    }
}
