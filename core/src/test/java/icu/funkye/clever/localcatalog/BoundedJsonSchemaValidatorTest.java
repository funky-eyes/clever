package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import static org.assertj.core.api.Assertions.assertThat;

class BoundedJsonSchemaValidatorTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final BoundedJsonSchemaValidator validator = new BoundedJsonSchemaValidator();

    @Test
    void preflightRejectsExternalReferences() throws Exception {
        var result = validator.validateSchema(JSON.readTree("{\"$ref\":\"https://example.com/schema.json\"}"));
        assertThat(result.valid()).isFalse();
        assertThat(result.summary()).contains("$ref").contains("external or unresolved");
    }

    @Test
    void preflightRejectsUnsafeInvalidAndOversizedPatterns() {
        for (String pattern : new String[] {"(a+)+$", "[", "a".repeat(2_049)}) {
            var schema = JSON.createObjectNode().put("type", "string").put("pattern", pattern);
            var result = validator.validateSchema(schema);
            assertThat(result.valid())
                    .as(pattern.length() > 64 ? "oversized pattern" : pattern)
                    .isFalse();
            assertThat(result.summary()).contains("[pattern]");
        }
    }

    @Test
    void preflightRejectsNonPositiveMultipleOf() {
        for (int multipleOf : new int[] {0, -1}) {
            var schema = JSON.createObjectNode().put("type", "number").put("multipleOf", multipleOf);
            var result = validator.validateSchema(schema);
            assertThat(result.valid()).as("multipleOf=" + multipleOf).isFalse();
            assertThat(result.summary()).contains("[multipleOf]").contains("positive");
        }
    }

    @Test
    void preflightChargesLargeEnumAndRequiredCollectionsToSchemaBudget() {
        int size = JsonSchemaOutputValidator.DEFAULT_MAX_EVALUATIONS + 16;

        var enumSchema = JSON.createObjectNode();
        ArrayNode enumValues = enumSchema.putArray("enum");
        for (int i = 0; i < size; i++) enumValues.add(i);
        var enumResult = validator.validateSchema(enumSchema);
        assertThat(enumResult.valid()).isFalse();
        assertThat(enumResult.summary()).contains("[schemaBudget]").contains("evaluation limit exceeded");

        var requiredSchema = JSON.createObjectNode().put("type", "object");
        ArrayNode required = requiredSchema.putArray("required");
        for (int i = 0; i < size; i++) required.add("field_" + i);
        var requiredResult = validator.validateSchema(requiredSchema);
        assertThat(requiredResult.valid()).isFalse();
        assertThat(requiredResult.summary()).contains("[schemaBudget]").contains("evaluation limit exceeded");
    }

    @Test
    void runtimeChargesUniqueItemsAndAdditionalPropertiesToBudget() {
        int size = JsonSchemaOutputValidator.DEFAULT_MAX_EVALUATIONS + 16;

        var uniqueSchema = JSON.createObjectNode().put("type", "array").put("uniqueItems", true);
        ArrayNode values = JSON.createArrayNode();
        for (int i = 0; i < size; i++) values.add(i);
        var uniqueResult = validator.validate(uniqueSchema, values);
        assertThat(uniqueResult.valid()).isFalse();
        assertThat(uniqueResult.summary()).contains("[budget]").contains("evaluation limit exceeded");

        var objectSchema = JSON.createObjectNode().put("type", "object").put("additionalProperties", true);
        var object = JSON.createObjectNode();
        for (int i = 0; i < size; i++) object.put("field_" + i, i);
        var objectResult = validator.validate(objectSchema, object);
        assertThat(objectResult.valid()).isFalse();
        assertThat(objectResult.summary()).contains("[budget]").contains("evaluation limit exceeded");
    }

    @Test
    void validatesRequiredNestedProperties() throws Exception {
        var schema = JSON.readTree(
                "{\"type\":\"object\",\"required\":[\"user\"],\"properties\":{\"user\":{\"type\":\"object\",\"required\":[\"id\"],\"properties\":{\"id\":{\"type\":\"integer\"}}}}}");
        assertThat(validator
                        .validate(schema, JSON.readTree("{\"user\":{\"id\":7}}"))
                        .valid())
                .isTrue();
        assertThat(validator.validate(schema, JSON.readTree("{\"user\":{}}")).valid())
                .isFalse();
    }

    @Test
    void budgetExhaustionInsideNotFailsClosed() throws Exception {
        var schema = JSON.readTree("{\"not\":{\"contains\":{\"const\":\"needle\"}}}");
        ArrayNode value = JSON.createArrayNode();
        for (int i = 0; i < JsonSchemaOutputValidator.DEFAULT_MAX_EVALUATIONS + 16; i++) value.add("hay");

        var result = validator.validate(schema, value);

        assertThat(result.valid()).isFalse();
        assertThat(result.summary()).contains("[budget]").contains("evaluation limit exceeded");
    }
}
