from pathlib import Path


def write(path, content):
    p = Path(path); p.parent.mkdir(parents=True, exist_ok=True); p.write_text(content)


def replace_once(path, old, new):
    p = Path(path); text = p.read_text()
    if text.count(old) != 1: raise SystemExit(f"anchor changed in {path}: {old[:160]!r}")
    p.write_text(text.replace(old, new, 1))


replace_once("core/src/main/java/icu/funkye/clever/localcatalog/JsonSchemaOutputValidator.java",
'''    Result validate(JsonNode schema, JsonNode value) {
        if (schema == null || schema.isNull()) return Result.success();
''',
'''    Result validateSchema(JsonNode schema) {
        if (schema == null || schema.isNull()) return new Result(false,
                List.of(new Violation("$schema", "schema", "schema must be an object or boolean")));
        State state = new State(schema, maxEvaluations, maxDepth, maxViolations);
        boolean valid = preflightSchema(schema, "$schema", state, 0,
                java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
        return valid && state.violations.isEmpty()
                ? Result.success()
                : new Result(false, List.copyOf(state.violations));
    }

    Result validate(JsonNode schema, JsonNode value) {
        if (schema == null || schema.isNull()) return Result.success();
''')

write("core/src/main/java/icu/funkye/clever/localcatalog/BoundedJsonSchemaValidator.java", r'''package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** Public, reflection-free facade over Clever's bounded Native-Image-safe JSON Schema engine. */
public final class BoundedJsonSchemaValidator {
    private final JsonSchemaOutputValidator delegate = new JsonSchemaOutputValidator();

    public Validation validateSchema(JsonNode schema) { return convert(delegate.validateSchema(schema)); }
    public Validation validate(JsonNode schema, JsonNode value) { return convert(delegate.validate(schema, value)); }

    private static Validation convert(JsonSchemaOutputValidator.Result result) {
        return new Validation(result.valid(), result.violations().stream()
                .map(v -> new Violation(v.path(), v.keyword(), v.message())).toList());
    }

    public record Violation(String path, String keyword, String message) { }
    public record Validation(boolean valid, List<Violation> violations) {
        public Validation { violations = List.copyOf(violations == null ? List.of() : violations); }
        public String summary() {
            if (valid) return "valid";
            if (violations.isEmpty()) return "value does not satisfy schema";
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < violations.size(); i++) {
                if (i > 0) out.append("; ");
                Violation v = violations.get(i);
                out.append(v.path()).append(" [").append(v.keyword()).append("]: ").append(v.message());
            }
            return out.toString();
        }
    }
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/builtin/SchemaGuardPlugin.java", r'''package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.localcatalog.BoundedJsonSchemaValidator;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** ContextForge-compatible Tool argument/result SchemaGuard using Clever's bounded schema engine. */
public final class SchemaGuardPlugin implements CleverPlugin {
    private static final int MAX_SCHEMAS = 512;
    private static final int MAX_TOOL_NAME = 512;
    private final BoundedJsonSchemaValidator validator = new BoundedJsonSchemaValidator();

    @Override public String name() { return "SchemaGuardPlugin"; }
    @Override public String description() { return "Validates Tool arguments and results against bounded JSON Schema policies"; }
    @Override public String author() { return "Clever"; }
    @Override public String version() { return "1.0.0"; }
    @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE); }
    @Override public Set<String> tags() { return Set.of("schema", "validation", "security"); }
    @Override public PluginMode mode() { return PluginMode.DISABLED; }
    @Override public int priority() { return 110; }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        try {
            Config parsed = Config.parse(config);
            List<String> errors = new ArrayList<>();
            validateSchemas("arg_schemas", parsed.argSchemas(), errors);
            validateSchemas("result_schemas", parsed.resultSchemas(), errors);
            return List.copyOf(errors);
        } catch (IllegalArgumentException invalid) {
            return List.of(invalid.getMessage());
        }
    }

    @Override
    public PluginDecision onToolPreInvoke(ToolPreInvokeContext context, JsonNode configNode) {
        Config config = Config.parse(configNode);
        JsonNode schema = schemaFor(config.argSchemas(), context.toolName());
        if (schema == null) return PluginDecision.allow(context.arguments());
        BoundedJsonSchemaValidator.Validation validation = validator.validate(schema, context.arguments());
        if (!validation.valid() && config.blockOnViolation()) {
            return PluginDecision.deny("Schema validation failed: " + validation.summary());
        }
        return PluginDecision.allow(context.arguments());
    }

    @Override
    public PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode configNode) {
        Config config = Config.parse(configNode);
        JsonNode schema = schemaFor(config.resultSchemas(), context.toolName());
        if (schema == null) return PluginDecision.allow(context.result());
        BoundedJsonSchemaValidator.Validation validation = validator.validate(schema, context.result());
        if (!validation.valid() && config.blockOnViolation()) {
            return PluginDecision.deny("Schema validation failed: " + validation.summary());
        }
        return PluginDecision.allow(context.result());
    }

    private void validateSchemas(String field, JsonNode schemas, List<String> errors) {
        if (schemas == null) return;
        Iterator<Map.Entry<String, JsonNode>> entries = schemas.fields();
        while (entries.hasNext() && errors.size() < 16) {
            Map.Entry<String, JsonNode> entry = entries.next();
            BoundedJsonSchemaValidator.Validation validation = validator.validateSchema(entry.getValue());
            if (!validation.valid()) errors.add(field + "." + entry.getKey() + ": " + validation.summary());
        }
    }

    private static JsonNode schemaFor(JsonNode schemas, String toolName) {
        if (schemas == null || toolName == null) return null;
        JsonNode schema = schemas.get(toolName);
        return schema == null || schema.isNull() ? null : schema;
    }

    private record Config(JsonNode argSchemas, JsonNode resultSchemas, boolean blockOnViolation) {
        static Config parse(JsonNode node) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException("config must be a JSON object");
            JsonNode args = schemaMap(node.get("arg_schemas"), "arg_schemas");
            JsonNode results = schemaMap(node.get("result_schemas"), "result_schemas");
            JsonNode block = node.get("block_on_violation");
            if (block != null && !block.isNull() && !block.isBoolean()) {
                throw new IllegalArgumentException("block_on_violation must be boolean");
            }
            return new Config(args, results, block == null || block.isNull() || block.booleanValue());
        }

        private static JsonNode schemaMap(JsonNode value, String field) {
            if (value == null || value.isNull()) return null;
            if (!value.isObject()) throw new IllegalArgumentException(field + " must be an object");
            if (value.size() > MAX_SCHEMAS) throw new IllegalArgumentException(field + " exceeds " + MAX_SCHEMAS + " schemas");
            value.fields().forEachRemaining(entry -> {
                if (entry.getKey().isBlank() || entry.getKey().length() > MAX_TOOL_NAME) {
                    throw new IllegalArgumentException(field + " contains an invalid tool name");
                }
                JsonNode schema = entry.getValue();
                if (schema == null || !(schema.isObject() || schema.isBoolean())) {
                    throw new IllegalArgumentException(field + " schema values must be objects or booleans");
                }
            });
            return value.deepCopy();
        }
    }
}
''')

replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''import icu.funkye.clever.plugins.builtin.SQLSanitizer;
import icu.funkye.clever.plugins.builtin.SecretsDetection;
''',
'''import icu.funkye.clever.plugins.builtin.SQLSanitizer;
import icu.funkye.clever.plugins.builtin.SchemaGuardPlugin;
import icu.funkye.clever.plugins.builtin.SecretsDetection;
''')
replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''        configuredPlugins.add(new SQLSanitizer());
        configuredPlugins.add(new RetryWithBackoffPlugin());
