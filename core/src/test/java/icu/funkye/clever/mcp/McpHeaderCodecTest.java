package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpHeaderCodecTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void base64SentinelRoundTripsUnicodeAndLiteralSentinel() {
        String unicode = "租户-你好";
        assertThat(McpHeaderCodec.decodeHeaderValue(McpHeaderCodec.encodeHeaderValue(unicode)))
                .isEqualTo(unicode);

        String literal = "=?base64?not-a-token?=";
        String encoded = McpHeaderCodec.encodeHeaderValue(literal);
        assertThat(encoded).isNotEqualTo(literal);
        assertThat(McpHeaderCodec.decodeHeaderValue(encoded)).isEqualTo(literal);
    }

    @Test
    void nestedReachablePropertyMayMirrorIntoHeader() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"auth":{"type":"object","properties":{"tenant":{"type":"string","x-mcp-header":"Tenant"}}}}}}
                """);
        JsonNode arguments = JSON.readTree("{\"auth\":{\"tenant\":\"acme\"}}");

        assertThat(McpHeaderCodec.validToolDefinition(tool)).isTrue();
        McpHeaderCodec.validateToolCall(tool, arguments, request(Map.of("mcp-param-tenant", List.of("acme"))));
    }

    @Test
    void numberTypeAndDynamicallyReachableAnnotationsAreRejected() throws Exception {
        JsonNode number = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"score":{"type":"number","x-mcp-header":"Score"}}}}
                """);
        JsonNode arrayItem = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"items":{"type":"array","items":{"type":"string","x-mcp-header":"Item"}}}}}
                """);
        JsonNode composed = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"value":{"allOf":[{"type":"string","x-mcp-header":"Value"}]}}}}
                """);

        assertThat(McpHeaderCodec.validToolDefinition(number)).isFalse();
        assertThat(McpHeaderCodec.validToolDefinition(arrayItem)).isFalse();
        assertThat(McpHeaderCodec.validToolDefinition(composed)).isFalse();
    }

    @Test
    void malformedMirroredHeaderTypesRemainInvalidClientInput() throws Exception {
        JsonNode invalidTypes = JSON.readTree("[[\"string\"],{},null,5]");
        for (JsonNode invalidType : invalidTypes) {
            ObjectNode tool = JSON.createObjectNode();
            ObjectNode property = tool.putObject("inputSchema")
                    .putObject("properties")
                    .putObject("tenant")
                    .put("x-mcp-header", "Tenant");
            property.set("type", invalidType);
            assertThat(McpHeaderCodec.validToolDefinition(tool)).isFalse();
            assertThatThrownBy(
                            () -> McpHeaderCodec.prepareModelToolCall(tool, JSON.createObjectNode(), request(Map.of())))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
            assertThatThrownBy(
                            () -> McpHeaderCodec.prepareAppToolCall(tool, JSON.createObjectNode(), request(Map.of())))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
        }
    }

    @Test
    void headerNamesAreCaseInsensitivelyUniqueAndMustBeRfcTokens() throws Exception {
        JsonNode duplicate = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"a":{"type":"string","x-mcp-header":"Tenant"},"b":{"type":"string","x-mcp-header":"tenant"}}}}
                """);
        JsonNode invalid = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"a":{"type":"string","x-mcp-header":"Bad Header"}}}}
                """);

        assertThat(McpHeaderCodec.validToolDefinition(duplicate)).isFalse();
        assertThat(McpHeaderCodec.validToolDefinition(invalid)).isFalse();
    }

    @Test
    void untrustedHeaderSchemaRecursionIsBoundedBeforeInvocation() {
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
        ObjectNode cursor = schema;
        for (int i = 0; i < 200; i++) {
            cursor = cursor.putObject("properties").putObject("nested");
            cursor.put("type", "object");
        }
        ObjectNode tool = JSON.createObjectNode();
        tool.set("inputSchema", schema);

        assertThat(McpHeaderCodec.validToolDefinition(tool)).isFalse();
        assertThatThrownBy(() -> McpHeaderCodec.validateToolCall(tool, JSON.createObjectNode(), request(Map.of())))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                .hasMessageContaining("traversal limit");
    }

    @Test
    void untrustedHeaderSchemaWidthIsBoundedWithoutHeaderAnnotations() {
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        for (int i = 0; i < 20_100; i++) {
            properties.putObject("p" + i).put("type", "string");
        }
        ObjectNode tool = JSON.createObjectNode();
        tool.set("inputSchema", schema);

        assertThat(McpHeaderCodec.validToolDefinition(tool)).isFalse();
        assertThatThrownBy(() -> McpHeaderCodec.prepareModelToolCall(tool, JSON.createObjectNode(), request(Map.of())))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                .hasMessageContaining("traversal limit");
    }

    @Test
    void mirroredHeaderBindingCountHasAnExplicitCeiling() {
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        for (int i = 0; i < 128; i++) {
            properties.putObject("p" + i).put("type", "string").put("x-mcp-header", "P" + i);
        }
        ObjectNode tool = JSON.createObjectNode();
        tool.set("inputSchema", schema);
        assertThat(McpHeaderCodec.validToolDefinition(tool)).isTrue();

        properties.putObject("overflow").put("type", "string").put("x-mcp-header", "Overflow");
        assertThat(McpHeaderCodec.validToolDefinition(tool)).isFalse();
        assertThatThrownBy(() -> McpHeaderCodec.prepareAppToolCall(tool, JSON.createObjectNode(), request(Map.of())))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                .hasMessageContaining("binding limit");
    }

    @Test
    void integerMirroringIsNumericButRestrictedToJavascriptSafeRange() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"sequence":{"type":"integer","x-mcp-header":"Sequence"}}}}
                """);
        McpHeaderCodec.validateToolCall(
                tool, JSON.readTree("{\"sequence\":42}"), request(Map.of("mcp-param-sequence", List.of("042"))));
        McpHeaderCodec.validateToolCall(
                tool, JSON.readTree("{\"sequence\":42}"), request(Map.of("mcp-param-sequence", List.of("42.0"))));
        McpHeaderCodec.validateToolCall(
                tool, JSON.readTree("{\"sequence\":42}"), request(Map.of("mcp-param-sequence", List.of("4.2e1"))));

        assertThatThrownBy(() -> McpHeaderCodec.validateToolCall(
                        tool,
                        JSON.readTree("{\"sequence\":9007199254740992}"),
                        request(Map.of("mcp-param-sequence", List.of("9007199254740992")))))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("safe integer range");
    }

    @Test
    void missingMirroredHeaderIsHeaderMismatch() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"tenant":{"type":"string","x-mcp-header":"Tenant"}}}}
                """);
        assertThatThrownBy(() -> McpHeaderCodec.validateToolCall(
                        tool, JSON.readTree("{\"tenant\":\"acme\"}"), request(Map.of())))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32020));
    }

    @Test
    void duplicateRecognizedMirroredHeadersAreRejectedEvenWhenValuesMatch() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"tenant":{"type":"string","x-mcp-header":"Tenant"}}}}
                """);
        JsonNode arguments = JSON.readTree("{\"tenant\":\"acme\"}");

        for (List<String> values : List.of(List.of("acme", "other"), List.of("acme", "acme"))) {
            assertThatThrownBy(() -> McpHeaderCodec.validateToolCall(
                            tool, arguments, request(Map.of("mcp-param-tenant", values))))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32020))
                    .hasMessageContaining("at most once");
        }
    }

    @Test
    void caseVariantDuplicateMirroredHeadersAreNotCollapsedBeforeIntegrityValidation() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{
                  "tenant":{"type":"string","x-mcp-header":"Tenant"}
                }}}
                """);
        JsonNode arguments = JSON.createObjectNode().put("tenant", "acme");
        GatewayRequest incoming = request(Map.of(
                "Mcp-Param-Tenant", List.of("acme"),
                "mcp-param-tenant", List.of("acme")));

        assertThat(incoming.headerValues("mcp-param-tenant")).hasSize(2);
        assertThatThrownBy(() -> McpHeaderCodec.validateToolCall(tool, arguments, incoming))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32020))
                .hasMessageContaining("at most once");
    }

    @Test
    void unrecognizedMirroredHeadersRemainIgnoredByIntermediaryValidation() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"tenant":{"type":"string","x-mcp-header":"Tenant"}}}}
                """);
        JsonNode arguments = JSON.readTree("{\"tenant\":\"acme\"}");

        McpHeaderCodec.validateToolCall(
                tool,
                arguments,
                request(Map.of(
                        "mcp-param-tenant", List.of("acme"),
                        "mcp-param-future-extension", List.of("opaque", "values"))));
    }

    @Test
    void noBindingsKeepModelHeadersButStripUntrustedAppHeaders() throws Exception {
        JsonNode tool = JSON.readTree("{\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}");
        GatewayRequest inbound = request(Map.of(
                "Mcp-Param-Future", List.of("first", "second"),
                "Authorization", List.of("Bearer example")));
        GatewayRequest model = McpHeaderCodec.prepareModelToolCall(tool, JSON.createObjectNode(), inbound);
        assertThat(model.headerValues("mcp-param-future")).containsExactly("first", "second");
        assertThat(model.header("authorization")).isEqualTo("Bearer example");
        GatewayRequest app = McpHeaderCodec.prepareAppToolCall(tool, JSON.createObjectNode(), inbound);
        assertThat(app.headerValues("mcp-param-future")).isEmpty();
        assertThat(app.header("authorization")).isEqualTo("Bearer example");
        assertThatThrownBy(() -> McpHeaderCodec.prepareModelToolCall(tool, JSON.createArrayNode(), inbound))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
    }

    @Test
    void modelPolicyRebuildsDeclaredHeadersAndPreservesUnknownHeaders() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{
                  "tenant":{"type":"string","x-mcp-header":"Tenant"},
                  "enabled":{"type":"boolean","x-mcp-header":"Enabled"}
                }}}
                """);
        JsonNode original = JSON.readTree("{\"tenant\":\"acme\",\"enabled\":true}");
        JsonNode effective = JSON.readTree("{\"tenant\":\"policy-tenant\"}");
        GatewayRequest inbound = request(Map.of(
                "mcp-param-tenant", List.of("acme"),
                "mcp-param-enabled", List.of("true"),
                "mcp-param-future-extension", List.of("opaque", "values"),
                "traceparent", List.of("00-abc-def-01")));

        McpHeaderCodec.validateToolCall(tool, original, inbound);
        GatewayRequest prepared = McpHeaderCodec.prepareModelToolCall(tool, effective, inbound);

        assertThat(prepared.header("mcp-param-tenant")).isEqualTo("policy-tenant");
        assertThat(prepared.header("mcp-param-enabled")).isNull();
        assertThat(prepared.headerValues("mcp-param-future-extension")).containsExactly("opaque", "values");
        assertThat(prepared.header("traceparent")).isEqualTo("00-abc-def-01");
        McpHeaderCodec.validateToolCall(tool, effective, prepared);
    }

    @Test
    void modelPolicyHeaderRebuildRejectsWrongEffectiveAnnotatedType() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"tenant":{"type":"string","x-mcp-header":"Tenant"}}}}
                """);
        GatewayRequest inbound = request(Map.of("mcp-param-tenant", List.of("acme")));

        assertThatThrownBy(() -> McpHeaderCodec.prepareModelToolCall(tool, JSON.readTree("{\"tenant\":7}"), inbound))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("schema type string");
    }

    @Test
    void appBridgeDerivesTrustedHeadersAndStripsCallerSpoofs() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{
                  "tenant":{"type":"string","x-mcp-header":"Tenant"},
                  "enabled":{"type":"boolean","x-mcp-header":"Enabled"},
                  "sequence":{"type":"integer","x-mcp-header":"Sequence"}
                }}}
                """);
        JsonNode arguments = JSON.readTree("{\"tenant\":\"租户-你好\",\"enabled\":true,\"sequence\":42}");
        GatewayRequest inbound = request(Map.of(
                "mcp-param-tenant", List.of("attacker"),
                "mcp-param-unbound", List.of("must-not-pass"),
                "traceparent", List.of("00-abc-def-01")));

        GatewayRequest prepared = McpHeaderCodec.prepareAppToolCall(tool, arguments, inbound);

        assertThat(McpHeaderCodec.decodeHeaderValue(prepared.header("mcp-param-tenant")))
                .isEqualTo("租户-你好");
        assertThat(prepared.header("mcp-param-enabled")).isEqualTo("true");
        assertThat(prepared.header("mcp-param-sequence")).isEqualTo("42");
        assertThat(prepared.header("mcp-param-unbound")).isNull();
        assertThat(prepared.header("traceparent")).isEqualTo("00-abc-def-01");
        McpHeaderCodec.validateToolCall(tool, arguments, prepared);
    }

    @Test
    void appBridgeDerivationRejectsWrongAnnotatedTypesAndUnsafeIntegers() throws Exception {
        JsonNode stringTool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"tenant":{"type":"string","x-mcp-header":"Tenant"}}}}
                """);
        assertThatThrownBy(() -> McpHeaderCodec.prepareAppToolCall(
                        stringTool, JSON.readTree("{\"tenant\":7}"), request(Map.of())))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("schema type string");

        JsonNode integerTool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{"sequence":{"type":"integer","x-mcp-header":"Sequence"}}}}
                """);
        assertThatThrownBy(() -> McpHeaderCodec.prepareAppToolCall(
                        integerTool, JSON.readTree("{\"sequence\":9007199254740992}"), request(Map.of())))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("safe integer range");
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/mcp", "", headers, new byte[0], null);
    }
}
