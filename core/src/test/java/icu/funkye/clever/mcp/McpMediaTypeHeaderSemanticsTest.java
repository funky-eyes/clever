package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpMediaTypeHeaderSemanticsTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final byte[] VALID_BODY =
            ("""
            {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}
            """)
                    .getBytes(StandardCharsets.UTF_8);

    @Test
    void repeatedAcceptFieldLinesAreCombinedAsOneHttpListField() throws Exception {
        GatewayRequest request = request(Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json; q=1", "text/event-stream; q=1"),
                "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of("tools/list")));

        assertThat(validator().validate(request).method()).isEqualTo("tools/list");
    }

    @Test
    void duplicateContentTypeIsRejectedInsteadOfChoosingOneValue() {
        for (List<String> contentTypes :
                List.of(List.of("application/json", "text/plain"), List.of("application/json", "application/json"))) {
            GatewayRequest request = request(
                    Map.of("content-type", contentTypes, "accept", List.of("application/json, text/event-stream")));

            assertThatThrownBy(() -> validator().validate(request))
                    .as(contentTypes.toString())
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> {
                        McpProtocolException protocol = (McpProtocolException) error;
                        assertThat(protocol.httpStatus()).isEqualTo(415);
                        assertThat(protocol.rpcCode()).isEqualTo(-32600);
                    });
        }
    }

    @Test
    void combinedContentTypeValueIsRejectedWhileValidJsonParametersRemainAccepted() throws Exception {
        for (String contentType :
                List.of("application/json, text/plain", "application/json; charset=utf-8, text/plain")) {
            GatewayRequest request = request(Map.of(
                    "content-type", List.of(contentType),
                    "accept", List.of("application/json, text/event-stream")));

            assertThatThrownBy(() -> validator().validate(request))
                    .as(contentType)
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> assertThat(((McpProtocolException) error).httpStatus())
                            .isEqualTo(415));
        }

        for (String contentType : List.of("Application/JSON; charset=utf-8", "application/json; profile=\"a,b;c\"")) {
            GatewayRequest parameterized = request(Map.of(
                    "content-type", List.of(contentType),
                    "accept", List.of("application/json, text/event-stream"),
                    "mcp-protocol-version", List.of("2026-07-28"),
                    "mcp-method", List.of("tools/list")));
            assertThat(validator().validate(parameterized).method())
                    .as(contentType)
                    .isEqualTo("tools/list");
        }
    }

    @Test
    void malformedContentTypeParametersAreRejectedBeforeJsonParsing() {
        for (String contentType : List.of(
                "application/json;",
                "application/json; charset",
                "application/json; charset=",
                "application/json; charset=\"unterminated",
                "application/json; charset=utf-8; CHARSET=ascii",
                "application/json; profile=bad value")) {
            GatewayRequest request = request(Map.of(
                    "content-type", List.of(contentType),
                    "accept", List.of("application/json, text/event-stream")));

            assertThatThrownBy(() -> validator().validate(request))
                    .as(contentType)
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> assertThat(((McpProtocolException) error).httpStatus())
                            .isEqualTo(415));
        }
    }

    @Test
    void positiveQualityRequiredMediaTypesRemainAcceptable() throws Exception {
        for (String quality : List.of("0.001", "0.1", "0.999", "1", "1.000")) {
            GatewayRequest request = validRequest("application/json, text/event-stream;q=" + quality);
            assertThat(validator().validate(request).method()).as(quality).isEqualTo("tools/list");
        }
    }

    @Test
    void zeroMalformedOrDuplicateQualityRequiredMediaTypeIsNotAcceptable() {
        for (String value : List.of(
                "text/event-stream;q=0",
                "text/event-stream;q=0.000",
                "text/event-stream;q=1.001",
                "text/event-stream;q=2",
                "text/event-stream;q=bogus",
                "text/event-stream;q=1;q=0.5")) {
            GatewayRequest request = request(Map.of(
                    "content-type", List.of("application/json"),
                    "accept", List.of("application/json, " + value)));

            assertThatThrownBy(() -> validator().validate(request))
                    .as(value)
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> {
                        McpProtocolException protocol = (McpProtocolException) error;
                        assertThat(protocol.httpStatus()).isEqualTo(406);
                        assertThat(protocol.rpcCode()).isEqualTo(-32600);
                    });
        }
    }

    @Test
    void malformedNonQualityAcceptParametersFailClosed() {
        for (String accept : List.of(
                "application/json; profile, text/event-stream",
                "application/json; profile=, text/event-stream",
                "application/json; profile=bad value, text/event-stream",
                "application/json; profile=one; PROFILE=two, text/event-stream",
                "application/json; profile=\"ok\"junk, text/event-stream",
                "application/json, text/event-stream; extension=bad value")) {
            GatewayRequest request = request(Map.of(
                    "content-type", List.of("application/json"),
                    "accept", List.of(accept)));

            assertThatThrownBy(() -> validator().validate(request))
                    .as(accept)
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> assertThat(((McpProtocolException) error).httpStatus())
                            .isEqualTo(406));
        }
    }

    @Test
    void validAcceptParametersAndWildcardRangesRemainAccepted() throws Exception {
        for (String accept : List.of(
                "application/json; profile=compact, text/event-stream; charset=\"utf-8\"",
                "*/*;q=0.1, application/json;profile=\"a,b;c\", text/event-stream;q=1",
                "application/*;q=0.2, application/json, text/event-stream")) {
            assertThat(validator().validate(validRequest(accept)).method())
                    .as(accept)
                    .isEqualTo("tools/list");
        }
    }

    @Test
    void quotedCommasAndSemicolonsCannotHideZeroQuality() {
        for (String accept : List.of(
                "application/json;profile=\"a,b\";q=0, text/event-stream",
                "application/json;profile=\"a;b\";q=0, text/event-stream")) {
            GatewayRequest request = request(Map.of(
                    "content-type", List.of("application/json"),
                    "accept", List.of(accept)));

            assertThatThrownBy(() -> validator().validate(request))
                    .as(accept)
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> assertThat(((McpProtocolException) error).httpStatus())
                            .isEqualTo(406));
        }
    }

    @Test
    void quotedParameterTextThatLooksLikeQualityDoesNotChangeActualQuality() throws Exception {
        GatewayRequest request = validRequest("application/json;profile=\"a;q=0,b\", text/event-stream;q=1");

        assertThat(validator().validate(request).method()).isEqualTo("tools/list");
    }

    @Test
    void unterminatedQuotedAcceptValueIsRejected() {
        GatewayRequest request = request(Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json;profile=\"unterminated, text/event-stream")));

        assertThatThrownBy(() -> validator().validate(request))
                .isInstanceOf(McpProtocolException.class)
                .satisfies(error ->
                        assertThat(((McpProtocolException) error).httpStatus()).isEqualTo(406));
    }

    private static GatewayRequest validRequest(String accept) {
        return request(Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of(accept),
                "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of("tools/list")));
    }

    private static McpRequestValidator validator() {
        return new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/mcp", null, headers, VALID_BODY, null);
    }
}
