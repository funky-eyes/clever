package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static icu.funkye.clever.llm.LlmExternalChatInspector.Config;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmScreeningServiceTest {
    static final String AZURE = "azure_content_safety";
    static final String TEXT = "azure_content_safety_text_moderation";
    static final String ALI_TEXT = "aliyun_text_moderation";
    static final String ALI_AI = "aliyun_ai_guardrail";
    static final String RESOURCE = "https://east.cognitiveservices.azure.com";
    static final String CUSTOM = "https://checks.example.org/v1/review";

    static ObjectNode policy(String kind) {
        var json = OpenAiChatJson.JSON
                .createObjectNode()
                .put("backend", kind)
                .put("direction", "both")
                .put("mode", "enforce")
                .put("action", "block")
                .put("fail_open", true)
                .put("output_fail_open", false)
                .put("timeout_ms", 1500);
        return switch (kind) {
            case AZURE, TEXT -> json.put("endpoint", RESOURCE);
            case ALI_TEXT, ALI_AI -> json.put("region", "cn-shanghai");
            case "bedrock" ->
                json.put("region", "us-east-1").put("guardrail_id", "abc12345").put("guardrail_version", "1");
            case "custom" -> json.put("endpoint", CUSTOM);
            default -> throw new AssertionError(kind);
        };
    }

    static ObjectNode openAiOptions() {
        var config = policy("custom").put("backend", "openai_moderation");
        config.remove("endpoint");
        config.putObject("moderation");
        return config;
    }

    @Test
    void explicitlyOptedInModerationKeepsTheLegacyCredentialSeparateAndRoundTrips() {
        var options = openAiOptions();
        var original = Config.parse(options);
        assertThat(original.endpoint()).isEqualTo("https://api.openai.com/v1/moderations");
        assertThat(Config.parse(original.toJson())).isEqualTo(original);
        assertThat(original.failOpen()).isTrue();
        assertThat(original.outputFailOpen()).isFalse();
        var legacy = options.deepCopy().put("direction", "input");
        legacy.remove("moderation");
        legacy.remove("output_fail_open");
        assertThat(Config.parse(legacy).credentialScope()).isNotEqualTo(original.credentialScope());
        var details = options.withObjectProperty("moderation");
        details.put("endpoint", "https://safety.example.org/v2/").put("model", "safety-v2");
        details.putObject("category_thresholds").put("self-harm/intent", 0.4).put("other_topic", 1);
        var alternate = Config.parse(options);
        assertThat(alternate.endpoint()).isEqualTo("https://safety.example.org/v2/moderations");
        assertThat(alternate.credentialScope()).isNotEqualTo(original.credentialScope());
        assertThat(Config.parse(alternate.toJson())).isEqualTo(alternate);
        assertThat(alternate
                        .toJson()
                        .path("moderation")
                        .path("category_thresholds")
                        .path("self-harm/intent")
                        .doubleValue())
                .isEqualTo(0.4);
        var output = options.put("direction", "output").put("output_fail_open", true);
        invalid(output);
        output.remove("fail_open");
        assertThat(Config.parse(output).outputFailOpen()).isTrue();
        invalid(output.put("input_messages", "all"));
    }

    @Test
    void rejectsUnsafeModerationPolicyWithoutEchoingTheDestinationOrThresholds() {
        invalid(openAiOptions().putNull("moderation"));
        invalid(openAiOptions().put("moderation", "private"));
        invalid(openAiOptions().put("backend", "lakera"));
        invalid(openAiOptions().put("action", "redact"));
        invalid(openAiOptions().put("endpoint", "https://private.example/"));
        for (String endpoint : List.of(
                "http://private.example",
                "https://user@private.example",
                "https://private.example/path?secret",
                "https://private.example/#x",
                "https://private.example/a/../b",
                "https://private.example:65536",
                "https://private.example//",
                "https://private.example:0",
                "https://private.example/%2F")) {
            var json = openAiOptions();
            json.withObjectProperty("moderation").put("endpoint", endpoint);
            invalid(json);
        }
        for (var change : List.of(
                "{\"model\":\"\"}",
                "{\"model\":\"private id\"}",
                "{\"model\":false}",
                "{\"extra\":1}",
                "{\"endpoint\":null}",
                "{\"category_thresholds\":[]}",
                "{\"category_thresholds\":{\"\":0.3}}",
                "{\"category_thresholds\":{\"Violence\":0.2}}",
                "{\"category_thresholds\":{\"topic\":-0.1}}",
                "{\"category_thresholds\":{\"topic\":1.01}}",
                "{\"category_thresholds\":{\"topic\":\"0.3\"}}",
                "{\"category_thresholds\":{\"topic\":null}}")) {
            var json = openAiOptions();
            json.set("moderation", OpenAiChatJson.JSON.readTree(change));
            invalid(json);
        }
        var tooMany = openAiOptions();
        var categories = tooMany.withObjectProperty("moderation").putObject("category_thresholds");
        for (int i = 0; i < 32; i++) categories.put("type-" + i, 0);
        assertThat(Config.parse(tooMany).requiresCredential()).isTrue();
        categories.put("extra", 1);
        invalid(tooMany);
    }

    @Test
    void shieldAndModerationHaveSeparateKeysAndStrictResourceBoundaries() {
        var shield = Config.parse(policy(AZURE));
        assertThat(shield.toJson()).isEqualTo(policy(AZURE));
        assertThat(shield.requiresCredential()).isTrue();
        var text = Config.parse(policy(TEXT));
        assertThat(text.credentialScope()).isNotEqualTo(shield.credentialScope());
        assertThat(text.credentialScope())
                .isNotEqualTo(Config.parse(policy(TEXT).put("endpoint", "https://west.cognitiveservices.azure.com"))
                        .credentialScope());
        assertThat(Config.parse(text.toJson())).isEqualTo(text);
        assertThatThrownBy(() -> new LlmRegistry.ChatPolicy(0, null, 0, shield, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        for (var endpoint : List.of(
                "http://east.cognitiveservices.azure.com",
                "https://east.cognitiveservices.azure.com.evil.invalid",
                "https://user@east.cognitiveservices.azure.com",
                "https://east.cognitiveservices.azure.com/path",
                "https://127.0.0.1",
                RESOURCE + "?token=private")) {
            invalid(policy(AZURE).put("endpoint", endpoint));
        }
        invalid(policy(AZURE).put("severity_threshold", 2));
    }

    @Test
    void appliesOnlyExplicitServiceSettingsAndRoundTripsWithoutSecrets() {
        for (var kind : List.of("bedrock", ALI_TEXT, ALI_AI, "custom", AZURE, TEXT)) {
            var json = policy(kind);
            var settings = Config.parse(json);
            assertThat(settings.requiresCredential()).isTrue();
            assertThat(settings.failOpen()).isTrue();
            assertThat(settings.outputFailOpen()).isFalse();
            assertThat(settings.toJson().path("backend").asText()).isEqualTo(kind);
            assertThat(Config.parse(settings.toJson())).isEqualTo(settings);
            invalid(json.deepCopy().put("credential", "private"));
            invalid(json.deepCopy().put("project_id", "project-invalid"));
            invalid(json.deepCopy().put("direction", "output"));
            invalid(json.deepCopy().put("direction", "input"));
            invalid(json.deepCopy().put("fail_open", "yes"));
        }
    }

    @Test
    void awsRejectsInvalidGuardrailsAndBindsEachResource() {
        var service = Config.parse(policy("bedrock"));
        for (var key : List.of("guardrail_id", "guardrail_version", "region")) {
            invalid(policy("bedrock").put(key, "../path"));
        }
        assertThat(service.credentialScope())
                .isNotEqualTo(Config.parse(policy("bedrock").put("guardrail_version", "DRAFT"))
                        .credentialScope());
    }

    @Test
    void distinctAliyunActionsCannotShareOneCredentialBinding() {
        assertThat(Config.parse(policy(ALI_AI)).credentialScope())
                .isNotEqualTo(Config.parse(policy(ALI_TEXT)).credentialScope());
        for (var kind : List.of(ALI_AI, ALI_TEXT)) {
            invalid(policy(kind).put("region", "cn-shanghai.evil.org"));
            invalid(policy(kind).put("endpoint", "http://127.0.0.1"));
        }
        invalid(policy(ALI_AI).put("service_level", "unknown"));
        invalid(policy(ALI_TEXT).put("risk_level_threshold", "invalid"));
    }

    @Test
    void onlyCustomScreeningCanOptIntoTheRequestedModel() {
        var base = policy("custom");
        var legacy = Config.parse(base);
        assertThat(legacy.toJson().has("include_model")).isFalse();
        var optIn = Config.parse(base.put("include_model", true));
        assertThat(optIn.toJson().path("include_model").booleanValue()).isTrue();
        assertThat(Config.parse(optIn.toJson())).isEqualTo(optIn);
        assertThat(optIn.credentialScope()).isEqualTo(legacy.credentialScope());
        assertThat(Config.parse(base.put("include_model", false))).isEqualTo(legacy);
        invalid(base.putNull("include_model"));
        invalid(base.put("include_model", "yes"));
        invalid(policy("bedrock").put("include_model", true));
    }

    @Test
    void customScreeningBindsAPlainHttpsEndpointAndRequiresExplicitRewrite() {
        var service = Config.parse(policy("custom"));
        assertThat(service.endpoint()).isEqualTo(CUSTOM);
        assertThat(Config.parse(policy("custom").put("action", "redact")).action())
                .isEqualTo(LlmChatGuardrails.Action.REDACT);
        for (var endpoint : List.of(
                "http://example.org/inspect",
                CUSTOM + "?token=private",
                CUSTOM + "#private",
                "https://user:private@example.org/",
                CUSTOM + "/../other")) {
            invalid(policy("custom").put("endpoint", endpoint));
        }
    }

    @Test
    void moderationOnlyAcceptsBoundedUniqueCategoriesListsAndSelectedOverrides() {
        invalid(policy(TEXT).put("severity_threshold", 8));
        invalid(policy(TEXT).put("severity_threshold", Long.MAX_VALUE));
        invalid(policy(TEXT).put("severity_threshold", 1.5));
        invalid(policy(TEXT).put("severity_threshold_by_category", "Hate"));
        invalid(policy(TEXT).put("categories", "Hate"));
        invalid(policy(TEXT).put("halt_on_blocklist_hit", "true"));
        invalid(policy(TEXT).put("output_type", "Seven"));
        invalid(policy(TEXT).put("text_source", "system"));
        invalid(policy(TEXT).putNull("text_source"));
        for (var json :
                List.of("[]", "[null]", "[\"Hate\",\"Hate\"]", "[\"Extra\"]", "[\"A\",\"B\",\"C\",\"D\",\"E\"]")) {
            var node = policy(TEXT);
            node.set("categories", OpenAiChatJson.JSON.readTree(json));
            invalid(node);
        }
        var node = policy(TEXT);
        node.putArray("categories").add("Hate");
        node.putObject("severity_threshold_by_category").put("Sexual", 2);
        invalid(node);
        var rejectedList = policy(TEXT);
        rejectedList.putArray("blocklist_names").add("a b");
        invalid(rejectedList);
        for (var backend : List.of(ALI_TEXT, AZURE, TEXT))
            invalid(policy(backend).put("action", "redact"));
        var valid = policy(TEXT)
                .put("severity_threshold", 7)
                .put("output_type", "EightSeverityLevels")
                .put("direction", "output");
        valid.remove("fail_open");
        valid.putObject("severity_threshold_by_category").put("Hate", 0);
        assertThat(Config.parse(Config.parse(valid).toJson())).isEqualTo(Config.parse(valid));
    }

    @Test
    void rejectingInvalidTargetsAndCredentialsNeverDisclosesAnOperatorValue() {
        for (var host : List.of(
                "https://private:0",
                "https://private:65536",
                "https:///",
                "https://bad%path",
                "https://private/" + "p".repeat(2048))) invalid(policy("custom").put("endpoint", host));
        var missing = policy("bedrock");
        missing.remove("guardrail_id");
        invalid(missing);
        var keys = """
            {"access_key_id":"ID12345678","secret_access_key":"private"}
            """.strip();
        var temporary = keys.replace("}", ",\"session_token\":\"session-private\"}");
        var amazon = Config.parse(policy("bedrock")).service();
        var aliyun = Config.parse(policy(ALI_TEXT)).service();
        LlmScreeningClient.validateCredential(amazon, temporary);
        LlmScreeningClient.validateCredential(aliyun, keys);
        assertThat(LlmScreeningClient.Keys.parse(temporary, true).toString()).doesNotContain("private", "ID12345678");
        assertThatThrownBy(() -> LlmScreeningClient.validateCredential(aliyun, temporary))
                .isInstanceOf(IllegalArgumentException.class);
        for (var bad : List.of(
                "[]",
                "{",
                "{}".repeat(5000),
                keys.replace("ID12345678", "private!"),
                keys.replace("\"private\"", "1"),
                keys.replace("private", "private\\n"),
                keys.replace("access_key_id", "bad"),
                keys.replace("}", ",\"access_key_id\":\"ID12345678\"}"),
                "{\"secret_access_key\":\"private\"}")) {
            assertThatThrownBy(() -> LlmScreeningClient.validateCredential(aliyun, bad))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasNoCause()
                    .hasMessageNotContaining("private");
        }
    }

    @Test
    void rewriteRequiresUtf8AlignedCardinalityAndBoundedRealChanges() {
        var original = List.of("private");
        var array = OpenAiChatJson.JSON.createArrayNode();
        for (var text : List.of("", "private", "x".repeat(16385), String.valueOf((char) 0xd800))) {
            assertThat(LlmScreeningResult.rewrite(original, array.deepCopy().add(text), null)
                            .blocked())
                    .isTrue();
        }
        assertThat(LlmScreeningResult.rewrite(original, array.deepCopy().addNull(), null)
                        .blocked())
                .isTrue();
        var result = LlmScreeningResult.rewrite(original, array.add("changed"), null);
        assertThat(result.blocked()).isFalse();
        assertThat(result.toString()).doesNotContain("private", "changed");
    }

    @Test
    void signsAnAliyunRpcFormUsingThePinnedInteroperabilityExample() throws Exception {
        assertThat(AliyunInspection.sign("Action=TextModerationPlus&Service=llm_query_moderation", "test-secret"))
                .isEqualTo("pu3Hn+zsRIztpT2f7JT5+zHPPVo=");
    }

    private static void invalid(ObjectNode value) {
        assertThatThrownBy(() -> Config.parse(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("private");
    }
}
