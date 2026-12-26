package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmHeadroomUsageTest {
    @Test
    void exactTotalsDoNotTurnReportedTokensIntoEstimates() throws Exception {
        for (var wire : java.util.List.of(Wire.CHAT, Wire.RESPONSES)) {
            for (int n : new int[] {0, 10}) {
                var response = JSON.createObjectNode();
                var usage = response.putObject("usage")
                        .put(wire == Wire.CHAT ? "prompt_tokens" : "input_tokens", n)
                        .put(wire == Wire.CHAT ? "completion_tokens" : "output_tokens", n);
                var turn = new LlmHeadroomEstimates();
                var counts = new LlmUsageStore.Counts(n, n, 0L, 2L * n);
                LlmUsageAttempt.withRoute(null, null, "openai", null, turn, () -> {
                    var complete = LlmHeadroomEstimates.complete(
                            wire,
                            JSON.writeValueAsBytes(JSON.createObjectNode()),
                            JSON.writeValueAsBytes(response),
                            false);
                    var result = OpenAiChatJson.object(complete);
                    assertThat(result.at("/usage/total_tokens").longValue()).isEqualTo(2L * n);
                    assertThat(turn.estimated()).isFalse();
                    assertThat(LlmHeadroomEstimates.metered(counts)).isSameAs(counts);
                    assertThat(LlmHeadroomEstimates.forRelay(turn, result)).isSameAs(result);
                    return null;
                });
                usage.put(wire == Wire.CHAT ? "prompt_tokens" : "input_tokens", Long.MAX_VALUE)
                        .put(wire == Wire.CHAT ? "completion_tokens" : "output_tokens", 1);
                assertThatThrownBy(() -> turn.fill(wire, JSON.createObjectNode(), response, false))
                        .isInstanceOf(OpenAiApi.Failure.class);
                assertThat(turn.estimated()).isFalse();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void noOutputIsNeededForInputOnlyEstimation(Wire wire) {
        var request = JSON.createObjectNode().put("model", "gpt-test");
        request.putArray(wire.history).addObject().put("role", "user").put("content", "hi");
        var response = JSON.createObjectNode();
        String in = wire == Wire.CHAT ? "prompt_tokens" : "input_tokens";
        String out = wire == Wire.CHAT ? "completion_tokens" : "output_tokens";
        var usage = response.putObject("usage").put(out, 0);
        if (wire == Wire.CHAT)
            response.putArray("choices").addObject().putObject("message").put("content", "");
        else
            response.putArray(wire == Wire.MESSAGES ? "content" : "output")
                    .addObject()
                    .put("type", "audio");
        var turn = new LlmHeadroomEstimates();
        assertThat(turn.fill(wire, request, response, false)).isTrue();
        assertThat(usage.path(in).longValue()).isPositive();
        assertThat(usage.path(out).longValue()).isZero();
        assertThat(turn.estimated()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void reportedMediaInputIsPreservedForOutputOnlyEstimation(Wire wire) {
        var request = JSON.createObjectNode().put("model", "gpt-test");
        request.putArray(wire.history)
                .addObject()
                .put("role", "user")
                .putArray("content")
                .addObject()
                .put("type", wire == Wire.CHAT ? "image_url" : "image");
        var response = JSON.createObjectNode();
        String in = wire == Wire.CHAT ? "prompt_tokens" : "input_tokens";
        String out = wire == Wire.CHAT ? "completion_tokens" : "output_tokens";
        var turn = new LlmHeadroomEstimates();
        var usage = response.putObject("usage").put(in, 51);
        if (wire == Wire.CHAT)
            response.putArray("choices").addObject().putObject("message").put("content", "hi");
        else
            response.putArray(wire == Wire.MESSAGES ? "content" : "output")
                    .addObject()
                    .put("type", "text")
                    .put("text", "hi");
        assertThat(turn.fill(wire, request, response, false)).isTrue();
        assertThat(usage.path(in).longValue()).isEqualTo(51);
        assertThat(usage.path(out).longValue()).isPositive();
        assertThat(turn.estimated()).isTrue();
    }

    @Test
    void nestedOrdinaryDispatchDoesNotInheritTheOuterRetrievalEstimate() throws Exception {
        var turn = new LlmHeadroomEstimates();
        var request = JSON.writeValueAsBytes(
                JSON.readTree(
                        """
                {"model":"gpt-test","messages":[{"role":"user","content":"hello"}]}
                """));
        var reply = JSON.writeValueAsBytes(
                JSON.readTree("""
                {"choices":[{"message":{"content":"answer"}}]}
                """));
        var counts = new LlmUsageStore.Counts(10, 6, 0L, 16);
        LlmUsageAttempt.withRoute(null, null, "openai", null, turn, () -> {
            var measured = LlmHeadroomEstimates.complete(Wire.CHAT, request, reply, false);
            assertThat(JSON.readTree(measured).has("usage")).isTrue();
            assertThat(LlmHeadroomEstimates.metered(counts).estimated()).isTrue();
            LlmUsageAttempt.withRoute(null, null, "openai", () -> {
                assertThat(LlmHeadroomEstimates.complete(Wire.CHAT, request, reply, false))
                        .isSameAs(reply);
                assertThat(LlmHeadroomEstimates.metered(counts)).isSameAs(counts);
                return true;
            });
            assertThat(LlmHeadroomEstimates.metered(counts).estimated()).isTrue();
            return null;
        });
        LlmUsageAttempt.withRoute(null, null, "openai", null, turn, () -> {
            assertThat(LlmHeadroomEstimates.metered(counts)).isSameAs(counts);
            assertThat(turn.estimated()).isTrue();
            return null;
        });
        assertThat(LlmHeadroomEstimates.complete(Wire.CHAT, request, reply, false))
                .isSameAs(reply);
        assertThat(LlmHeadroomEstimates.metered(counts)).isSameAs(counts);
    }

    @Test
    void estimatesUseOnlyTheCurrentWireRequestAndFailClosedOnAmbiguousCounts() {
        var prompt = JSON.createObjectNode().put("model", "gpt-test");
        prompt.putArray("messages").addObject().put("role", "user").put("content", "hello");
        var answer = JSON.createObjectNode();
        answer.putArray("choices").addObject().putObject("message").put("content", "answer");
        var chat = LlmUsageEstimator.chat(prompt, "gpt-test", false);
        chat.observe(answer.at("/choices/0/message"));
        var estimate = new LlmHeadroomEstimates();
        assertThat(estimate.fill(Wire.CHAT, prompt, answer, false)).isTrue();
        assertThat(answer.at("/usage/prompt_tokens").longValue())
                .isEqualTo(chat.counts().input());
        assertThat(answer.at("/usage/completion_tokens").longValue())
                .isEqualTo(chat.counts().output());
        assertThat(answer.at("/usage/total_tokens").longValue())
                .isEqualTo(chat.counts().total());
        assertThat(estimate.fill(Wire.CHAT, prompt, answer, false)).isFalse();
        var usage = answer.putObject("usage").put("prompt_tokens", 0).put("completion_tokens", 0);
        assertThat(estimate.fill(Wire.CHAT, prompt, answer, false)).isTrue();
        assertThat(usage.path("total_tokens").longValue()).isZero();
        answer.putObject("usage").put("prompt_tokens", 0);
        assertThat(estimate.fill(Wire.CHAT, prompt, answer, false)).isTrue();
        assertThat(answer.at("/usage/prompt_tokens").longValue()).isZero();
        assertThat(answer.at("/usage/completion_tokens").longValue())
                .isEqualTo(chat.counts().output());
        answer.putObject("usage").put("total_tokens", 100).put("completion_tokens", 0);
        assertThatThrownBy(() -> estimate.fill(Wire.CHAT, prompt, answer, false))
                .isInstanceOf(OpenAiApi.Failure.class);
        answer.put("usage", "not-an-object");
        assertThatThrownBy(() -> estimate.fill(Wire.CHAT, prompt, answer, false))
                .isInstanceOf(OpenAiApi.Failure.class);
        answer.remove("usage");
        prompt.putArray("messages").addObject().put("content", "a".repeat(70000));
        assertThatThrownBy(() -> estimate.fill(Wire.CHAT, prompt, answer, false))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void nativeEstimatesRespectWireFieldsProviderZeroesAndBounds() {
        var estimate = new LlmHeadroomEstimates();
        for (var wire : java.util.List.of(Wire.MESSAGES, Wire.RESPONSES)) {
            String out = wire == Wire.MESSAGES ? "content" : "output";
            var request = JSON.createObjectNode().put("model", "vendor");
            request.putArray(wire.history).addObject().put("role", "user").put("content", "short");
            request.put("instructions", "a");
            request.put("system", "b");
            request.putArray("tools");
            var answer = JSON.createObjectNode();
            answer.putArray(out).addObject().put("type", "text").put("text", "answer");
            answer.putObject("usage").put("output_tokens", 0);
            assertThat(estimate.fill(wire, request, answer, false)).isTrue();
            long first = answer.at("/usage/input_tokens").longValue();
            assertThat(first).isPositive();
            assertThat(answer.at("/usage/output_tokens").longValue()).isZero();
            assertThat(answer.path("usage").has("total_tokens")).isEqualTo(wire == Wire.RESPONSES);
            assertThat(estimate.fill(wire, request, answer, false)).isFalse();
            answer.remove("usage");
            request.withArrayProperty(wire.history).addObject().put("content", "a".repeat(1000));
            assertThat(estimate.fill(wire, request, answer, false)).isTrue();
            assertThat(answer.at("/usage/input_tokens").longValue()).isGreaterThan(first);
            assertThat(answer.at("/usage/output_tokens").longValue()).isPositive();
            answer.remove("usage");
            answer.put(out, "x".repeat(70000));
            assertThatThrownBy(() -> estimate.fill(wire, request, answer, false))
                    .isInstanceOf(OpenAiApi.Failure.class);
            request.put(wire.history, "x".repeat(70000));
            assertThatThrownBy(() -> estimate.fill(wire, request, answer, false))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void nativeCountersNeverTreatMediaBytesAsTextTokens() {
        var estimate = new LlmHeadroomEstimates();
        for (var wire : java.util.List.of(Wire.MESSAGES, Wire.RESPONSES)) {
            var types = wire == Wire.MESSAGES
                    ? java.util.List.of("image", "document")
                    : java.util.List.of("input_image", "input_file", "input_audio");
            for (var type : types) {
                var request = JSON.createObjectNode().put("model", "vendor");
                var content = request.putArray(wire.history)
                        .addObject()
                        .put("role", "user")
                        .putArray("content");
                content.addObject().put("type", "text").put("text", "plain");
                content.addObject()
                        .put("type", type)
                        .putObject("source")
                        .put("type", "base64")
                        .put("data", "ZmFrZQ==");
                var answer = JSON.createObjectNode();
                answer.putArray(wire == Wire.MESSAGES ? "content" : "output")
                        .addObject()
                        .put("type", "text")
                        .put("text", "text");
                assertThatThrownBy(() -> estimate.fill(wire, request, answer, false))
                        .as(type)
                        .isInstanceOf(OpenAiApi.Failure.class);
                var reported = answer.putObject("usage").put("input_tokens", 17).put("output_tokens", 3);
                if (wire == Wire.RESPONSES) reported.put("total_tokens", 20);
                assertThat(estimate.fill(wire, request, answer, false)).isFalse();
            }
        }
    }

    @Test
    void exactRetrievalReuseNeedsACallerScopedTtlAndAggregatedUsage() {
        var raw = JSON.createObjectNode().put("api_base", "https://example.com").put("cache_retrieval", true);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(raw)).isInstanceOf(IllegalArgumentException.class);
        raw.put("ccr_retrieval", true);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(raw)).isInstanceOf(IllegalArgumentException.class);
        raw.put("aggregate_usage", true);
        var config = LlmHeadroom.Config.parse(raw);
        assertThat(config.toJson().path("cache_retrieval").booleanValue()).isTrue();
        assertThat(LlmHeadroom.Config.parse(config.toJson())).isEqualTo(config);
        var headroom = new LlmHeadroom.Policy(config, "test-key");
        assertThatThrownBy(() -> new LlmRegistry.ChatPolicy(1, null, 0, null, null, null, null, null, headroom))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmRegistry.ChatPolicy(
                        1,
                        null,
                        10,
                        null,
                        null,
                        null,
                        null,
                        null,
                        headroom,
                        LlmRegistry.CacheBackend.MEMORY,
                        LlmRegistry.CacheScope.TEAM))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmRegistry.ChatPolicy(
                        1, null, 10, null, null, new LlmSemanticChatCache.Settings("embed", 0.8), null, null, headroom))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new LlmRegistry.ChatPolicy(1, null, 1, null, null, null, null, null, headroom).cacheTtlSeconds())
                .isOne();
        assertThat(LlmHeadroom.Config.parse(raw.put("cache_retrieval", false))
                        .toJson()
                        .has("cache_retrieval"))
                .isFalse();
    }

    @Test
    void estimationRequiresAnExplicitReversibleAggregatePolicy() {
        var base = JSON.createObjectNode().put("api_base", "https://example.com");
        var key = "estimate_missing_usage";
        for (String bad : java.util.List.of("1", "null", "\"true\"", "[]", "{}")) {
            base.set(key, JSON.readTree(bad));
            assertThatThrownBy(() -> LlmHeadroom.Config.parse(base)).isInstanceOf(IllegalArgumentException.class);
        }
        base.put(key, true);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(base)).isInstanceOf(IllegalArgumentException.class);
        base.put("aggregate_usage", true);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(base)).isInstanceOf(IllegalArgumentException.class);
        base.put("aggregate_usage", false).put("ccr_retrieval", true);
        assertThatThrownBy(() -> LlmHeadroom.Config.parse(base)).isInstanceOf(IllegalArgumentException.class);
        base.put("aggregate_usage", true);
        var enabled = LlmHeadroom.Config.parse(base);
        assertThat(enabled.toJson().path(key).booleanValue()).isTrue();
        assertThat(LlmHeadroom.Config.parse(enabled.toJson())).isEqualTo(enabled);
        assertThat(LlmHeadroom.Config.parse(base.put(key, false)).toJson().has(key))
                .isFalse();
    }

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
