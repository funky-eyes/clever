package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Resolving JSON string escapes for inspection only (#458 input, #456 output). */
class LlmChatGuardrailEscapesTest {
    /** One backslash, built from its code so that no test input depends on Java's own escape rules. */
    private static final String BS = String.valueOf((char) 92);

    private static String u(String hex) {
        return BS + "u" + hex;
    }

    @Test
    void resolvesEveryJsonStringEscape() {
        assertThat(LlmChatGuardrails.decodedJsonString("plain")).isEqualTo("plain");
        assertThat(LlmChatGuardrails.decodedJsonString("a" + BS + "\"b")).isEqualTo("a\"b");
        assertThat(LlmChatGuardrails.decodedJsonString("a" + BS + BS + "b")).isEqualTo("a" + BS + "b");
        assertThat(LlmChatGuardrails.decodedJsonString("a" + BS + "/b")).isEqualTo("a/b");
        assertThat(LlmChatGuardrails.decodedJsonString("a" + BS + "bb" + BS + "fc" + BS + "nd" + BS + "re" + BS + "tf"))
                .isEqualTo("a\bb\fc\nd\re\tf");
    }

    @Test
    void resolvesUnicodeEscapesOfAnyHexCaseAndSurrogatePairs() {
        assertThat(LlmChatGuardrails.decodedJsonString(u("0046") + u("004f") + "R" + u("0042")))
                .as("four hex digits")
                .isEqualTo("FORB");
        assertThat(LlmChatGuardrails.decodedJsonString(u("0046") + u("004F") + u("006f")))
                .as("upper and lower case hex digits are both accepted")
                .isEqualTo("FOo");
        assertThat(LlmChatGuardrails.decodedJsonString(u("D83D") + u("DE00")))
                .as("a surrogate pair becomes one code point")
                .isEqualTo(new String(Character.toChars(0x1F600)));
        assertThat(LlmChatGuardrails.decodedJsonString(u("00e3"))).isEqualTo("ã");
    }

    @Test
    void keepsIncompleteOrInvalidEscapesAsWritten() {
        assertThat(LlmChatGuardrails.decodedJsonString("tail" + BS)).isEqualTo("tail" + BS);
        assertThat(LlmChatGuardrails.decodedJsonString(BS + "x41")).isEqualTo(BS + "x41");
        assertThat(LlmChatGuardrails.decodedJsonString(u("004"))).isEqualTo(u("004"));
        assertThat(LlmChatGuardrails.decodedJsonString(u("ZZZZ"))).isEqualTo(u("ZZZZ"));
        // A high surrogate that is not followed by a low one stays as its own escape.
        assertThat(LlmChatGuardrails.decodedJsonString(u("D83D") + " alone"))
                .isEqualTo(new String(Character.toChars(0xD83D)) + " alone");
    }

    @Test
    void onlyAsciiHexDigitsFormAUnicodeEscape() {
        // JSON allows 0-9, a-f and A-F only. Characters that Java also reads as digits are not escapes.
        String fullwidth = new String(new char[] {(char) 0xFF10, (char) 0xFF10, (char) 0xFF14, (char) 0xFF16});
        assertThat(LlmChatGuardrails.decodedJsonString(BS + "u" + fullwidth)).isEqualTo(BS + "u" + fullwidth);
        assertThat(LlmChatGuardrails.decodedJsonString(BS + "u004" + (char) 0xFF16))
                .isEqualTo(BS + "u004" + (char) 0xFF16);
        assertThat(LlmChatGuardrails.decodedJsonString(BS + "u004" + (char) 0x0660)) // Arabic-Indic digit zero
                .isEqualTo(BS + "u004" + (char) 0x0660);
        // The same for the second half of a surrogate pair.
        assertThat(LlmChatGuardrails.decodedJsonString(u("D83D") + BS + "uDE0" + (char) 0xFF10))
                .isEqualTo(new String(Character.toChars(0xD83D)) + BS + "uDE0" + (char) 0xFF10);
    }

    @Test
    void theResolvedTextIsNeverLongerThanTheRawText() {
        for (String raw : new String[] {
            u("0041") + u("0041"), "a" + BS + "nb", BS, "x", u("D83D") + u("DE00") + u("DE00"), u("0000")
        }) {
            String decoded = LlmChatGuardrails.decodedJsonString(raw);
            assertThat(decoded.length()).as(raw).isLessThanOrEqualTo(raw.length());
        }
    }

    @Test
    void inputWithoutAnEscapeIsReturnedWithoutAllocation() {
        String raw = "no escapes here";
        assertThat(LlmChatGuardrails.decodedJsonString(raw)).isSameAs(raw);
    }
}
