package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmGuardrailBindingsTest {
    private static final String LOCAL =
            """
            {"mode":"enforce","rules":[{"direction":"input","action":"block","literal":"test word"}]}
            """;

    @Test
    void matchesAuthoritativeSelectorsWithPriorityStableTiesAndExclusions() {
        var binding = LlmGuardrailBindings.parse(
                """
                {"definitions":[
                  {"id":"global","local":%s},
                  {"id":"team","local":%s,"exclude":[{"scope":"caller","scope_id":"exempt"}]},
                  {"id":"tag","local":%s},
                  {"id":"model","local":%s},
                  {"id":"caller","local":%s}],
                 "bindings":[
                  {"guardrail_id":"global","scope":"deployment"},
                  {"guardrail_id":"model","scope":"model","scope_id":"alias"},
                  {"guardrail_id":"tag","scope":"model_tag","scope_id":"classified"},
                  {"guardrail_id":"team","scope":"team","scope_id":"t"},
                  {"guardrail_id":"global","scope":"model","scope_id":"alias","priority":1},
                  {"guardrail_id":"caller","scope":"caller","scope_id":"principal"},
                  {"guardrail_id":"global","scope":"caller","scope_id":"principal"}]}
                """
                        .formatted(LOCAL, LOCAL, LOCAL, LOCAL, LOCAL));
        assertThat(binding.resolve("alias", "t", "principal", List.of("classified")))
                .extracting(LlmGuardrailBindings.Definition::id)
                .containsExactly("global", "caller", "team", "model", "tag");
        assertThat(binding.resolve("other", "t", "exempt", List.of()))
                .extracting(LlmGuardrailBindings.Definition::id)
                .containsExactly("global");
        assertThat(binding.resolve("other", "outside", "stranger", List.of("classified")))
                .extracting(LlmGuardrailBindings.Definition::id)
                .containsExactly("tag", "global");
    }

    @Test
    void rejectsAmbiguousOrUnsupportedStartupConfigurationWithoutEchoingValues() {
        for (String value : List.of(
                "",
                "{} trailing",
                "{\"definitions\":[],\"bindings\":[],\"bindings\":[]}",
                "{\"definitions\":[],\"bindings\":[{\"guardrail_id\":\"unknown\",\"scope\":\"deployment\"}]}",
                "{\"definitions\":[{\"id\":\"x\",\"local\":%s},{\"id\":\"x\",\"local\":%s}],\"bindings\":[]}"
                        .formatted(LOCAL, LOCAL),
                catalog(LOCAL, "\"scope\":\"deployment\",\"scope_id\":\"x\""),
                catalog(LOCAL, "\"scope\":\"caller\""),
                catalog(LOCAL, "\"scope\":\"model_tag\",\"scope_id\":\"a,b\""),
                catalog(LOCAL, "\"scope\":\"unknown\""),
                catalog(LOCAL, "\"scope\":\"team\",\"scope_id\":\"x\",\"priority\":true"),
                catalog(
                        LOCAL.replace("test word", "private-startup-example").replace("literal", "unknown"),
                        "\"scope\":\"deployment\""))) {
            assertThatThrownBy(() -> LlmGuardrailBindings.parse(value))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS configuration.")
                    .hasNoCause();
        }
        assertThat(LlmGuardrailBindings.parse(null).resolve("m", "t", "c", List.of()))
                .isEmpty();
    }

    @Test
    void semanticPolicyValidatesPhaseFailureFlagsExamplesAndThresholds() {
        var json = OpenAiChatJson.JSON.readTree(
                """
                {"embedding_model_id":"embed","mode":"enforce","direction":"both",
                 "input_messages":"latest_turn","deny_examples":["example-secret"],"output_fail_open":true}
                """);
        var settings = LlmSemanticGuardrail.Settings.parse(json);
        assertThat(settings.applies(LlmChatGuardrails.Direction.INPUT)).isTrue();
        assertThat(settings.inputMessages()).isEqualTo(LlmChatGuardrails.InputMessages.LATEST_TURN);
        assertThat(settings.failsOpen(LlmChatGuardrails.Direction.INPUT)).isFalse();
        assertThat(settings.failsOpen(LlmChatGuardrails.Direction.OUTPUT)).isTrue();
        assertThat(settings.denyThreshold()).isEqualTo(0.85);
        assertThat(settings.timeoutMs()).isEqualTo(1000);
        assertThat(settings.toString()).doesNotContain("example-secret");
        var base = (tools.jackson.databind.node.ObjectNode) json;
        for (var invalid : List.of(
                base.deepCopy().put("output_fail_open", "true"),
                base.deepCopy().put("mode", "ignore"),
                base.deepCopy().put("allow_threshold", 1.01),
                base.deepCopy().put("deny_threshold", "0.9"),
                base.deepCopy().put("timeout_ms", 1001),
                base.deepCopy().put("timeout_ms", 200.5),
                base.deepCopy().put("unexpected", "secret"),
                base.deepCopy().putNull("deny_examples"))) {
            assertThatThrownBy(() -> LlmSemanticGuardrail.Settings.parse(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid Chat semantic guardrail.");
        }
    }

    @Test
    void websocketBindingsRequireAnExplicitSurfaceAndUseVerifiedRegistrationSelectors() {
        var context = LlmGuardrailBindings.Context.model("m", "t", "c", List.of("approved"));
        for (String surface : List.of("realtime", "fun_asr")) {
            var bindings = LlmGuardrailBindings.parse(
                    """
                    {"definitions":[
                      {"id":"chat","local":%s},
                      {"id":"all","local":%s,"exclude":[{"scope":"caller","scope_id":"other"}]},
                      {"id":"scoped","local":%s}],
                     "bindings":[
                      {"guardrail_id":"chat","scope":"deployment"},
                      {"guardrail_id":"all","scope":"deployment","surface":"%s"},
                      {"guardrail_id":"scoped","scope":"model_tag","scope_id":"approved","surface":"%s"},
                      {"guardrail_id":"scoped","scope":"team","scope_id":"t","surface":"%s"}]}
                    """
                            .formatted(LOCAL, LOCAL, LOCAL, surface, surface, surface));
            var selected = LlmGuardrailBindings.Surface.valueOf(surface.toUpperCase(java.util.Locale.ROOT));
            assertThat(bindings.resolve(selected, context))
                    .extracting(LlmGuardrailBindings.Definition::id)
                    .containsExactly("scoped", "all");
            assertThat(bindings.resolve(
                            selected, LlmGuardrailBindings.Context.model("m", "elsewhere", "other", List.of())))
                    .isEmpty();
            assertThat(bindings.resolve(LlmGuardrailBindings.Surface.CHAT, context))
                    .extracting(LlmGuardrailBindings.Definition::id)
                    .containsExactly("chat");
        }
    }

    @Test
    void websocketBindingsRejectChatHistorySettingsAndNeverOfferFramesToEmbeddingBackends() {
        for (String surface : List.of("realtime", "fun_asr")) {
            String selector = "\"scope\":\"deployment\",\"surface\":\"" + surface + "\"";
            String semantic =
                    """
                    {"definitions":[{"id":"rule","semantic":{"embedding_model_id":"embed","mode":"enforce",
                      "direction":"both","deny_examples":["sensitive"]}}],
                     "bindings":[{"guardrail_id":"rule",%s}]}
                    """
                            .formatted(selector);
            for (String unsupported : List.of(
                    semantic,
                    catalog(LOCAL.replace("\"rules\"", "\"input_messages\":\"latest_turn\",\"rules\""), selector),
                    catalog(LOCAL.replace("\"literal\"", "\"join_messages\":true,\"literal\""), selector),
                    catalog(LOCAL, selector.replace("deployment", "mcp_server") + ",\"scope_id\":\"x\""))) {
                assertThatThrownBy(() -> LlmGuardrailBindings.parse(unsupported))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("Invalid CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS configuration.")
                        .hasNoCause();
            }
        }
    }

    private static String catalog(String policy, String selector) {
        return """
                {"definitions":[{"id":"rule","local":%s}],
                 "bindings":[{"guardrail_id":"rule",%s}]}
                """
                .formatted(policy, selector);
    }
}
