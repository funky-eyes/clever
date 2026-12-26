package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmHeadroomUsageTest {
    @Test
    void preserveFinalNestedExtensionsWithoutCopyingEarlierUnknownsEvenWhenDurationsAreIncomplete() {
        for (boolean valid : new boolean[] {true, false}) {
            var sums = new LlmHeadroomUsage(Wire.MESSAGES);
            sums.add(JSON.readTree(
                    """
                    {"input_tokens":1,"output_tokens":1,"cache_creation_input_tokens":1,
                     "cache_creation":{"ephemeral_1h_input_tokens":%d,"previous":"private"}}
                    """
                            .formatted(valid ? 1 : 2)));
            var last = (ObjectNode)
                    JSON.readTree(
                            """
                    {"usage":{"input_tokens":2,"output_tokens":2,"cache_creation_input_tokens":2,
                    "cache_creation":{"ephemeral_5m_input_tokens":2, "vendor":{"detail":true}}}}
                    """);
            sums.apply(last);
            var details = last.at("/usage/cache_creation");
            assertThat(details.at("/vendor/detail").booleanValue()).isTrue();
            assertThat(details.has("previous")).isFalse();
            assertThat(details.has("ephemeral_1h_input_tokens")).isEqualTo(valid);
            assertThat(details.has("ephemeral_5m_input_tokens")).isEqualTo(valid);
            assertThat(last.at("/usage/cache_creation_input_tokens").longValue())
                    .isEqualTo(3);
        }
    }

    @Test
    void malformedFinalCacheExtensionCannotOverrideValidEarlierData() {
        var sums = new LlmHeadroomUsage(Wire.MESSAGES);
        sums.add(
                JSON.readTree(
                        """
                {"input_tokens":1,"output_tokens":1,"cache_creation_input_tokens":3,
                 "cache_creation":{"ephemeral_1h_input_tokens":3}}
                """));
        var last = (ObjectNode)
                JSON.readTree(
                        """
                {"usage":{"input_tokens":2,"output_tokens":2,"cache_creation":"unsupported"}}
                """);
        sums.apply(last);
        assertThat(last.path("usage").has("cache_creation")).isFalse();
        assertThat(last.at("/usage/cache_creation_input_tokens").longValue()).isEqualTo(3);
    }

    @Test
    void timeoutIsAnIntegerInRangeRegardlessOfNewFlags() {
        var config =
                JSON.createObjectNode().put("api_base", "https://example.com").put("aggregate_usage", true);
        assertThat(LlmHeadroom.Config.parse(config.put("timeout_ms", 1)).timeoutMs())
                .isOne();
        assertThat(LlmHeadroom.Config.parse(config.put("timeout_ms", 60_000)).timeoutMs())
                .isEqualTo(60_000);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(config.put("timeout_ms", 1.2)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(config.put("timeout_ms", Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidShortDurationDoesNotAffectUnrelatedNativeCounters() {
        var sums = new LlmHeadroomUsage(Wire.MESSAGES);
        sums.add(
                JSON.readTree(
                        """
                {"input_tokens":0,"output_tokens":1,"cache_creation_input_tokens":5,
                 "cache_creation":{"ephemeral_5m_input_tokens":"5"}}
                """));
        var last = (ObjectNode)
                JSON.readTree(
                        """
                {"usage":{"input_tokens":4,"output_tokens":1,"cache_read_input_tokens":10}}
                """);
        sums.apply(last);
        assertThat(last.at("/usage/cache_read_input_tokens").longValue()).isEqualTo(10);
        assertThat(last.at("/usage/cache_creation_input_tokens").longValue()).isEqualTo(5);
        assertThat(last.path("usage").has("cache_creation")).isFalse();
    }

    @Test
    void missingDurationsForKnownWritesCannotAdvertiseAPartialCacheBreakdown() {
        var sums = new LlmHeadroomUsage(Wire.MESSAGES);
        sums.add(
                JSON.readTree(
                        """
                {"input_tokens":3,"output_tokens":1,"cache_creation_input_tokens":5}
                """));
        var last = (ObjectNode)
                JSON.readTree(
                        """
                {"usage":{"input_tokens":4,"output_tokens":1,"cache_creation_input_tokens":2,
                "cache_creation":{"ephemeral_5m_input_tokens":2}}}
                """);
        sums.apply(last);
        assertThat(last.at("/usage/cache_creation_input_tokens").longValue()).isEqualTo(7);
        assertThat(last.path("usage").has("cache_creation")).isFalse();
    }

    @Test
    void onlyOptedInReversibleTurnsGetFreshRoutingKeysOrPlainFunctionBridges() {
        var input = JSON.createObjectNode()
                .put("api_base", "https://example.com")
                .put("bridge_retrieval", true)
                .put("affinity_header", true);
        var inactive = LlmHeadroom.Config.parse(input);
        assertThat(inactive.permitsResponsesBridge("openai", false)).isFalse();
        var config = LlmHeadroom.Config.parse(input.put("ccr_retrieval", true));
        assertThat(config.newAffinity(false)).isNull();
        assertThat(config.newAffinity(true)).isNotNull().isNotEqualTo(config.newAffinity(true));
        assertThat(config.permitsResponsesBridge("openai", false)).isTrue();
        assertThat(config.permitsResponsesBridge("anthropic", false)).isTrue();
        assertThat(config.permitsResponsesBridge("anthropic", true)).isFalse();
        assertThat(config.permitsResponsesBridge("bedrock", false)).isFalse();
        var legacy = new LlmHeadroom.Config("https://example.com", 1000, true, true);
        assertThat(legacy.permitsResponsesBridge("openai", false)).isFalse();
        assertThat(legacy.newAffinity(true)).isNull();
    }

    @Test
    void normalizesSeparatelyReportedReasoningOnlyWhereProvedForThatRound() {
        var sums = new LlmHeadroomUsage(Wire.RESPONSES);
        var first = (ObjectNode)
                JSON.readTree(
                        """
                {"input_tokens":3,"output_tokens":2,"total_tokens":9,
                 "output_tokens_details":{"reasoning_tokens":4},"input_tokens_details":{"cached_tokens":0},
                 "extra":"first-round only"}
                """);
        sums.add(first);
        var last = (ObjectNode)
                JSON.readTree(
                        """
                {"usage":{"input_tokens":6,"output_tokens":4,"total_tokens":10,
                 "output_tokens_details":{"reasoning_tokens":3},"input_tokens_details":{"cache_write_tokens":1}}}
                """);
        sums.apply(last);
        assertThat(JSON.readTree(last.path("usage").toString()))
                .isEqualTo(
                        JSON.readTree(
                                """
                {"input_tokens":9,"output_tokens":10,"total_tokens":19,
                 "output_tokens_details":{"reasoning_tokens":7},
                 "input_tokens_details":{"cached_tokens":0,"cache_write_tokens":1}}
                """));
        assertThat(first.path("output_tokens").longValue()).isEqualTo(2);
        assertThat(first.has("extra")).isTrue();
    }

    @Test
    void preservesFinalMessagesMetadataWithoutLeakingEarlierExtensionsOrInventingOptionalDetails() {
        var sums = new LlmHeadroomUsage(Wire.MESSAGES);
        sums.add(
                JSON.readTree(
                        """
                {"input_tokens":5,"output_tokens":0,"service_tier":"earlier","unknown":"earlier",
                 "cache_creation_input_tokens":2,"cache_creation":{"ephemeral_1h_input_tokens":2}}
                """));
        var last = (ObjectNode)
                JSON.readTree(
                        """
                {"usage":{"input_tokens":2,"output_tokens":1,"service_tier":"final"}}
                """);
        sums.apply(last);
        assertThat(JSON.readTree(last.path("usage").toString()))
                .isEqualTo(
                        JSON.readTree(
                                """
                {"input_tokens":7,"output_tokens":1,"service_tier":"final","cache_creation_input_tokens":2,
                 "cache_creation":{"ephemeral_1h_input_tokens":2}}
                """));
    }

    @Test
    void malformedOrInconsistentCacheDurationsCannotBecomeAnAggregate() {
        for (var malformed : new String[] {"-2", "1.5", "3", "\"2\""}) {
            var sums = new LlmHeadroomUsage(Wire.MESSAGES);
            sums.add(JSON.readTree(
                    """
                    {"input_tokens":0,"output_tokens":1,"cache_creation_input_tokens":2,
                     "cache_creation":{"ephemeral_1h_input_tokens":%s}}
                    """
                            .formatted(malformed)));
            var last = (ObjectNode)
                    JSON.readTree(
                            """
                    {"usage":{"input_tokens":1,"output_tokens":1,"cache_creation_input_tokens":2,
                     "cache_creation":{"ephemeral_5m_input_tokens":2}}}
                    """);
            sums.apply(last);
            assertThat(last.path("usage").has("cache_creation")).isFalse();
            assertThat(last.at("/usage/cache_creation_input_tokens").longValue())
                    .isEqualTo(4);
        }
    }

    @Test
    void missingUsageNeverLooksLikeAFullyReportedTotal() {
        var valid = JSON.readTree(
                """
                {"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}
                """);
        var absent = JSON.createObjectNode().path("usage");
        for (boolean first : new boolean[] {true, false}) {
            var sums = new LlmHeadroomUsage(Wire.CHAT);
            sums.add(first ? absent : valid);
            sums.add(valid);
            var last = JSON.createObjectNode().put("id", "final");
            if (first) last.set("usage", valid);
            sums.apply(last);
            assertThat(last.has("usage")).isFalse();
            assertThat(last.path("id").textValue()).isEqualTo("final");
        }
    }

    @Test
    void overflowNeverWrapsOrExposesInternalCounts() {
        var sums = new LlmHeadroomUsage(Wire.CHAT);
        sums.add(
                JSON.readTree(
                        """
                {"prompt_tokens":9223372036854775807,"completion_tokens":0,"total_tokens":9223372036854775807}
                """));
        var last = (ObjectNode)
                JSON.readTree(
                        """
                {"usage":{"prompt_tokens":0,"completion_tokens":1,"total_tokens":1}}
                """);
        assertThatThrownBy(() -> sums.apply(last)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void olderPoliciesKeepFinalRoundUsageAndExplicitAggregationSurvivesPersistence() {
        var input =
                JSON.createObjectNode().put("api_base", "https://example.com").put("ccr_retrieval", true);
        var legacy = LlmHeadroom.Config.parse(input);
        assertThat(legacy.toJson().has("aggregate_usage")).isFalse();
        assertThat(legacy).isEqualTo(new LlmHeadroom.Config("https://example.com", 60_000, false, true));
        assertThat(LlmHeadroom.Config.parse(input.put("aggregate_usage", false)))
                .isEqualTo(legacy);
        var aggregate = LlmHeadroom.Config.parse(input.put("aggregate_usage", true));
        assertThat(aggregate.toJson().path("aggregate_usage").booleanValue()).isTrue();
        assertThat(LlmHeadroom.Config.parse(aggregate.toJson())).isEqualTo(aggregate);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bridge_retrieval", "affinity_header"})
    void additionalRelaysAndAffinityAreExplicitAndIndependentlyPersisted(String key) {
        var input =
                JSON.createObjectNode().put("api_base", "https://example.com").put("ccr_retrieval", true);
        var legacy = LlmHeadroom.Config.parse(input);
        assertThat(legacy.toJson().has(key)).isFalse();
        assertThat(LlmHeadroom.Config.parse(input.put(key, false))).isEqualTo(legacy);
        var enabled = LlmHeadroom.Config.parse(input.put(key, true));
        assertThat(enabled.toJson().path(key).booleanValue()).isTrue();
        assertThat(LlmHeadroom.Config.parse(enabled.toJson())).isEqualTo(enabled);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(input.put(key, "false")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(input.putNull(key)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "0", "[]", "{}", "\"true\""})
    void refusesNonBooleanUsageConfiguration(String value) {
        var input = JSON.createObjectNode()
                .put("api_base", "https://example.com")
                .set("aggregate_usage", JSON.readTree(value));
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(input)).isInstanceOf(IllegalArgumentException.class);
    }
}
