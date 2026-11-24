package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsMetadataNormalizerTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void canonicalUiMetadataBecomesExtensionMetadataAndOtherNamespacesArePreserved() throws Exception {
        ObjectNode existing = (ObjectNode)
                JSON.readTree("""
                {"com.example/other":{"enabled":true}}
                """);
        ObjectNode meta = (ObjectNode)
                JSON.readTree(
                        """
                {"ui":{"resourceUri":"ui://widgets/search","audience":["app"]}}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        assertThat(normalized.at("/com.example~1other/enabled").asBoolean()).isTrue();
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/search");
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/audience/0").asText())
                .isEqualTo("app");
    }

    @Test
    void durableFederatedExtensionMetadataRoundTripsWhenRawMetaHasNoUiNamespace() throws Exception {
        ObjectNode durable = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/durable","visibility":["app"]},
                  "com.example/other":{"enabled":true}
                }
                """);
        ObjectNode storedMeta = JSON.createObjectNode();
        storedMeta.set("io.clever/extensionMetadata", durable.deepCopy());

        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(null, storedMeta);

        assertThat(normalized).isEqualTo(durable);
        assertThat(new McpAppsPolicy(true).appVisible(normalized)).isTrue();
        assertThat(new McpAppsPolicy(true).modelVisible(normalized)).isFalse();
    }

    @Test
    void currentTopLevelExtensionMetadataOverridesStaleDurableNamespaces() throws Exception {
        ObjectNode storedMeta = (ObjectNode)
                JSON.readTree(
                        """
                {"io.clever/extensionMetadata":{
                  "io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/stale","visibility":["model"]},
                  "com.example/other":{"value":1}
                }}
                """);
        ObjectNode current = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/current","visibility":["app"]},
                  "com.example/new":{"value":2}
                }
                """);

        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(current, storedMeta);

        assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/current");
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/visibility/0").asText())
                .isEqualTo("app");
        assertThat(normalized.at("/com.example~1other/value").asInt()).isEqualTo(1);
        assertThat(normalized.at("/com.example~1new/value").asInt()).isEqualTo(2);
    }

    @Test
    void canonicalRawUiOverridesStaleDurableUiButPreservesOtherDurableExtensions() throws Exception {
        ObjectNode storedMeta = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.clever/extensionMetadata":{
                    "io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/stale","visibility":["model"]},
                    "com.example/other":{"value":7}
                  },
                  "ui":{"resourceUri":"ui://widgets/raw","visibility":["app"]}
                }
                """);

        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(null, storedMeta);

        assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/raw");
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/visibility/0").asText())
                .isEqualTo("app");
        assertThat(normalized.at("/com.example~1other/value").asInt()).isEqualTo(7);
    }

    @Test
    void malformedDurableExtensionMetadataFailsClosedUnlessCanonicalRawUiReplacesIt() throws Exception {
        ObjectNode malformed = (ObjectNode)
                JSON.readTree("""
                {"io.clever/extensionMetadata":"corrupt"}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(null, malformed);
        McpAppsPolicy policy = new McpAppsPolicy(true);
        assertThat(policy.modelVisible(normalized)).isFalse();
        assertThat(policy.appVisible(normalized)).isFalse();

        ObjectNode recovered = (ObjectNode)
                JSON.readTree(
                        """
                {"io.clever/extensionMetadata":"corrupt","ui":{"visibility":["app"]}}
                """);
        ObjectNode recoveredNormalized = McpAppsMetadataNormalizer.normalize(null, recovered);
        assertThat(policy.appVisible(recoveredNormalized)).isTrue();
        assertThat(policy.modelVisible(recoveredNormalized)).isFalse();
    }

    @Test
    void legacyFlatResourceUriIsSupportedButCanonicalNestedValueWins() throws Exception {
        ObjectNode legacyOnly = (ObjectNode)
                JSON.readTree("""
                {"ui/resourceUri":"ui://widgets/legacy"}
                """);
        assertThat(McpAppsMetadataNormalizer.normalize(null, legacyOnly)
                        .at("/io.modelcontextprotocol~1ui/resourceUri")
                        .asText())
                .isEqualTo("ui://widgets/legacy");

        ObjectNode both = (ObjectNode)
                JSON.readTree(
                        """
                {"ui":{"resourceUri":"ui://widgets/canonical"},"ui/resourceUri":"ui://widgets/legacy"}
                """);
        assertThat(McpAppsMetadataNormalizer.normalize(null, both)
                        .at("/io.modelcontextprotocol~1ui/resourceUri")
                        .asText())
                .isEqualTo("ui://widgets/canonical");
    }

    @Test
    void malformedCanonicalResourceUriCannotBeHealedByLegacyFallback() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        for (String canonicalValue : new String[] {"null", "\"\"", "12"}) {
            ObjectNode meta = (ObjectNode) JSON.readTree(
                    "{\"ui\":{\"resourceUri\":" + canonicalValue + "},\"ui/resourceUri\":\"ui://widgets/legacy\"}");
            ObjectNode normalized = McpAppsMetadataNormalizer.normalize(null, meta);
            assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri"))
                    .as(canonicalValue)
                    .isEqualTo(meta.path("ui").path("resourceUri"));
            assertThatThrownBy(() -> policy.validateToolExtensionMetadata(normalized))
                    .as(canonicalValue)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("resourceUri");
            assertThat(policy.modelVisible(normalized)).as(canonicalValue).isFalse();
            assertThat(policy.appVisible(normalized)).as(canonicalValue).isFalse();
        }
    }

    @Test
    void malformedExistingResourceUriCannotBeHealedByLegacyFallback() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ObjectNode existing = (ObjectNode) JSON.readTree(
                """
                {"io.modelcontextprotocol/ui":{"resourceUri":""}}
                """);
        ObjectNode legacy = (ObjectNode)
                JSON.readTree("""
                {"ui/resourceUri":"ui://widgets/legacy"}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, legacy);
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEmpty();
        assertThatThrownBy(() -> policy.validateToolExtensionMetadata(normalized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("resourceUri");
    }

    @Test
    void canonicalUiObjectReplacesStaleExistingUiButNotOtherExtensions() throws Exception {
        ObjectNode existing = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/stale","old":true},
                  "com.example/other":{"value":7}
                }
                """);
        ObjectNode meta = (ObjectNode)
                JSON.readTree("""
                {"ui":{"resourceUri":"ui://widgets/fresh"}}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/resourceUri").asText())
                .isEqualTo("ui://widgets/fresh");
        assertThat(normalized.at("/io.modelcontextprotocol~1ui/old").isMissingNode())
                .isTrue();
        assertThat(normalized.at("/com.example~1other/value").asInt()).isEqualTo(7);
    }

    @Test
    void malformedCanonicalUiOverridesStaleMetadataAndFailsClosed() throws Exception {
        ObjectNode existing = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/local","visibility":["model","app"]},
                  "com.example/other":{"value":7}
                }
                """);
        ObjectNode malformed = (ObjectNode) JSON.readTree(
                """
                {"ui":"not-an-object","ui/resourceUri":"ui://widgets/legacy"}
                """);

        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, malformed);
        assertThat(normalized.get(McpAppsPolicy.EXTENSION_ID).isTextual()).isTrue();
        assertThat(normalized.get(McpAppsPolicy.EXTENSION_ID).asText()).isEqualTo("not-an-object");
        assertThat(normalized.at("/com.example~1other/value").asInt()).isEqualTo(7);

        McpAppsPolicy policy = new McpAppsPolicy(true);
        assertThatThrownBy(() -> policy.validateToolExtensionMetadata(normalized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be an object");
        assertThat(policy.modelVisible(normalized)).isFalse();
        assertThat(policy.appVisible(normalized)).isFalse();
    }

    @Test
    void explicitNullCanonicalUiIsNotTreatedAsOmittedMetadata() throws Exception {
        ObjectNode meta = (ObjectNode) JSON.readTree("{\"ui\":null}");
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(null, meta);
        assertThat(normalized.has(McpAppsPolicy.EXTENSION_ID)).isTrue();
        assertThat(normalized.get(McpAppsPolicy.EXTENSION_ID).isNull()).isTrue();

        McpAppsPolicy policy = new McpAppsPolicy(true);
        assertThatThrownBy(() ->
                        policy.validateUiResource("ui://widgets/main", McpAppsPolicy.RESOURCE_MIME_TYPE, normalized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be an object");
        assertThat(policy.modelVisible(normalized)).isFalse();
        assertThat(policy.appVisible(normalized)).isFalse();
    }

    @Test
    void malformedLegacyFallbackDoesNotEraseExistingExtensionMetadata() throws Exception {
        ObjectNode existing = (ObjectNode)
                JSON.readTree(
                        """
                {"io.modelcontextprotocol/ui":{"resourceUri":"ui://widgets/local"}}
                """);
        ObjectNode malformedLegacy = (ObjectNode) JSON.readTree("{\"ui/resourceUri\":12}");
        assertThat(McpAppsMetadataNormalizer.normalize(existing, malformedLegacy))
                .isEqualTo(existing);
        assertThat(McpAppsMetadataNormalizer.normalize(existing, null)).isEqualTo(existing);
    }

    @Test
    void normalizerNeverMutatesCallerOwnedTrees() throws Exception {
        ObjectNode existing =
                (ObjectNode) JSON.readTree("""
                {"com.example/other":{"value":1}}
                """);
        ObjectNode meta = (ObjectNode)
                JSON.readTree("""
                {"ui":{"resourceUri":"ui://widgets/a"}}
                """);
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        normalized.withObject("com.example/other").put("value", 2);
        normalized.withObject(McpAppsPolicy.EXTENSION_ID).put("resourceUri", "ui://widgets/b");
        assertThat(existing.at("/com.example~1other/value").asInt()).isEqualTo(1);
        assertThat(meta.at("/ui/resourceUri").asText()).isEqualTo("ui://widgets/a");
    }
}
