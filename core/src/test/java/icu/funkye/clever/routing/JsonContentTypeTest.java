package icu.funkye.clever.routing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JsonContentTypeTest {
    @Test
    void allowsExactlyOneJsonMediaTypeWithWellFormedParameters() {
        for (String value : new String[] {
                "application/json",
                "Application/JSON",
                " application/json ",
                " \tapplication/json \t",
                "\tAPPLICATION/JSON\t; charset=utf-8",
                "application/json; charset=utf-8",
                "application/json; charset=\"utf-8\"",
                "application/json; profile=\"urn:example,alpha\"",
                "application/json; charset=utf-8; profile=\"urn:example,alpha\"",
                "application/json; profile=\"escaped\\\"quote,still-quoted\""
        }) {
            assertThat(JsonContentType.matches(value)).as(value).isTrue();
        }
    }

    @Test
    void rejectsListsAndMalformedOrInjectedParameters() {
        for (String value : new String[] {
                "application/jsonp",
                "application/json\r",
                "application/json\n",
                "application/json\r\n",
                "\r\napplication/json",
                "application/json\0",
                "application/json \t\n; charset=utf-8",
                "application/json\u007f",
                "appl\u0131cation/json",
                "application/json, text/plain",
                "application/json; charset=utf-8, text/plain",
                "application/json; profile=\"unfinished, text/plain",
                "application/json; profile=unquoted\"quote",
                "application/json; charset=",
                "application/json;",
                "application/json; charset=utf-8;",
                "application/json; charset=bad value",
                "application/json; charset=\"value\" text/plain",
                "application/json; charset=\"bad\r\ninjection\"",
                "application/json; profile=\"bad\\\nquoted\"",
                "application/json; charset=utf-8,application/json"
        }) {
            assertThat(JsonContentType.matches(value)).as(value).isFalse();
        }
        assertThat(JsonContentType.matches(null)).isFalse();
    }
}
