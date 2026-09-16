package icu.funkye.clever.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class HttpMediaTypesTest {

    @Test
    void acceptsJsonWithValidParametersIncludingQuotedDelimiters() {
        for (String value : List.of(
                "application/json",
                "Application/JSON; charset=utf-8",
                "application/json ; charset = \"utf-8\"",
                "application/json; profile=\"a,b;c\"",
                "application/json; profile=\"escaped\\\"quote\"")) {
            assertThat(HttpMediaTypes.isApplicationJson(value)).as(value).isTrue();
        }
    }

    @Test
    void acceptsSseWithTheSameStrictParameterGrammar() {
        for (String value : List.of(
                "text/event-stream",
                "Text/Event-Stream; charset=utf-8",
                "text/event-stream; profile=\"a,b;c\"")) {
            assertThat(HttpMediaTypes.isTextEventStream(value)).as(value).isTrue();
        }
        for (String value : List.of(
                "text/event-stream;",
                "text/event-stream; charset",
                "text/event-stream; charset=bad value",
                "text/event-stream; charset=utf-8; CHARSET=ascii")) {
            assertThat(HttpMediaTypes.isTextEventStream(value)).as(value).isFalse();
        }
    }

    @Test
    void rejectsMalformedOrAmbiguousJsonMediaTypeParameters() {
        for (String value : List.of(
                "application/json, text/plain",
                "application/json;",
                "application/json; charset",
                "application/json; charset=",
                "application/json; =utf-8",
                "application/json; charset=\"unterminated",
                "application/json; charset=\"ok\" garbage",
                "application/json; charset=utf-8; CHARSET=ascii",
                "application/json; profile=bad value")) {
            assertThat(HttpMediaTypes.isApplicationJson(value)).as(value).isFalse();
        }
    }

    @Test
    void rejectsNonJsonOrInvalidTypeSyntax() {
        for (String value : List.of(
                "",
                "text/json",
                "application/problem+json",
                "application /json",
                "application/ json",
                "application/json/extra")) {
            assertThat(HttpMediaTypes.isApplicationJson(value)).as(value).isFalse();
        }
    }
}