''',
'''        configuredPlugins.add(new SQLSanitizer());
        configuredPlugins.add(new SchemaGuardPlugin());
        configuredPlugins.add(new RetryWithBackoffPlugin());
''')

write("core/src/test/java/icu/funkye/clever/localcatalog/BoundedJsonSchemaValidatorTest.java", r'''package icu.funkye.clever.localcatalog;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class BoundedJsonSchemaValidatorTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final BoundedJsonSchemaValidator validator = new BoundedJsonSchemaValidator();

    @Test void preflightRejectsExternalReferences() throws Exception {
        var result = validator.validateSchema(JSON.readTree("{\"$ref\":\"https://example.com/schema.json\"}"));
        assertThat(result.valid()).isFalse();
        assertThat(result.summary()).contains("$ref").contains("external or unresolved");
    }

    @Test void validatesRequiredNestedProperties() throws Exception {
        var schema = JSON.readTree("{\"type\":\"object\",\"required\":[\"user\"],\"properties\":{\"user\":{\"type\":\"object\",\"required\":[\"id\"],\"properties\":{\"id\":{\"type\":\"integer\"}}}}}");
        assertThat(validator.validate(schema, JSON.readTree("{\"user\":{\"id\":7}}")).valid()).isTrue();
        assertThat(validator.validate(schema, JSON.readTree("{\"user\":{}}")).valid()).isFalse();
    }
}
''')

write("core/src/test/java/icu/funkye/clever/plugins/builtin/SchemaGuardPluginTest.java", r'''package icu.funkye.clever.plugins.builtin;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SchemaGuardPluginTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SchemaGuardPlugin plugin = new SchemaGuardPlugin();

    @Test void blocksArgumentsThatMissRequiredProperty() throws Exception {
        var config = JSON.readTree("{\"arg_schemas\":{\"search\":{\"type\":\"object\",\"required\":[\"q\"],\"properties\":{\"q\":{\"type\":\"string\"}}}},\"block_on_violation\":true}");
        var context = new ToolPreInvokeContext("search", JSON.createObjectNode(), "u", "session", Set.of(), Set.of("t"), "s", "model", "t");
        assertThat(plugin.validateToolBindingConfig(config)).isEmpty();
        assertThat(plugin.onToolPreInvoke(context, config).allowed()).isFalse();
    }

    @Test void permissiveViolationPreservesArguments() throws Exception {
        var config = JSON.readTree("{\"arg_schemas\":{\"search\":{\"type\":\"object\",\"required\":[\"q\"]}},\"block_on_violation\":false}");
        var args = JSON.createObjectNode().put("other", "x");
        var context = new ToolPreInvokeContext("search", args, "u", "session", Set.of(), Set.of("t"), "s", "model", "t");
        var decision = plugin.onToolPreInvoke(context, config);
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value()).isEqualTo(args);
    }

    @Test void blocksInvalidToolResult() throws Exception {
        var config = JSON.readTree("{\"result_schemas\":{\"search\":{\"type\":\"object\",\"required\":[\"structuredContent\"],\"properties\":{\"structuredContent\":{\"type\":\"object\"}}}}}");
        var result = JSON.createObjectNode().put("isError", false);
        var context = new ToolPostInvokeContext("search", JSON.createObjectNode(), result, "u", "session", Set.of(), Set.of("t"), "s", "model", "t");
        assertThat(plugin.onToolPostInvoke(context, config).allowed()).isFalse();
    }

    @Test void configValidationRejectsUnsafeExternalSchemaRef() throws Exception {
        var config = JSON.readTree("{\"arg_schemas\":{\"search\":{\"$ref\":\"https://example.com/schema.json\"}}}");
        assertThat(plugin.validateToolBindingConfig(config)).anyMatch(v -> v.contains("external or unresolved"));
    }
}
''')
