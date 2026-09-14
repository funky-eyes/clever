package icu.funkye.clever.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RequestTargetParserTest {

    @Test
    void parsesDecodedPathAndPreservesRawQuery() {
        RequestTargetParser.Parsed parsed = RequestTargetParser.parse("/servers/a%2Fb/%2e%2e/mcp?name=a%2Fb&x=%23tag");

        assertThat(parsed.path()).isEqualTo("/servers/a/b/../mcp");
        assertThat(parsed.query()).isEqualTo("name=a%2Fb&x=%23tag");
    }

    @Test
    void doesNotNormalizeRepeatedSeparatorsOrDotSegmentsAfterPercentDecoding() {
        assertThat(RequestTargetParser.parse("/mcp//").path()).isEqualTo("/mcp//");
        assertThat(RequestTargetParser.parse("/a/%2e%2e/b").path()).isEqualTo("/a/../b");
        assertThat(RequestTargetParser.parse("/mcp%2F").path()).isEqualTo("/mcp/");
    }

    @Test
    void encodedFragmentMarkerRemainsPathData() {
        RequestTargetParser.Parsed parsed = RequestTargetParser.parse("/servers/id%23part/mcp?value=%23ok");

        assertThat(parsed.path()).isEqualTo("/servers/id#part/mcp");
        assertThat(parsed.query()).isEqualTo("value=%23ok");
    }

    @Test
    void literalFragmentIsRejectedBeforeQueryStringDecoderCanTruncateTheRoute() {
        for (String target : new String[] {
                "/mcp#fragment",
                "/mcp?x=1#fragment",
                "/appbridge/sessions#ignored"
        }) {
            assertThatThrownBy(() -> RequestTargetParser.parse(target))
                    .as(target)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("invalid request target");
        }
    }

    @Test
    void emptyAndMalformedPercentEncodedTargetsAreRejected() {
        for (String target : new String[] {
                "", "   ", "?x=1",
                "/mcp%", "/mcp%2", "/mcp%GG",
                "/mcp?x=%", "/mcp?x=%2", "/mcp?x=%GG"
        }) {
            assertThatThrownBy(() -> RequestTargetParser.parse(target))
                    .as(target)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("invalid request target");
        }
    }
}
