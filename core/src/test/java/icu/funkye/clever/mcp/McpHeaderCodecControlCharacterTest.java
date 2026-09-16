package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class McpHeaderCodecControlCharacterTest {

    @Test
    void controlCharactersAreBase64EncodedEvenWhenNotAtStringEdges() {
        for (String value : List.of("left\tright", "left\u001Fright", "left\u007Fright")) {
            String encoded = McpHeaderCodec.encodeHeaderValue(value);

            assertThat(encoded).as(value).startsWith("=?base64?").endsWith("?=");
            assertThat(McpHeaderCodec.decodeHeaderValue(encoded)).as(value).isEqualTo(value);
        }
    }

    @Test
    void unencodedControlCharactersAreRejectedByServerValidation() {
        for (String value : List.of("left\tright", "left\u001Fright", "left\u007Fright")) {
            assertThatThrownBy(() -> McpHeaderCodec.decodeHeaderValue(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("control character");
        }
    }
}
