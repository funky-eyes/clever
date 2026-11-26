package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.localcatalog.BoundedJsonSchemaValidator;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import tools.jackson.databind.JsonNode;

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

    @Override
    public String name() {
        return "SchemaGuardPlugin";
    }

    @Override
    public String description() {
        return "Validates Tool arguments and results against bounded JSON Schema policies";
    }

    @Override
    public String author() {
        return "Clever";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE);
    }

    @Override
    public Set<String> tags() {
        return Set.of("schema", "validation", "security");
    }

    @Override
    public PluginMode mode() {
        return PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 110;
    }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        try {
            Config parsed = Config.parse(config);
            List<String> errors = new ArrayList<>();
            validateSchemas("arg_schemas", parsed.argSchemas(), errors);
            validateSchemas("result_schemas", parsed.resultSchemas(), errors);
            return List.copyOf(errors);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/SchemaGuardPlugin.java:72", invalid);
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
        Iterator<Map.Entry<String, JsonNode>> entries = schemas.properties().iterator();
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
            if (value.size() > MAX_SCHEMAS)
                throw new IllegalArgumentException(field + " exceeds " + MAX_SCHEMAS + " schemas");
            value.properties().iterator().forEachRemaining(entry -> {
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
