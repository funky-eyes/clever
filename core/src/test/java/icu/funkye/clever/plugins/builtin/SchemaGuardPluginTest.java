package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaGuardPluginTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final SchemaGuardPlugin plugin = new SchemaGuardPlugin();

    @Test
    void blocksArgumentsThatMissRequiredProperty() throws Exception {
        var config = JSON.readTree(
                "{\"arg_schemas\":{\"search\":{\"type\":\"object\",\"required\":[\"q\"],\"properties\":{\"q\":{\"type\":\"string\"}}}},\"block_on_violation\":true}");
        var context = new ToolPreInvokeContext(
                "search", JSON.createObjectNode(), "u", "session", Set.of(), Set.of("t"), "s", "model", "t");
        assertThat(plugin.validateToolBindingConfig(config)).isEmpty();
        assertThat(plugin.onToolPreInvoke(context, config).allowed()).isFalse();
    }

    @Test
    void permissiveViolationPreservesArguments() throws Exception {
        var config = JSON.readTree(
                "{\"arg_schemas\":{\"search\":{\"type\":\"object\",\"required\":[\"q\"]}},\"block_on_violation\":false}");
        var args = JSON.createObjectNode().put("other", "x");
        var context =
                new ToolPreInvokeContext("search", args, "u", "session", Set.of(), Set.of("t"), "s", "model", "t");
        var decision = plugin.onToolPreInvoke(context, config);
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value()).isEqualTo(args);
    }

    @Test
    void blocksInvalidToolResult() throws Exception {
        var config = JSON.readTree(
                "{\"result_schemas\":{\"search\":{\"type\":\"object\",\"required\":[\"structuredContent\"],\"properties\":{\"structuredContent\":{\"type\":\"object\"}}}}}");
        var result = JSON.createObjectNode().put("isError", false);
        var context = new ToolPostInvokeContext(
                "search", JSON.createObjectNode(), result, "u", "session", Set.of(), Set.of("t"), "s", "model", "t");
        assertThat(plugin.onToolPostInvoke(context, config).allowed()).isFalse();
    }

    @Test
    void configValidationRejectsUnsafeExternalSchemaRef() throws Exception {
        var config = JSON.readTree("{\"arg_schemas\":{\"search\":{\"$ref\":\"https://example.com/schema.json\"}}}");
        assertThat(plugin.validateToolBindingConfig(config)).anyMatch(v -> v.contains("external or unresolved"));
    }

    @Test
    void configValidationRejectsUnusableRegexAndMultipleOf() throws Exception {
        var unsafePattern = JSON.createObjectNode();
        unsafePattern
                .putObject("arg_schemas")
                .putObject("search")
                .put("type", "string")
                .put("pattern", "(a+)+$");
        assertThat(plugin.validateToolBindingConfig(unsafePattern))
                .anyMatch(v -> v.contains("arg_schemas.search") && v.contains("pattern"));

        var invalidMultipleOf = JSON.createObjectNode();
        invalidMultipleOf
                .putObject("result_schemas")
                .putObject("search")
                .put("type", "number")
                .put("multipleOf", 0);
        assertThat(plugin.validateToolBindingConfig(invalidMultipleOf))
                .anyMatch(v -> v.contains("result_schemas.search") && v.contains("multipleOf"));
    }
}
