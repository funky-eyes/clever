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
    void equalsArgumentsOnNoStoreOrNoCacheBypassBothLayers() {
        for (String field : List.of(
                "no-store=1",
                "no-cache=1",
                "no-store=",
                "NO-CACHE=1",
                "no-cache=token",
                "no-store =1",
                "no-cache\t=1",
                "no-store=\"a,b\"")) {
            assertThat(LlmCacheControl.parse(List.of("max-age=1", field, "other=ok")))
                    .as(field)
                    .isEqualTo(new LlmCacheControl(false, false));
        }
        assertThat(LlmCacheControl.parse(List.of("no-cache=1", "no-store")))
                .isEqualTo(new LlmCacheControl(false, false));
    }

    @Test
    void malformedBalancedQuotesInUnquotedTokenBypassBothLayers() {
        for (String field : List.of(
                "ext=bad\"prefix, no-store, suffix\"",
                "ext=bad\"prefix, no-cache, suffix\"",
                "ext=foo=\"x,no-cache\"",
                "\"no-store\"",
                "ext=\"a, no-cache\"x",
                "ext=\"a\" \"b\"",
                "=\"a,no-cache\"",
                "ext\"prefix, no-store, suffix\"=token")) {
            assertThat(LlmCacheControl.parse(List.of("max-age=1", field, "other=ok")))
                    .as(field)
                    .isEqualTo(new LlmCacheControl(false, false));
        }
        assertThat(LlmCacheControl.parse(List.of("ext\t=\t\"a,\\\"b\\\",c\" ,\t no-store")))
                .isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of(" ,\t ext\t=\t \"a,\\\"b\\\"\" ,\t,\t no-store ,\t")))
                .isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of("ext=\"a,\\\"b\\\"\" ,\t no-cache")))
                .isEqualTo(new LlmCacheControl(false, true));
    }

    @Test
    void keepsValidUnknownDirectivesAndBareControlsWorking() {
        assertThat(LlmCacheControl.parse(List.of("x-no-store", "max-age=1")))
                .isEqualTo(new LlmCacheControl(true, true));
        assertThat(LlmCacheControl.parse(List.of("ext = \"a,b=c\" , no-store")))
                .isEqualTo(new LlmCacheControl(true, false));
        assertThat(LlmCacheControl.parse(List.of("ext = \"a,b=c\" , no-cache")))
                .isEqualTo(new LlmCacheControl(false, true));
        assertThat(LlmCacheControl.parse(List.of("ext=\"a\\\\\", no-store")))
                .isEqualTo(new LlmCacheControl(true, false));
        assertThat(LlmCacheControl.parse(List.of("no-cache"))).isEqualTo(new LlmCacheControl(false, true));
        assertThat(LlmCacheControl.parse(List.of("no-store"))).isEqualTo(new LlmCacheControl(true, false));
        assertThat(LlmCacheControl.parse(List.of("max-age=1, no-store"))).isEqualTo(new LlmCacheControl(true, false));
        assertThat(LlmCacheControl.parse(List.of("no-cache-extra=1"))).isEqualTo(new LlmCacheControl(true, true));
        assertThat(LlmCacheControl.parse(List.of("ext=\"abc, no-store\"\t, no-cache")))
                .isEqualTo(new LlmCacheControl(false, true));
        assertThat(LlmCacheControl.parse(List.of("ext=\"a,no-cache=1,no-store\"")))
                .isEqualTo(new LlmCacheControl(true, true));
    }

    @Test
    void malformedDirectiveNamesAndUnquotedValuesBypassBothLayers() {
        for (String field : List.of(
                "no-cache no-store",
                "no-store;foo",
                "bad name=\"no-cache, no-store\"",
                "=x",
                "x=",
                "x=abc no-store",
                "x=a=b",
                "x=a;b",
                "x=a(b)",
                "x=a<b>",
                "x=a@b",
                "x=a/b",
                "x=\"a\"b",
                "x=aé",
                "é=1",
                "x=a\u0000b",
                "x=a\u0001b",
                "x=a\u007fb",
                "x=a\u000bb",
                "x\n=1",
                "x =a\tb")) {
            assertThat(LlmCacheControl.parse(List.of("max-age=1", field, "other=ok")))
                    .as(field)
                    .isEqualTo(new LlmCacheControl(false, false));
        }
    }

    @Test
    void keepsValidTokenPunctuationQuotedAndWhitespaceForms() {
        assertThat(LlmCacheControl.parse(List.of("x=a,b", "no-store"))).isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of("x!#$%&'*+.^_`|~=a!#$%&'*+.^_`|~", "no-store")))
                .isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of("x=\"\"", "no-store"))).isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of("x=\"a\\\"b\\\\c\"", "no-store")))
                .isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of("x=\"a,b=c\"", "no-store"))).isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of(" \t x \t = \t 1 \t , \t , no-store , ")))
                .isEqualTo(readOnly);
        assertThat(LlmCacheControl.parse(List.of("x=\"é, no-store\"", "no-cache")))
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
