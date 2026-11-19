package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JsonSchemaOutputValidatorTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JsonSchemaOutputValidator validator = new JsonSchemaOutputValidator();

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
