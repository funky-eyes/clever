package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class JsonSchemaOutputValidatorTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final JsonSchemaOutputValidator validator = new JsonSchemaOutputValidator();

    @Test
    void retainsPreciseBoundsAndRejectsUnboundedDecimalArithmetic() throws Exception {
        var exact = JsonMapper.builderWithJackson2Defaults()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build();
        var schema = exact.readTree("{\"type\":\"number\",\"minimum\":1.00000000000000000001}");
        assertThat(validator.validate(schema, exact.readTree("1")).valid()).isFalse();
        assertThat(validator
                        .validate(schema, exact.readTree("1.00000000000000000001"))
                        .valid())
                .isTrue();
        var multiple = exact.readTree("{\"type\":\"number\",\"multipleOf\":3}");
        assertThat(validator.validate(multiple, exact.readTree("1e100000000")).valid())
                .isFalse();
        var tiny = exact.readTree("{\"type\":\"number\",\"multipleOf\":3e-100000000}");
        assertThat(validator.validate(tiny, exact.readTree("1")).valid()).isFalse();
        assertThat(validator
                        .validate(exact.readTree("{\"multipleOf\":0.0001}"), exact.readTree("1.0001"))
                        .valid())
                .isTrue();
    }

    @Test
    void validatesOpenApiStyleDefsAndCompositionWithoutReflection() throws Exception {
        var schema = JSON.readTree(
                """
                {
                  "$ref":"#/$defs/Pet",
                  "$defs":{
                    "Pet":{
                      "type":"object",
                      "required":["id","name"],
                      "properties":{
                        "id":{"type":"integer","minimum":1},
                        "name":{"type":"string","minLength":1},
                        "tags":{"type":"array","items":{"type":"string"},"uniqueItems":true}
                      },
                      "additionalProperties":false
                    }
                  }
                }
                """);

        assertThat(validator
                        .validate(schema, JSON.readTree("{\"id\":7,\"name\":\"milo\",\"tags\":[\"a\",\"b\"]}"))
                        .valid())
                .isTrue();

        var invalid = validator.validate(schema, JSON.readTree("{\"id\":0,\"name\":\"\",\"unexpected\":true}"));
        assertThat(invalid.valid()).isFalse();
        assertThat(invalid.summary()).contains("minimum");
    }

    @Test
    void supportsRecursiveLocalRefsAndNullableBranches() throws Exception {
        var schema = JSON.readTree(
                """
                {
                  "$ref":"#/$defs/Node",
                  "$defs":{
                    "Node":{
                      "type":"object",
                      "required":["value"],
                      "properties":{
                        "value":{"type":"string"},
                        "next":{"anyOf":[{"type":"null"},{"$ref":"#/$defs/Node"}]}
                      },
                      "additionalProperties":false
                    }
                  }
                }
                """);

        assertThat(validator
                        .validate(schema, JSON.readTree("{\"value\":\"a\",\"next\":{\"value\":\"b\",\"next\":null}}"))
                        .valid())
                .isTrue();
    }

    @Test
    void failsClosedForUnsupportedAssertionsInsteadOfSilentlyIgnoringThem() throws Exception {
        var schema = JSON.readTree(
                """
                {
                  "type":"object",
                  "unevaluatedProperties":false
                }
                """);

        var result = validator.validate(schema, JSON.readTree("{\"id\":1}"));

        assertThat(result.valid()).isFalse();
        assertThat(result.summary()).contains("unevaluatedProperties").contains("not supported");
    }

    @Test
    void failsClosedForExternalRefsAndInvalidSchemaRegex() throws Exception {
        var external = JSON.readTree("{\"$ref\":\"https://schemas.example.com/pet.json\"}");
        var externalResult = validator.validate(external, JSON.readTree("{\"id\":1}"));
        assertThat(externalResult.valid()).isFalse();
        assertThat(externalResult.summary()).contains("external or unresolved $ref");

        var invalidPattern = JSON.readTree("{\"type\":\"string\",\"pattern\":\"[\"}");
        var patternResult =
                validator.validate(invalidPattern, JSON.getNodeFactory().textNode("value"));
        assertThat(patternResult.valid()).isFalse();
        assertThat(patternResult.summary()).contains("invalid regular expression");
    }

    @Test
    void rejectsHighRiskBacktrackingRegexConstructs() throws Exception {
        var nestedQuantifier = JSON.readTree("{\"type\":\"string\",\"pattern\":\"^(a+)+$\"}");
        var nestedResult =
                validator.validate(nestedQuantifier, JSON.getNodeFactory().textNode("aaaaaaaaaaaaaaaa!"));
        assertThat(nestedResult.valid()).isFalse();
        assertThat(nestedResult.summary()).contains("not allowed by the bounded validator");

        var backReference = JSON.readTree("{\"type\":\"string\",\"pattern\":\"^(a)\\\\1$\"}");
        assertThat(validator
                        .validate(backReference, JSON.getNodeFactory().textNode("aa"))
                        .valid())
                .isFalse();

        var bounded = JSON.readTree("{\"type\":\"string\",\"pattern\":\"^(?:[a-z]+)-(?:[0-9]+)$\"}");
        assertThat(validator
                        .validate(bounded, JSON.getNodeFactory().textNode("pet-42"))
                        .valid())
                .isTrue();
    }

    @Test
    void preflightsUnsupportedAssertionsEvenInsideSpeculativeBranches() throws Exception {
        var negatedUnsupported = JSON.readTree(
                """
                {
                  "not": {"type":"object", "unevaluatedProperties":false}
                }
                """);
        var result = validator.validate(negatedUnsupported, JSON.readTree("{\"id\":1}"));
        assertThat(result.valid()).isFalse();
        assertThat(result.summary()).contains("unevaluatedProperties").contains("not supported");

        var optionalUnsupportedProperty = JSON.readTree(
                """
                {
                  "type":"object",
                  "properties": {
                    "optional": {"type":"object", "patternProperties":{".*":{"type":"string"}}}
                  }
                }
                """);
        assertThat(validator
                        .validate(optionalUnsupportedProperty, JSON.readTree("{}"))
                        .valid())
                .isFalse();
    }
}
