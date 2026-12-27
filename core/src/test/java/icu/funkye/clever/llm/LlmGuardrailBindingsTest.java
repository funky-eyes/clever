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
    void bindingForTextProtocolsAcceptsOnlyBoundedWholeContentBlocking() {
        var config = LlmScreeningServiceTest.policy("custom")
                .put("include_model", true)
                .put("credential", "private-key");
        String template =
                """
                {"definitions":[{"id":"inspect","external":%s}],
                 "bindings":[{"guardrail_id":"inspect","scope":"deployment","surface":"messages"}]}
                """;
        String valid = template.formatted(config);
        var rules = LlmGuardrailBindings.parse(valid);
        assertThat(rules.resolve(
                        LlmGuardrailBindings.Surface.MESSAGES,
                        LlmGuardrailBindings.Context.model("model", "team", "caller", List.of())))
                .hasSize(1)
                .allSatisfy(rule -> assertThat(rule.toString()).doesNotContain("private-key"));
        for (String surface : List.of("chat", "realtime", "fun_asr", "passthrough", "mcp")) {
            assertThatThrownBy(() -> LlmGuardrailBindings.parse(valid.replace("\"messages\"", "\"" + surface + "\"")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var invalid : List.of(
                config.deepCopy().putNull("credential"),
                config.deepCopy().put("credential", "x\ny"),
                config.deepCopy().put("action", "redact"),
                config.deepCopy().put("input_messages", "latest_turn"),
                config.deepCopy().put("include_model", 3),
                config.deepCopy().put("credential", true))) {
            assertThatThrownBy(() -> LlmGuardrailBindings.parse(template.formatted(invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasNoCause()
                    .hasMessageNotContaining("private-key");
        }
    }

    @Test
    void externalDefinitionsAreBoundedAndKeepTheirCredentialsOutOfDiagnostics() {
        String template =
                """
                {"definitions":[{"id":"inspect","external":%s}],
                 "bindings":[{"guardrail_id":"inspect","scope":"deployment","surface":"responses"}]}
                """;
        var custom = LlmScreeningServiceTest.policy("custom");
        for (String invalid : List.of(
                "null",
                "false",
                "[]",
                custom.toString(),
                custom.deepCopy().put("credential", "").toString(),
                LlmScreeningServiceTest.policy("bedrock")
                        .put("credential", "not-a-service-key\n")
                        .toString())) {
            assertThatThrownBy(() -> LlmGuardrailBindings.parse(template.formatted(invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasNoCause()
                    .hasMessageNotContaining("service-key");
        }
        String presidio =
                """
                {"endpoint":"https://scan.example.org/analyze","mode":"enforce","language":"en",
                 "direction":"output","action":"block","timeout_ms":400,"entities":["EMAIL_ADDRESS"]}
                """;
        var rules = LlmGuardrailBindings.parse(template.formatted(presidio));
        var definitions = rules.resolve(
                LlmGuardrailBindings.Surface.RESPONSES,
                LlmGuardrailBindings.Context.model("model", "team", "caller", List.of()));
        assertThat(definitions.getFirst().external().credential()).isNull();
        var scope = new LlmChatGuardrails.Scope(definitions, null, null);
        assertThat(scope.applies(LlmChatGuardrails.Direction.INPUT)).isFalse();
        assertThat(scope.enforcesOutput()).isTrue();
        assertThat(scope.toString()).doesNotContain("scan.example.org");
        var set = OpenAiChatJson.JSON.createObjectNode();
        set.putArray("bindings");
        var rows = set.putArray("definitions");
        for (int i = 0; i < 4; i++) {
            rows.addObject()
                    .put("id", "guard-" + i)
                    .set("external", custom.deepCopy().put("credential", "key-" + i));
        }
        LlmGuardrailBindings.parse(set.toString());
        rows.addObject().put("id", "extra").set("external", custom.deepCopy().put("credential", "private-key"));
        assertThatThrownBy(() -> LlmGuardrailBindings.parse(set.toString()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("private-key");
    }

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
    void exclusionWinsOverAllPositiveBindingsAndAFlatTagRequiresTheExactPair() {
        var config =
                """
                {"definitions":[
                  {"id":"region","local":%s,"exclude":[
                    {"scope":"caller","scope_id":"skip"},
                    {"scope":"model","scope_id":"archived"},
                    {"scope":"model_tag","scope_id":"tier=internal"}]},
                  {"id":"always","local":%s},
                  {"id":"peer","local":%s}],
                 "bindings":[
                  {"guardrail_id":"region","scope":"deployment","priority":-20},
                  {"guardrail_id":"always","scope":"team","scope_id":"t","priority":2},
                  {"guardrail_id":"region","scope":"model_tag","scope_id":"region=eu","priority":5},
                  {"guardrail_id":"peer","scope":"team","scope_id":"t","priority":2},
                  {"guardrail_id":"region","scope":"caller","scope_id":"skip","priority":999}]}
                """
                        .formatted(LOCAL, LOCAL, LOCAL);
        var binding = LlmGuardrailBindings.parse(config);
        for (var caller : List.of("skip", "other")) {
            var enabled = binding.resolve("model", "t", caller, List.of("region=eu"));
            assertThat(enabled)
                    .extracting(LlmGuardrailBindings.Definition::id)
                    .containsExactlyElementsOf(
                            caller.equals("skip") ? List.of("always", "peer") : List.of("region", "always", "peer"));
            assertThat(binding.resolve("archived", "t", caller, List.of("region=eu")))
                    .extracting(LlmGuardrailBindings.Definition::id)
                    .containsExactly("always", "peer");
            assertThat(binding.resolve("model", "t", caller, List.of("region=eu", "tier=internal")))
                    .extracting(LlmGuardrailBindings.Definition::id)
                    .containsExactly("always", "peer");
        }
        assertThat(binding.resolve("model", "t", "other", List.of("region=EU", "tier=Internal")))
                .extracting(LlmGuardrailBindings.Definition::id)
                .containsExactly("always", "peer", "region");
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
    void onlyOneGuardrailEngineCanBeSelectedAndSemanticRulesKeepTheirDirection() {
        for (String definition : List.of(
                "{\"id\":\"rule\"}",
                "{\"id\":\"rule\",\"semantic\":{},\"external\":{}}",
                "{\"id\":\"rule\",\"local\":{},\"external\":{}}")) {
            assertThatThrownBy(
                            () -> LlmGuardrailBindings.parse("{\"definitions\":[" + definition + "],\"bindings\":[]}"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var settings = LlmSemanticGuardrail.Settings.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"embedding_model_id":"embed","mode":"monitor","direction":"output","deny_examples":["blocked"]}
                """));
        var definition = new LlmGuardrailBindings.Definition("rule", null, settings, List.of());
        var scope = new LlmChatGuardrails.Scope(List.of(definition), null, null);
        assertThat(scope.applies(LlmChatGuardrails.Direction.INPUT)).isFalse();
        assertThat(scope.applies(LlmChatGuardrails.Direction.OUTPUT)).isTrue();
        assertThat(scope.enforcesOutput()).isFalse();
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
    void mediaRulesRejectUnsupportedDirectionsAndSemanticBackends() {
        for (String surface : List.of(
                "speech",
                "image_generation",
                "image_editing",
                "embeddings",
                "batches",
                "fine_tuning",
                "audio_transcription",
                "audio_translation")) {
            String selector = "\"scope\":\"deployment\",\"surface\":\"" + surface + "\"";
            var settings = catalog(LOCAL, selector);
            assertThat(LlmGuardrailBindings.parse(settings)).isNotNull();
            var semantic = settings.replace("\"local\"", "\"semantic\"")
                    .replace(
                            "\"rules\":[{\"direction\":\"input\",\"action\":\"block\",\"literal\":\"test word\"}]",
                            "\"direction\":\"input\",\"embedding_model_id\":\"embed\",\"deny_examples\":[\"secret\"]");
            var permitted = LlmGuardrailBindings.parse(
                    semantic.replace(selector, "\"scope\":\"deployment\",\"surface\":\"messages\""));
            assertThat(permitted.resolve(
                            LlmGuardrailBindings.Surface.MESSAGES,
                            LlmGuardrailBindings.Context.model("m", "team", "caller", List.of())))
                    .hasSize(1)
                    .allSatisfy(rule -> assertThat(rule.semantic()).isNotNull());
            assertThatThrownBy(() -> LlmGuardrailBindings.parse(semantic)).isInstanceOf(IllegalArgumentException.class);
            for (String direction : List.of("both", "output")) {
                String output = settings.replace("\"input\"", "\"" + direction + "\"");
                if (surface.startsWith("audio_"))
                    assertThat(LlmGuardrailBindings.parse(output)).isNotNull();
                else
                    assertThatThrownBy(() -> LlmGuardrailBindings.parse(output))
                            .isInstanceOf(IllegalArgumentException.class);
            }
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

    @Test
    void videoAcceptsOnlyExplicitLocalPromptPoliciesAndResolvesRegistrationSelectors() {
        String selector = "\"scope\":\"deployment\",\"surface\":\"video\"";
        var catalog = LlmGuardrailBindings.parse(
                """
                {"definitions":[
                   {"id":"chat","local":%s},
                   {"id":"approved","local":%s,"exclude":[{"scope":"caller","scope_id":"exempt"}]},
                   {"id":"specific","local":%s}],
                 "bindings":[
                   {"guardrail_id":"chat","scope":"deployment"},
                   {"guardrail_id":"approved","surface":"video","scope":"model_tag","scope_id":"approved"},
                   {"guardrail_id":"specific","surface":"video","scope":"model","scope_id":"registered-id","priority":1}]}
                """
                        .formatted(LOCAL, LOCAL, LOCAL));
        var surface = LlmGuardrailBindings.Surface.VIDEO;
        var context = LlmGuardrailBindings.Context.model("registered-id", "team", "caller", List.of("approved"));
        assertThat(catalog.resolve(surface, context))
                .extracting(LlmGuardrailBindings.Definition::id)
                .containsExactly("specific", "approved");
        assertThat(catalog.resolve(
                        surface, LlmGuardrailBindings.Context.model("wrong", "team", "exempt", List.of("approved"))))
                .isEmpty();
        assertThat(catalog.resolve(LlmGuardrailBindings.Surface.CHAT, context))
                .extracting(LlmGuardrailBindings.Definition::id)
                .containsExactly("chat");
        for (String unsupported : List.of(
                catalog(LOCAL.replace("\"input\"", "\"output\""), selector),
                catalog(LOCAL.replace("\"input\"", "\"both\""), selector),
                catalog(LOCAL.replace("\"rules\"", "\"input_messages\":\"latest_turn\",\"rules\""), selector),
                catalog(LOCAL.replace("\"literal\"", "\"input_messages\":\"latest_turn\",\"literal\""), selector),
                catalog(LOCAL.replace("\"literal\"", "\"join_messages\":true,\"literal\""), selector),
                catalog(LOCAL, selector.replace("deployment", "mcp_server") + ",\"scope_id\":\"x\""),
                """
                {"definitions":[{"id":"rule","semantic":{"embedding_model_id":"embed","mode":"enforce",
                  "direction":"input","deny_examples":["private"]}}],
                 "bindings":[{"guardrail_id":"rule",%s}]}
                """
                        .formatted(selector))) {
            assertThatThrownBy(() -> LlmGuardrailBindings.parse(unsupported))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS configuration.")
                    .hasNoCause();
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
